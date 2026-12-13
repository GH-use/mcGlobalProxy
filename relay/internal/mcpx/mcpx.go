// Package mcpx —— MCPX v2 协议的 Go 实现
// ------------------------------------------------------------
// 与 Forge 模组端（Java）的 RelayProtocol/RelayFrame 严格一致：
//
//	帧格式 v2（Big-Endian，帧头 11-15 字节）：
//	  +--------+--------+--------+----------------+--------+------------+
//	  | magic  | ver=2  | type   | payloadLen(4B) | flags  | payload    |
//	  | 4 字节 | 1 字节 | 1 字节 | 4 字节         | 1 字节 | 0~1MiB    |
//	  +--------+--------+--------+----------------+--------+------------+
//	  可选：当 flags 包含 FRAGMENTED 或 DELTA_ENCODED 时，在 flags 后追加 4 字节 sequenceId
//
// 设计目标：流式分片传输超大数据包、zstd 压缩、KCP/QUIC 传输层、UDP 转发、
// 心跳自适应 RTT、差分编码、低带宽优化、零配置单二进制、多传输层并发与动态切换。
package mcpx

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"sync"
	"time"
)

// ---------------- 协议常量（与 Java 端保持一致） ----------------

const (
	Magic                uint32 = 0x4D435058 // 帧头魔数 "MCPX"
	Version              byte   = 2          // 协议版本 v2
	BaseHeaderLen               = 10         // 4B magic + 1B ver + 1B type + 4B len
	ExtHeaderLen                = 11         // +1B flags
	MaxPayload           int    = 1 << 20    // 单帧 payload 上限 1MiB
	DefaultChunk         int    = 32768      // 默认分片大小 32KiB
	CompressionThreshold int    = 256        // 压缩阈值
)

// FrameFlag 标志位（与 Java 对应）
const (
	FlagCompressed   byte = 0x01 // bit0: zstd 压缩
	FlagHighPriority byte = 0x02 // bit1: 高优先级
	FlagUDPFrame     byte = 0x04 // bit2: UDP 帧
	FlagDeltaEncoded byte = 0x08 // bit3: 差分编码
	FlagFragmented   byte = 0x10 // bit4: 大帧分片
	FlagEncrypted    byte = 0x20 // bit5: 加密
	// 扩展标志（用于多传输层协商）
	FlagTransportSwitch byte = 0x40 // bit6: 传输层切换指示
	FlagMultiPath       byte = 0x80 // bit7: 多路径并发
)

// TransportType 传输层类型
const (
	TransportTCP  byte = 0
	TransportKCP  byte = 1
	TransportQUIC byte = 2
)

// 帧类型
const (
	TypeHandshake     byte = 1  // C→S 握手
	TypeHandshakeOK   byte = 2  // S→C 握手成功（含协商参数、sessionId）
	TypeHandshakeFail byte = 3  // S→C 握手失败
	TypeOpen          byte = 10 // C→S 打开目标
	TypeOpenOK        byte = 11 // S→C 目标打开成功
	TypeOpenFail      byte = 12 // S→C 目标打开失败
	TypeData          byte = 20 // 双向 数据分片
	TypeDataEnd       byte = 21 // 双向 数据分片结束标记
	TypePing          byte = 30 // C→S 心跳（带时间戳）
	TypePong          byte = 31 // S→C 心跳应答（回显时间戳、链路质量）
	TypeClose         byte = 40 // 双向 优雅关闭
	TypeConfigUpdate  byte = 50 // S→C 推送配置更新
	TypeUDPBind       byte = 60 // C→S UDP 绑定请求
	TypeUDPBindOK     byte = 61 // S→C UDP 绑定响应
	TypeUDPData       byte = 62 // 双向 UDP 数据转发
	// 多传输层扩展
	TypeTransportProbe  byte = 70 // 传输层探测
	TypeTransportSwitch byte = 71 // 传输层切换指令
	TypePathQuality     byte = 72 // 路径质量上报
	// 新增帧类型：副传输层（KCP/QUIC）附着到已有会话
	TypeTransportAttach   byte = 73 // C→S: [8B sessionId][1B transportType][2B tokenLen][token]
	TypeTransportAttachOK byte = 74 // S→C: [1B status: 0=ok, 1=denied]
)

// ErrBadFrame 表示帧头魔数/版本/长度非法
var ErrBadFrame = errors.New("mcpx: 非法帧（魔数/版本/长度校验失败）")

// Frame 表示一个完整的 MCPX v2 帧
type Frame struct {
	Type       byte
	Flags      byte
	SequenceID uint32
	Payload    []byte
}

// HasFlag 检查是否包含某标志位
func (f *Frame) HasFlag(flag byte) bool {
	return (f.Flags & flag) != 0
}

// NeedSeq 判断是否需要 sequenceId
func (f *Frame) NeedSeq() bool {
	return f.HasFlag(FlagFragmented) || f.HasFlag(FlagDeltaEncoded)
}

// HeaderLen 返回该帧的头部总长度
func (f *Frame) HeaderLen() int {
	l := ExtHeaderLen
	if f.NeedSeq() {
		l += 4
	}
	return l
}

// ---------------- 读取/写入帧 ----------------

// ReadFrame 从流中读取一个完整帧（阻塞直到收齐，自动处理粘包/半包）
func ReadFrame(r io.Reader) (*Frame, error) {
	// 1. 读取最小头部（11 字节）
	var header [ExtHeaderLen]byte
	if _, err := io.ReadFull(r, header[:]); err != nil {
		return nil, err
	}

	// 2. 校验魔数
	magic := binary.BigEndian.Uint32(header[0:4])
	if magic != Magic {
		return nil, fmt.Errorf("%w: magic=%#x", ErrBadFrame, magic)
	}

	// 3. 校验版本
	ver := header[4]
	if ver != Version {
		return nil, fmt.Errorf("%w: version=%d (expected %d)", ErrBadFrame, ver, Version)
	}

	typ := header[5]
	payloadLen := int(binary.BigEndian.Uint32(header[6:10]))
	flags := header[10]

	// 4. 判断是否有 sequenceId
	var seq uint32
	if (flags&FlagFragmented) != 0 || (flags&FlagDeltaEncoded) != 0 {
		var seqBuf [4]byte
		if _, err := io.ReadFull(r, seqBuf[:]); err != nil {
			return nil, err
		}
		seq = binary.BigEndian.Uint32(seqBuf[:])
	}

	// 5. 校验 payload 长度
	if payloadLen < 0 || payloadLen > MaxPayload {
		return nil, fmt.Errorf("%w: len=%d", ErrBadFrame, payloadLen)
	}

	// 6. 读取 payload
	payload := make([]byte, payloadLen)
	if payloadLen > 0 {
		if _, err := io.ReadFull(r, payload); err != nil {
			return nil, err
		}
	}

	return &Frame{
		Type:       typ,
		Flags:      flags,
		SequenceID: seq,
		Payload:    payload,
	}, nil
}

// WriteFrame 写一个完整帧（一次 write 写完头+载荷，减少 syscall）
func WriteFrame(w io.Writer, typ byte, flags byte, seq uint32, payload []byte) error {
	needSeq := (flags&FlagFragmented) != 0 || (flags&FlagDeltaEncoded) != 0
	headerLen := ExtHeaderLen
	if needSeq {
		headerLen += 4
	}

	buf := make([]byte, headerLen+len(payload))
	binary.BigEndian.PutUint32(buf[0:4], Magic)
	buf[4] = Version
	buf[5] = typ
	binary.BigEndian.PutUint32(buf[6:10], uint32(len(payload)))
	buf[10] = flags

	offset := 11
	if needSeq {
		binary.BigEndian.PutUint32(buf[11:15], seq)
		offset = 15
	}
	copy(buf[offset:], payload)

	_, err := w.Write(buf)
	return err
}

// WriteFrameSimple 简化版（无 sequenceId）
func WriteFrameSimple(w io.Writer, typ byte, flags byte, payload []byte) error {
	return WriteFrame(w, typ, flags, 0, payload)
}

// ---------------- 握手 Payload ----------------

// HandshakePayload v2 构造握手帧 payload
// 布局（与 Java 端 RelayClientHandler.sendMcpHandshake 严格一致）：
//
//	[0]ver=2 [1]transportPref [2..5]chunkSize(4B)
//	[6]features [7]reserved [8..9]tokenLen(2B) [10..]token
func HandshakePayload(transportPref byte, chunkSize int, compressionEnabled, udpEnabled, lowBandwidth, multiPath bool, token string) []byte {
	t := []byte(token)
	features := byte(0)
	if compressionEnabled {
		features |= 0x01
	}
	if udpEnabled {
		features |= 0x02
	}
	if lowBandwidth {
		features |= 0x04
	}
	if multiPath {
		features |= 0x08
	}
	p := make([]byte, 10+len(t))
	p[0] = Version
	p[1] = transportPref
	binary.BigEndian.PutUint32(p[2:6], uint32(chunkSize))
	p[6] = features
	p[7] = 0 // reserved
	binary.BigEndian.PutUint16(p[8:10], uint16(len(t)))
	copy(p[10:], t)
	return p
}

// ParseHandshakePayload 解析握手帧 payload
// 注意：旧实现里 features 读的是 payload[7]（reserved 位），tokenLen 读的是
// payload[7:9]（与 features 重叠），token 从 payload[9] 起——三处偏移全错，
// 结果是任何按 Java 布局构造的握手都会解析出 token=""，必然鉴权失败。
func ParseHandshakePayload(payload []byte) (ver byte, transportPref byte, chunkSize int, compressionEnabled, udpEnabled, lowBandwidth, multiPath bool, token string, err error) {
	if len(payload) < 10 {
		err = errors.New("mcpx: 握手帧过短")
		return
	}
	ver = payload[0]
	transportPref = payload[1]
	chunkSize = int(binary.BigEndian.Uint32(payload[2:6]))
	features := payload[6]
	compressionEnabled = (features & 0x01) != 0
	udpEnabled = (features & 0x02) != 0
	lowBandwidth = (features & 0x04) != 0
	multiPath = (features & 0x08) != 0
	tokenLen := int(binary.BigEndian.Uint16(payload[8:10]))
	if len(payload) < 10+tokenLen {
		err = errors.New("mcpx: 握手令牌不完整")
		return
	}
	token = string(payload[10 : 10+tokenLen])
	return
}

// TransportAttachPayload 构造副传输层附着帧（TYPE_TRANSPORT_ATTACH=73）
// 布局：[8B sessionId][1B transportType][2B tokenLen][token]
//
// 用途：主传输层已建立会话后，客户端在 KCP/QUIC 上再次附着到同一 sessionId，
// 由服务端把两条连接绑定到同一个 Session，实现多路径并发/无缝切换。
// 注意：本版本服务端仅实现 TCP，收到该帧会回 ATTACH_OK(status=1) 拒绝，
// 编解码函数先就位，保证两端字节布局单一来源。
func TransportAttachPayload(sessionID uint64, transportType byte, token string) []byte {
	t := []byte(token)
	p := make([]byte, 11+len(t))
	binary.BigEndian.PutUint64(p[0:8], sessionID)
	p[8] = transportType
	binary.BigEndian.PutUint16(p[9:11], uint16(len(t)))
	copy(p[11:], t)
	return p
}

// ParseTransportAttachPayload 解析副传输层附着帧
func ParseTransportAttachPayload(payload []byte) (sessionID uint64, transportType byte, token string, err error) {
	if len(payload) < 11 {
		return 0, 0, "", errors.New("mcpx: ATTACH 帧过短")
	}
	sessionID = binary.BigEndian.Uint64(payload[0:8])
	transportType = payload[8]
	tLen := int(binary.BigEndian.Uint16(payload[9:11]))
	if len(payload) < 11+tLen {
		return 0, 0, "", errors.New("mcpx: ATTACH token 不完整")
	}
	token = string(payload[11 : 11+tLen])
	return sessionID, transportType, token, nil
}

// HandshakeOKPayload 构造握手成功响应
//
// 布局（与 Java 端 RelayClientHandler.handleHandshakeOk 严格一致）：
//
//	[0..7]sessionId(8B) [8]transportType [9..12]chunkSize(4B)
//	[13..16]heartbeat(4B) [17]flags [18..19]dictId(2B) [20]transportMask
//
// flags: bit0=压缩可用, bit1=UDP 可用
func HandshakeOKPayload(sessionID uint64, transportType byte, chunkSize, heartbeat int, flags byte, dictID uint16, transportMask byte) []byte {
	p := make([]byte, 21)
	binary.BigEndian.PutUint64(p[0:8], sessionID)
	p[8] = transportType
	binary.BigEndian.PutUint32(p[9:13], uint32(chunkSize))
	binary.BigEndian.PutUint32(p[13:17], uint32(heartbeat))
	p[17] = flags
	binary.BigEndian.PutUint16(p[18:20], dictID)
	p[20] = transportMask // 可用传输层位掩码：bit0=TCP, bit1=KCP, bit2=QUIC
	return p
}

// ParseHandshakeOKPayload 解析握手成功响应
func ParseHandshakeOKPayload(payload []byte) (sessionID uint64, transportType byte, chunkSize, heartbeat int, compressionEnabled, udpSupported bool, dictID uint16, transportMask byte, err error) {
	if len(payload) < 21 {
		err = errors.New("mcpx: 握手成功帧过短")
		return
	}
	sessionID = binary.BigEndian.Uint64(payload[0:8])
	transportType = payload[8]
	chunkSize = int(binary.BigEndian.Uint32(payload[9:13]))
	heartbeat = int(binary.BigEndian.Uint32(payload[13:17]))
	flags := payload[17]
	compressionEnabled = (flags & 0x01) != 0
	udpSupported = (flags & 0x02) != 0
	dictID = binary.BigEndian.Uint16(payload[18:20])
	transportMask = payload[20]
	return
}

// OpenPayload 构造 OPEN 帧 payload：[1B hostLen][host][2B port]
func OpenPayload(host string, port int) []byte {
	h := []byte(host)
	p := make([]byte, 3+len(h))
	p[0] = byte(len(h))
	copy(p[1:], h)
	binary.BigEndian.PutUint16(p[1+len(h):], uint16(port))
	return p
}

// ParseOpenPayload 解析 OPEN 帧 payload
func ParseOpenPayload(payload []byte) (host string, port int, err error) {
	if len(payload) < 3 {
		err = errors.New("mcpx: OPEN 帧过短")
		return
	}
	hostLen := int(payload[0])
	if len(payload) < 1+hostLen+2 {
		err = errors.New("mcpx: OPEN 地址不完整")
		return
	}
	host = string(payload[1 : 1+hostLen])
	port = int(binary.BigEndian.Uint16(payload[1+hostLen : 3+hostLen]))
	return
}

// PingPayload 构造 PING 帧：[8B timestamp][2B sessionIdHi][1B transportType]
func PingPayload(timestamp uint64, sessionIDHi uint16, transportType byte) []byte {
	p := make([]byte, 11)
	binary.BigEndian.PutUint64(p[0:8], timestamp)
	binary.BigEndian.PutUint16(p[8:10], sessionIDHi)
	p[10] = transportType
	return p
}

// ParsePingPayload 解析 PING
func ParsePingPayload(payload []byte) (timestamp uint64, sessionIDHi uint16, transportType byte, err error) {
	if len(payload) < 10 {
		err = errors.New("mcpx: PING 帧过短")
		return
	}
	timestamp = binary.BigEndian.Uint64(payload[0:8])
	sessionIDHi = binary.BigEndian.Uint16(payload[8:10])
	if len(payload) >= 11 {
		transportType = payload[10]
	}
	return
}

// PongPayload 构造 PONG 帧：[8B serverTimestamp][8B clientTimestamp][2B rttMs][1B lossPct][1B transportType][4B pathScore]
func PongPayload(serverTime, clientTime uint64, rttMs uint16, lossPct byte, transportType byte, pathScore uint32) []byte {
	p := make([]byte, 24)
	binary.BigEndian.PutUint64(p[0:8], serverTime)
	binary.BigEndian.PutUint64(p[8:16], clientTime)
	binary.BigEndian.PutUint16(p[16:18], rttMs)
	p[18] = lossPct
	p[19] = transportType
	binary.BigEndian.PutUint32(p[20:24], pathScore)
	return p
}

// ParsePongPayload 解析 PONG
func ParsePongPayload(payload []byte) (serverTime, clientTime uint64, rttMs uint16, lossPct byte, transportType byte, pathScore uint32, err error) {
	if len(payload) < 20 {
		err = errors.New("mcpx: PONG 帧过短")
		return
	}
	serverTime = binary.BigEndian.Uint64(payload[0:8])
	clientTime = binary.BigEndian.Uint64(payload[8:16])
	rttMs = binary.BigEndian.Uint16(payload[16:18])
	lossPct = payload[18]
	if len(payload) >= 24 {
		transportType = payload[19]
		pathScore = binary.BigEndian.Uint32(payload[20:24])
	}
	return
}

// UDPBindPayload 构造 UDP 绑定请求
func UDPBindPayload(preferredPort uint16) []byte {
	p := make([]byte, 3)
	p[0] = 0 // 保留
	binary.BigEndian.PutUint16(p[1:3], preferredPort)
	return p
}

// UDPBindOKPayload 构造 UDP 绑定响应：[2B allocatedPort]
func UDPBindOKPayload(port uint16) []byte {
	p := make([]byte, 2)
	binary.BigEndian.PutUint16(p, port)
	return p
}

// UDPDataPayload 构造 UDP 数据帧：[2B port][1B addrLen][addr][data]
func UDPDataPayload(addr string, port int, data []byte) []byte {
	addrBytes := []byte(addr)
	p := make([]byte, 3+len(addrBytes)+len(data))
	binary.BigEndian.PutUint16(p[0:2], uint16(port))
	p[2] = byte(len(addrBytes))
	copy(p[3:3+len(addrBytes)], addrBytes)
	copy(p[3+len(addrBytes):], data)
	return p
}

// ParseUDPDataPayload 解析 UDP 数据帧
func ParseUDPDataPayload(payload []byte) (addr string, port int, data []byte, err error) {
	if len(payload) < 4 {
		err = errors.New("mcpx: UDP 数据帧过短")
		return
	}
	port = int(binary.BigEndian.Uint16(payload[0:2]))
	addrLen := int(payload[2])
	if len(payload) < 3+addrLen {
		err = errors.New("mcpx: UDP 地址不完整")
		return
	}
	addr = string(payload[3 : 3+addrLen])
	data = payload[3+addrLen:]
	return
}

// TransportProbePayload 构造传输层探测帧
func TransportProbePayload(probeID uint32, transportType byte, timestamp uint64) []byte {
	p := make([]byte, 13)
	binary.BigEndian.PutUint32(p[0:4], probeID)
	p[4] = transportType
	binary.BigEndian.PutUint64(p[5:13], timestamp)
	return p
}

// ParseTransportProbePayload 解析传输层探测载荷
func ParseTransportProbePayload(payload []byte) (probeID uint32, transportType byte, timestamp uint64, err error) {
	if len(payload) < 13 {
		return 0, 0, 0, errors.New("invalid transport probe payload length")
	}
	probeID = binary.BigEndian.Uint32(payload[0:4])
	transportType = payload[4]
	timestamp = binary.BigEndian.Uint64(payload[5:13])
	return
}

// TransportSwitchPayload 构造传输层切换指令
func TransportSwitchPayload(newTransport byte, reason byte, gracePeriodMs uint32) []byte {
	p := make([]byte, 6)
	p[0] = newTransport
	p[1] = reason
	binary.BigEndian.PutUint32(p[2:6], gracePeriodMs)
	return p
}

// PathQualityPayload 构造路径质量上报
func PathQualityPayload(transportType byte, rttMs uint32, lossPct byte, bandwidthKbps uint32, jitterMs uint32) []byte {
	p := make([]byte, 15)
	p[0] = transportType
	binary.BigEndian.PutUint32(p[1:5], rttMs)
	p[5] = lossPct
	binary.BigEndian.PutUint32(p[6:10], bandwidthKbps)
	binary.BigEndian.PutUint32(p[10:14], jitterMs)
	p[14] = 0 // reserved
	return p
}

// ParsePathQualityPayload 解析路径质量上报
func ParsePathQualityPayload(payload []byte) (transportType byte, rttMs uint32, lossPct byte, bandwidthKbps uint32, jitterMs uint32, err error) {
	if len(payload) < 15 {
		err = errors.New("mcpx: 路径质量帧过短")
		return
	}
	transportType = payload[0]
	rttMs = binary.BigEndian.Uint32(payload[1:5])
	lossPct = payload[5]
	bandwidthKbps = binary.BigEndian.Uint32(payload[6:10])
	jitterMs = binary.BigEndian.Uint32(payload[10:14])
	return
}

// ---------------- 会话状态管理 ----------------

// TransportState 单个传输层的状态
type TransportState struct {
	TransportType byte
	Conn          interface{} // net.Conn 或 KCP/QUIC 连接
	RTT           uint32      // 当前 RTT（毫秒）
	LossPct       byte        // 丢包率（0-255）
	Bandwidth     uint32      // 估算带宽
	Jitter        uint32      // 抖动
	LastPing      int64       // 上次 PING 时间
	Active        bool        // 是否活跃
	ProbeCount    uint32      // 探测次数
	Score         uint32      // 综合评分（越低越好）
	mu            sync.Mutex
}

// SessionState 会话状态（用于差分编码、序列号追踪、多传输层管理）
type SessionState struct {
	mu             sync.Mutex
	sendSeq        uint32
	recvSeq        uint32
	lastSent       []byte
	lastRecv       []byte
	compressDict   []byte // zstd 字典（占位）
	decompressDict []byte

	// 多传输层管理
	transports       map[byte]*TransportState // key: TransportType
	PrimaryTransport byte                     // 当前主传输层
	BackupTransports []byte                   // 备用传输层
	TransportMask    byte                     // 可用传输层位掩码
	LastSwitch       int64                    // 上次切换时间
	SwitchCooldown   int64                    // 切换冷却时间（毫秒）
}

func NewSessionState() *SessionState {
	return &SessionState{
		transports:     make(map[byte]*TransportState),
		TransportMask:  0x01, // 默认仅 TCP
		SwitchCooldown: 5000, // 5秒冷却
	}
}

func (s *SessionState) NextSendSeq() uint32 {
	s.mu.Lock()
	defer s.mu.Unlock()
	seq := s.sendSeq
	s.sendSeq++
	return seq
}

func (s *SessionState) CheckRecvSeq(seq uint32) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if seq != s.recvSeq {
		// 简单处理：强制同步
		s.recvSeq = seq + 1
		return false
	}
	s.recvSeq++
	return true
}

func (s *SessionState) UpdateLastSent(data []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.lastSent = append([]byte(nil), data...)
}

func (s *SessionState) GetLastSent() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]byte(nil), s.lastSent...)
}

func (s *SessionState) UpdateLastRecv(data []byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.lastRecv = append([]byte(nil), data...)
}

func (s *SessionState) GetLastRecv() []byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]byte(nil), s.lastRecv...)
}

// Transport 管理方法

func (s *SessionState) AddTransport(tType byte, conn interface{}) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.transports[tType] = &TransportState{
		TransportType: tType,
		Conn:          conn,
		Active:        true,
	}
	s.TransportMask |= (1 << tType)
	if s.PrimaryTransport == 0 {
		s.PrimaryTransport = tType
	} else {
		s.BackupTransports = append(s.BackupTransports, tType)
	}
}

func (s *SessionState) GetTransport(tType byte) *TransportState {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.transports[tType]
}

func (s *SessionState) GetPrimaryTransport() *TransportState {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.transports[s.PrimaryTransport]
}

func (s *SessionState) UpdateTransportRTT(tType byte, rtt uint32) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ts, ok := s.transports[tType]; ok {
		ts.RTT = rtt
		ts.LastPing = time.Now().UnixMilli()
		ts.recalculateScore()
	}
}

func (s *SessionState) UpdateTransportLoss(tType byte, lossPct byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ts, ok := s.transports[tType]; ok {
		ts.LossPct = lossPct
		ts.recalculateScore()
	}
}

func (s *SessionState) UpdateTransportBandwidth(tType byte, bandwidthKbps uint32) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ts, ok := s.transports[tType]; ok {
		ts.Bandwidth = bandwidthKbps
		ts.recalculateScore()
	}
}

func (s *SessionState) UpdateTransportJitter(tType byte, jitterMs uint32) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ts, ok := s.transports[tType]; ok {
		ts.Jitter = jitterMs
		ts.recalculateScore()
	}
}

func (ts *TransportState) recalculateScore() {
	// 综合评分：RTT 权重最高，丢包其次，带宽和抖动辅助
	// 评分越低越好
	ts.Score = ts.RTT*100 + uint32(ts.LossPct)*500 + (1000000/uint32(ts.Bandwidth+1))*10 + ts.Jitter*5
}

// ShouldSwitch 判断是否应该切换主传输层
func (s *SessionState) ShouldSwitch() (bool, byte) {
	s.mu.Lock()
	defer s.mu.Unlock()

	now := time.Now().UnixMilli()
	if now-s.LastSwitch < s.SwitchCooldown {
		return false, 0
	}

	primary := s.transports[s.PrimaryTransport]
	if primary == nil {
		return false, 0
	}

	// 寻找更好的备用传输层
	var bestBackup byte = 0
	var bestScore uint32 = primary.Score
	for _, bt := range s.BackupTransports {
		if ts := s.transports[bt]; ts != nil && ts.Active {
			if ts.Score < bestScore {
				bestScore = ts.Score
				bestBackup = bt
			}
		}
	}

	if bestBackup != 0 && bestScore < primary.Score*80/100 { // 至少好 20% 才切换
		return true, bestBackup
	}
	return false, 0
}

func (s *SessionState) SwitchPrimaryTransport(newTransport byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	oldPrimary := s.PrimaryTransport
	s.PrimaryTransport = newTransport

	// 将旧主传输层加入备用列表
	found := false
	for i, bt := range s.BackupTransports {
		if bt == newTransport {
			s.BackupTransports[i] = oldPrimary
			found = true
			break
		}
	}
	if !found && oldPrimary != newTransport {
		s.BackupTransports = append(s.BackupTransports, oldPrimary)
	}
	s.LastSwitch = time.Now().UnixMilli()
}

func (s *SessionState) GetTransportMask() byte {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.TransportMask
}

func (s *SessionState) MarkTransportInactive(tType byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if ts, ok := s.transports[tType]; ok {
		ts.Active = false
	}
}
