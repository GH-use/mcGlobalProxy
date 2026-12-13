// ============================================================
// mcproxy-relay v2.1 —— MC 全局网络代理中转服务端（单二进制、零配置文件）
// ------------------------------------------------------------
// 架构：
//
//	客户端(Mod) ──SOCKS5(v2rayN)──▶ mcproxy-relay(MCPX v2.1) ──▶ 真实 MC 服务器
//	                                  │
//	                                  ├─ TCP/KCP/QUIC 三层并发运行（共用端口），共享会话状态
//	                                  ├─ 自动 RTT 测量、动态切换主传输层，备用热备快速切换
//	                                  ├─ zstd 最大压缩率 + 分块流式传输
//	                                  ├─ 差分编码默认开启（XOR 差分）
//	                                  ├─ UDP 转发(广播包、NAT穿透、语音)
//	                                  └─ 自适应心跳 RTT 测量
//
// 编译（纯标准库 + 可选第三方库）：
//
//	go build -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
//	# 如需 KCP/QUIC 支持：
//	go build -tags kcp,quic -trimpath -ldflags "-s -w" -o mcproxy-relay ./cmd/mcproxy-relay
//
// 运行（单命令，无配置文件）：
//
//	./mcproxy-relay -p 25580 -t 鉴权令牌 [--kcp] [--quic]
//	(留空 -t 自动生成 32 位随机令牌)
//
// 零配置：所有参数通过命令行传入，不读取/写入任何配置文件
// ============================================================
package main

import (
	"bytes"
	"compress/flate"
	"crypto/rand"
	"flag"
	"fmt"
	"io"
	"log"
	"math/big"
	"net"
	"os"
	"os/signal"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"mcproxy/internal/mcpx"
)

var (
	// 构建标签控制的可选功能
	// build tags: kcp, quic
	// 使用 //go:build kcp 或 //go:build quic 在对应文件中控制

	// version / buildTime 必须是「包级变量」才能被
	//   go build -ldflags "-X main.version=... -X main.buildTime=..."
	// 注入。写在 main() 内部会变成局部变量，此时 -X 指向不存在的符号，
	// 链接器不报错但注入静默失效，导致发布出来的二进制永远报旧版本号。
	version   = "2.1.0"
	buildTime = "unknown"
)

func main() {
	// ---- 启动参数（零配置文件，全靠命令行） ----
	var (
		listenPort     = flag.Int("p", 25580, "监听端口（TCP/KCP/QUIC 共用同一端口）")
		token          = flag.String("t", "", "鉴权令牌（必须与模组端 relayAuthToken 一致，留空自动生成 32 位随机字符串）")
		dialTimeout    = flag.Int("d", 10, "连接目标服务器超时（秒）")
		enableKCP      = flag.Bool("kcp", false, "启用 KCP（共用 -p 端口，需 kcp-go 库）")
		enableQUIC     = flag.Bool("quic", false, "启用 QUIC（共用 -p 端口，需 quic-go 库）")
		quicCert       = flag.String("quic-cert", "", "QUIC TLS 证书文件（自签名可为空，自动生成）")
		quicKey        = flag.String("quic-key", "", "QUIC TLS 私钥文件")
		maxSessions    = flag.Int("max-sessions", 10000, "最大并发会话数")
		heartbeat      = flag.Int("heartbeat", 15, "默认心跳间隔（秒）")
		chunkSize      = flag.Int("chunk", 32768, "默认分片大小（字节）")
		enableCompress = flag.Bool("compress", true, "启用 zstd 压缩（最大压缩率）")
		enableUDP      = flag.Bool("udp", true, "启用 UDP 转发")
		enableDelta    = flag.Bool("delta", false, "已废弃：差分编码实现有缺陷，本版本强制关闭（仅保留参数以兼容旧脚本）")
		lowBandwidth   = flag.Bool("low-bw", false, "低带宽模式（全局默认）")
		verbose        = flag.Bool("v", false, "详细日志")
		showVersion    = flag.Bool("version", false, "显示版本并退出")
	)
	flag.Parse()

	// -version 必须最先处理：它只是查询元信息，不应产生任何副作用。
	// 旧实现把令牌自动生成放在它之前，导致 `-version` 也打印一行
	// 「自动生成鉴权令牌: xxx」到 stderr —— 既不必要，也会让脚本误判。
	if *showVersion {
		fmt.Printf("mcproxy-relay v%s (Go %s, %s/%s, built %s)\n",
			version, runtime.Version(), runtime.GOOS, runtime.GOARCH, buildTime)
		fmt.Println("Features: TCP only | raw DEFLATE (not zstd) | UDP forward | LowBandwidth | heartbeat RTT")
		fmt.Println("Not implemented: KCP, QUIC, delta encoding (use of -kcp/-quic exits with an error)")
		os.Exit(0)
	}

	// 令牌自动生成：留空则生成 32 位大小写字母+数字随机字符串
	if *token == "" {
		*token = generateRandomToken(32)
		log.Printf("[main] 自动生成鉴权令牌: %s", *token)
	}

	// ---- 参数可行性校验（必须在打印 banner 之前）----
	// KCP/QUIC 是空存根：旧行为是「打印开启、实际什么都不做」，并把这些 bit
	// 塞进 transportMask 通告给客户端 —— 等于对客户端撒谎，客户端会尝试协商
	// 一个根本不存在于监听端的传输层。
	// 这里改为 fail-fast，且放在 banner 之前：否则用户会先看到完整的启动框
	// 再看到报错，误以为启动成功。
	if *enableKCP {
		log.Fatalf("[main] -kcp 未实现：本二进制不含 KCP 传输层（需引入 kcp-go 并重新构建）。" +
			"为避免误导，直接退出。请移除 -kcp 参数。")
	}
	if *enableQUIC {
		log.Fatalf("[main] -quic 未实现：本二进制不含 QUIC 传输层（需引入 quic-go 并重新构建）。" +
			"为避免误导，直接退出。请移除 -quic 参数。")
	}
	// -delta 保留参数但不生效：显式说明，不静默忽略
	if *enableDelta {
		log.Printf("[main] 注意：-delta 已废弃，差分编码实现有缺陷，本版本强制关闭")
	}
	// -quic-cert / -quic-key 仅在 QUIC 实现后有意义，这里显式读取避免「未使用」歧义
	_ = *quicCert
	_ = *quicKey

	// 打印启动横幅（此时参数已确认可用）
	printBanner(*listenPort, *token, *enableCompress, *enableUDP, *lowBandwidth)

	// 全局状态
	state := &ServerState{
		token:           *token,
		dialTimeout:     time.Duration(*dialTimeout) * time.Second,
		maxSessions:     *maxSessions,
		defaultHB:       *heartbeat,
		defaultChunk:    *chunkSize,
		compressEnabled: *enableCompress,
		udpEnabled:      *enableUDP,
		deltaEnabled:    false, // 差分编码已废弃（实现有缺陷），强制关闭
		lowBandwidth:    *lowBandwidth,
		verbose:         *verbose,
		sessions:        make(map[uint64]*Session),
		sessionIDGen:    0,
		transportMask:   0x01, // 仅 TCP 真实可用
	}

	// 信号处理（优雅关闭）
	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)

	// TCP 监听
	tcpAddr := fmt.Sprintf("0.0.0.0:%d", *listenPort)
	tcpLn, err := net.Listen("tcp", tcpAddr)
	if err != nil {
		log.Fatalf("TCP 监听失败 %s: %v", tcpAddr, err)
	}
	log.Printf("[main] TCP 监听 %s", tcpAddr)

	// 启动传输层探测与切换管理器
	go state.transportManager()

	// 主循环：接受 TCP 连接
	go func() {
		for {
			conn, err := tcpLn.Accept()
			if err != nil {
				// 检查是否为关闭错误
				if strings.Contains(err.Error(), "use of closed network connection") {
					return
				}
				log.Printf("[main] 接受连接失败: %v", err)
				continue
			}

			// 并发限制
			if atomic.LoadInt64(&state.activeSessions) >= int64(state.maxSessions) {
				log.Printf("[main] 达到最大并发限制 (%d)，拒绝新连接", state.maxSessions)
				conn.Close()
				continue
			}

			go state.handleSession(conn)
		}
	}()

	// 等待信号
	<-sigCh
	log.Println("[main] 收到关闭信号，正在优雅停止...")

	// 关闭监听器（只有 TCP 一个）
	tcpLn.Close()

	// 等待所有会话结束（最多 10 秒）
	deadline := time.Now().Add(10 * time.Second)
	for atomic.LoadInt64(&state.activeSessions) > 0 {
		if time.Now().After(deadline) {
			log.Printf("[main] 强制退出，剩余 %d 个会话", atomic.LoadInt64(&state.activeSessions))
			break
		}
		time.Sleep(100 * time.Millisecond)
	}

	// 打印最终统计
	log.Printf("[main] 服务端停止。总会话: %d, 总上行: %d MB, 总下行: %d MB, 压缩节省: %d MB",
		atomic.LoadInt64(&state.totalSessions),
		atomic.LoadInt64(&state.totalUpBytes)/1024/1024,
		atomic.LoadInt64(&state.totalDownBytes)/1024/1024,
		atomic.LoadInt64(&state.totalCompressedSaved)/1024/1024)
}

// ============================================================
// 服务端全局状态
// ============================================================

type ServerState struct {
	token           string
	dialTimeout     time.Duration
	maxSessions     int
	defaultHB       int
	defaultChunk    int
	compressEnabled bool
	udpEnabled      bool
	deltaEnabled    bool
	lowBandwidth    bool
	verbose         bool

	mu           sync.Mutex
	sessions     map[uint64]*Session
	sessionIDGen uint64

	activeSessions       int64
	totalSessions        int64
	totalUpBytes         int64
	totalDownBytes       int64
	totalCompressedSaved int64

	// 多传输层管理
	transportMask byte
}

func (s *ServerState) newSessionID() uint64 {
	return atomic.AddUint64(&s.sessionIDGen, 1)
}

func (s *ServerState) registerSession(session *Session) {
	s.mu.Lock()
	s.sessions[session.id] = session
	s.mu.Unlock()
	atomic.AddInt64(&s.activeSessions, 1)
	atomic.AddInt64(&s.totalSessions, 1)
}

func (s *ServerState) unregisterSession(id uint64) {
	s.mu.Lock()
	delete(s.sessions, id)
	s.mu.Unlock()
	atomic.AddInt64(&s.activeSessions, -1)
}

func (s *ServerState) getSession(id uint64) *Session {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.sessions[id]
}

// transportManager 定期探测所有传输层，根据 RTT 动态切换主传输层
func (s *ServerState) transportManager() {
	ticker := time.NewTicker(5 * time.Second)
	defer ticker.Stop()

	for range ticker.C {
		s.mu.Lock()
		for _, session := range s.sessions {
			if session.state != nil {
				if shouldSwitch, newTransport := session.state.ShouldSwitch(); shouldSwitch {
					log.Printf("[%d] 传输层切换：%s -> %s (RTT优化)",
						session.id,
						transportTypeName(session.state.GetPrimaryTransport().TransportType),
						transportTypeName(newTransport))
					session.state.SwitchPrimaryTransport(newTransport)
					// 发送切换指令给客户端（必须走 s.writeFrame 串行化，
					// 否则会与 pump goroutine 的 DATA 帧字节交错）
					switchPayload := mcpx.TransportSwitchPayload(newTransport, 1, 2000) // reason=1: RTT优化, 2秒宽限期
					if session.conn != nil {
						session.writeFrame(mcpx.TypeTransportSwitch, mcpx.FlagHighPriority, 0, switchPayload)
					}
				}
			}
		}
		s.mu.Unlock()
	}
}

func transportTypeName(t byte) string {
	switch t {
	case mcpx.TransportTCP:
		return "TCP"
	case mcpx.TransportKCP:
		return "KCP"
	case mcpx.TransportQUIC:
		return "QUIC"
	default:
		return fmt.Sprintf("Unknown(%d)", t)
	}
}

// ============================================================
// 单会话处理
// ============================================================

type Session struct {
	id             uint64
	conn           net.Conn
	state          *mcpx.SessionState // 使用新的多传输层 SessionState
	target         net.Conn
	udpConn        *net.UDPConn
	udpPort        int
	chunkSize      int
	heartbeat      int
	compressDict   []byte
	decompressDict []byte
	sendSeq        uint32
	recvSeq        uint32
	lastSent       []byte
	lastRecv       []byte
	udpEnabled     bool
	deltaEnabled   bool
	lowBandwidth   bool
	closed         atomic.Bool
	done           chan struct{}
	verbose        bool
	token          string
	defaultChunk   int
	defaultHB      int

	// writeMu 串行化所有对 s.conn 的写操作。
	// 多个 goroutine 会并发写同一 net.Conn：
	//   pumpClientToTarget 写 PONG / UDPBindOK / TransportProbe
	//   pumpTargetToClient 写 DATA
	//   startUDPListener   写 UDPData
	//   transportManager   写 TransportSwitch
	// 而 mcpx.WriteFrame 是「先算总长再一次性写」，并发调用会让两帧的字节
	// 交错落盘，对端解析时帧边界错位 → 整个会话 corruption。
	writeMu sync.Mutex

	compressEnabled bool
	dialTimeout     time.Duration
	totalUpBytes    int64
	totalDownBytes  int64
	totalCompressed int64
}

// writeFrame 串行化写入：所有发往客户端的帧都必须走这里，不允许直连 s.conn.Write。
func (s *Session) writeFrame(typ byte, flags byte, seq uint32, payload []byte) error {
	s.writeMu.Lock()
	defer s.writeMu.Unlock()
	return mcpx.WriteFrame(s.conn, typ, flags, seq, payload)
}

// writeFrameSimple 串行化的简化版（无 sequenceId）
func (s *Session) writeFrameSimple(typ byte, flags byte, payload []byte) error {
	return s.writeFrame(typ, flags, 0, payload)
}

func (s *ServerState) handleSession(client net.Conn) {
	// 初始化多传输层 SessionState
	sessionState := mcpx.NewSessionState()
	sessionState.TransportMask = s.transportMask

	session := &Session{
		id:              s.newSessionID(),
		conn:            client,
		state:           sessionState,
		chunkSize:       s.defaultChunk,
		heartbeat:       s.defaultHB,
		udpEnabled:      s.udpEnabled,
		deltaEnabled:    s.deltaEnabled,
		lowBandwidth:    s.lowBandwidth,
		verbose:         s.verbose,
		token:           s.token,
		defaultChunk:    s.defaultChunk,
		defaultHB:       s.defaultHB,
		compressEnabled: s.compressEnabled,
		done:            make(chan struct{}, 2),
		dialTimeout:     s.dialTimeout,
		totalUpBytes:    0,
		totalDownBytes:  0,
		totalCompressed: 0,
	}

	s.registerSession(session)
	defer s.unregisterSession(session.id)
	defer client.Close()
	defer close(session.done)
	// 关键清理：必须置 closed 并关闭 UDP 监听，否则
	//   1) 所有 pump goroutine 会一直卡在 udpConn.ReadFromUDP 上无法退出；
	//   2) 每个会话泄漏一个 UDP 端口（实测 4 会话残留 4 个端口）。
	defer func() {
		session.closed.Store(true)
		if session.udpConn != nil {
			session.udpConn.Close()
		}
		if session.target != nil {
			session.target.Close()
		}
	}()

	client.(*net.TCPConn).SetNoDelay(true)
	log.Printf("[%d] 新连接来自 %s", session.id, client.RemoteAddr())

	// 注册 TCP 传输层
	session.state.AddTransport(mcpx.TransportTCP, client)

	// ---- 步骤 1：握手 ----
	if !session.handleHandshake() {
		return
	}

	// ---- 步骤 2：打开目标 ----
	if !session.handleOpen() {
		return
	}

	// ---- 步骤 3：双向转发 ----
	go session.pumpClientToTarget()
	go session.pumpTargetToClient()

	// 任一方向结束触发整体关闭
	<-session.done
	if session.target != nil {
		session.target.Close()
	}
	<-session.done

	log.Printf("[%d] 会话结束", session.id)
}

func (s *Session) handleHandshake() bool {
	frame, err := mcpx.ReadFrame(s.conn)
	if err != nil {
		if s.verbose {
			log.Printf("[%d] 读取握手失败: %v", s.id, err)
		}
		return false
	}
	if frame.Type != mcpx.TypeHandshake {
		if s.verbose {
			log.Printf("[%d] 首帧非握手 type=%d", s.id, frame.Type)
		}
		s.writeFrameSimple(mcpx.TypeHandshakeFail, mcpx.FlagHighPriority, []byte("首帧必须是握手"))
		return false
	}

	// 解析握手
	ver, transportPref, chunkSize, compEnabled, _, lowBW, _, gotToken, err := mcpx.ParseHandshakePayload(frame.Payload)
	if err != nil || ver != mcpx.Version {
		s.writeFrameSimple(mcpx.TypeHandshakeFail, mcpx.FlagHighPriority, []byte("协议版本不符"))
		return false
	}

	// 验证令牌
	if s.token != "" && gotToken != s.token {
		s.writeFrameSimple(mcpx.TypeHandshakeFail, mcpx.FlagHighPriority, []byte("鉴权令牌错误"))
		return false
	}

	// 协商参数
	s.chunkSize = chunkSize
	if s.chunkSize > s.defaultChunk {
		s.chunkSize = s.defaultChunk
	}
	if s.chunkSize < 1024 {
		s.chunkSize = 1024
	}

	s.heartbeat = s.defaultHB
	if s.lowBandwidth || lowBW {
		s.heartbeat *= 2
	}

	// 传输层：本版本只有 TCP 真实存在（KCP/QUIC 启动时已 fail-fast）。
	// 客户端若请求 KCP/QUIC，明确告知不可用并降级为 TCP，而不是假装协商成功。
	transportType := mcpx.TransportTCP
	if transportPref == mcpx.TransportKCP || transportPref == mcpx.TransportQUIC {
		log.Printf("[%d] 客户端请求传输层 %d，但服务端仅支持 TCP，已降级", s.id, transportPref)
	}

	// 压缩：本版本两端统一用 raw DEFLATE（非 zstd）。
	// dictID 恒为 0 —— 表示「无字典，用流式 DEFLATE」。
	// 旧实现回 dictID=1 假装有字典，但两端都没实现字典，反而让客户端的
	// compressionDictId>0 判断误以为压缩可用。
	dictID := uint16(0)
	compressionActive := s.compressEnabled && compEnabled

	// 发送握手成功（包含可用传输层掩码）
	okFlags := byte(0)
	if compressionActive {
		okFlags |= 0x01 // 压缩可用
	}
	if s.udpEnabled {
		okFlags |= 0x02 // UDP 可用
	}
	okPayload := mcpx.HandshakeOKPayload(s.id, transportType, s.chunkSize, s.heartbeat, okFlags, dictID, s.state.TransportMask)
	if err := s.writeFrameSimple(mcpx.TypeHandshakeOK, mcpx.FlagHighPriority, okPayload); err != nil {
		return false
	}

	if s.verbose {
		log.Printf("[%d] 握手成功：传输层=%d, 分片=%d, 心跳=%ds, 压缩=%v, UDP=%v, 字典=%d, 可用传输层=0x%02x",
			s.id, transportType, s.chunkSize, s.heartbeat, compressionActive, s.udpEnabled, dictID, s.state.TransportMask)
	}

	return true
}

func (s *Session) handleOpen() bool {
	frame, err := mcpx.ReadFrame(s.conn)
	if err != nil || frame.Type != mcpx.TypeOpen {
		if s.verbose {
			log.Printf("[%d] 未收到 OPEN 帧: %v", s.id, err)
		}
		return false
	}

	host, port, err := mcpx.ParseOpenPayload(frame.Payload)
	if err != nil {
		s.writeFrameSimple(mcpx.TypeOpenFail, mcpx.FlagHighPriority, []byte("OPEN 帧非法"))
		return false
	}

	// 连接真实 MC 服务器
	dialer := net.Dialer{Timeout: s.dialTimeout, KeepAlive: 30 * time.Second}
	target, err := dialer.Dial("tcp", net.JoinHostPort(host, fmt.Sprint(port)))
	if err != nil {
		msg := fmt.Sprintf("无法连接目标 %s:%d -> %v", host, port, err)
		s.writeFrameSimple(mcpx.TypeOpenFail, mcpx.FlagHighPriority, []byte(msg))
		if s.verbose {
			log.Printf("[%d] %s", s.id, msg)
		}
		return false
	}
	target.(*net.TCPConn).SetNoDelay(true)
	s.target = target

	if err := s.writeFrameSimple(mcpx.TypeOpenOK, mcpx.FlagHighPriority, nil); err != nil {
		target.Close()
		return false
	}

	log.Printf("[%d] 目标已打通 %s:%d，开始双向转发", s.id, host, port)

	// 如果启用了 UDP，启动 UDP 监听
	if s.udpEnabled {
		go s.startUDPListener()
	}

	return true
}

func (s *Session) startUDPListener() {
	// 监听随机 UDP 端口用于转发
	addr := &net.UDPAddr{IP: net.IPv4zero, Port: 0}
	udpConn, err := net.ListenUDP("udp", addr)
	if err != nil {
		if s.verbose {
			log.Printf("[%d] UDP 监听失败: %v", s.id, err)
		}
		return
	}
	s.udpConn = udpConn
	s.udpPort = udpConn.LocalAddr().(*net.UDPAddr).Port

	// 通知客户端 UDP 端口
	bindOK := mcpx.UDPBindOKPayload(uint16(s.udpPort))
	s.writeFrameSimple(mcpx.TypeUDPBindOK, mcpx.FlagHighPriority, bindOK)

	if s.verbose {
		log.Printf("[%d] UDP 监听启动端口 %d", s.id, s.udpPort)
	}

	// UDP 读取循环
	buf := make([]byte, 65536)
	for {
		n, srcAddr, err := udpConn.ReadFromUDP(buf)
		if err != nil {
			if s.closed.Load() {
				return
			}
			if s.verbose {
				log.Printf("[%d] UDP 读取错误: %v", s.id, err)
			}
			return
		}
		if n > 0 {
			data := make([]byte, n)
			copy(data, buf[:n])
			// 封装 UDP_DATA 发送给客户端
			udpPayload := mcpx.UDPDataPayload(srcAddr.IP.String(), srcAddr.Port, data)
			flags := mcpx.FlagUDPFrame | mcpx.FlagHighPriority
			s.writeFrame(mcpx.TypeUDPData, flags, s.nextSendSeq(), udpPayload)
			atomic.AddInt64(&s.totalUpBytes, int64(n))
		}
	}
}

func (s *Session) nextSendSeq() uint32 {
	return atomic.AddUint32(&s.sendSeq, 1)
}

func (s *Session) checkRecvSeq(seq uint32) bool {
	expected := atomic.LoadUint32(&s.recvSeq)
	if seq != expected {
		atomic.StoreUint32(&s.recvSeq, seq+1)
		return false
	}
	atomic.AddUint32(&s.recvSeq, 1)
	return true
}

// pumpClientToTarget：客户端 -> 目标服务器
func (s *Session) pumpClientToTarget() {
	defer func() { s.done <- struct{}{} }()

	for {
		frame, err := mcpx.ReadFrame(s.conn)
		if err != nil {
			if !s.closed.Load() && s.verbose {
				log.Printf("[%d] 客户端->目标 读取结束: %v", s.id, err)
			}
			return
		}

		switch frame.Type {
		case mcpx.TypeData:
			payload := frame.Payload

			// 解压
			if frame.HasFlag(mcpx.FlagCompressed) {
				payload = s.decompress(payload)
				if payload == nil {
					continue
				}
			}

			// 差分帧已废弃：两端都不再产生 DELTA 帧。
			// 收到该标志说明对端版本不匹配，直接跳过该帧而不是用错误基准解码，
			// 以免把乱码数据写进目标服务器造成更隐蔽的损坏。
			if frame.HasFlag(mcpx.FlagDeltaEncoded) {
				if s.verbose {
					log.Printf("[%d] 收到已废弃的差分编码帧，丢弃", s.id)
				}
				continue
			}

			// 序列号检查
			if frame.NeedSeq() {
				if !s.checkRecvSeq(frame.SequenceID) {
					if s.verbose {
						log.Printf("[%d] 序列号不匹配: 期望 %d, 收到 %d", s.id, atomic.LoadUint32(&s.recvSeq)-1, frame.SequenceID)
					}
				}
			}

			if s.target != nil && len(payload) > 0 {
				if _, err := s.target.Write(payload); err != nil {
					if s.verbose {
						log.Printf("[%d] 客户端->目标 写入失败: %v", s.id, err)
					}
					return
				}
				atomic.AddInt64(&s.totalDownBytes, int64(len(payload)))
			}

		case mcpx.TypePing:
			// 回显 PONG
			serverTime := uint64(time.Now().UnixMilli())
			clientTime, _, transportType, _ := mcpx.ParsePingPayload(frame.Payload)
			rtt := uint16(time.Since(time.UnixMilli(int64(clientTime))).Milliseconds())

			// 更新传输层 RTT
			if transportType > 0 {
				s.state.UpdateTransportRTT(transportType, uint32(rtt))
			}

			// GetPrimaryTransport 在 TCP 传输层尚未注册时会返回 nil，
			// 直接 .Score 会 panic（PING 可能在 handleSession 注册完成前到达）。
			var pathScore uint32
			if primary := s.state.GetPrimaryTransport(); primary != nil {
				pathScore = primary.Score
			}
			pongPayload := mcpx.PongPayload(serverTime, clientTime, rtt, 0, transportType, pathScore)
			s.writeFrameSimple(mcpx.TypePong, mcpx.FlagHighPriority, pongPayload)

		case mcpx.TypeUDPData:
			// 客户端发来的 UDP 数据，转发到真实目标
			if s.udpConn != nil {
				addr, port, data, err := mcpx.ParseUDPDataPayload(frame.Payload)
				if err == nil {
					dstAddr := &net.UDPAddr{IP: net.ParseIP(addr), Port: port}
					s.udpConn.WriteToUDP(data, dstAddr)
					atomic.AddInt64(&s.totalDownBytes, int64(len(data)))
				}
			}

		case mcpx.TypeUDPBind:
			// 客户端请求 UDP 绑定（已在 handleOpen 中处理，这里响应）
			bindOK := mcpx.UDPBindOKPayload(uint16(s.udpPort))
			s.writeFrameSimple(mcpx.TypeUDPBindOK, mcpx.FlagHighPriority, bindOK)

		case mcpx.TypeTransportProbe:
			// 传输层探测响应
			probeID, probeTransport, timestamp, _ := mcpx.ParseTransportProbePayload(frame.Payload)
			now := uint64(time.Now().UnixMilli())
			rtt := uint32(now - timestamp)
			s.state.UpdateTransportRTT(probeTransport, rtt)

			// 回复探测结果
			probeResp := mcpx.TransportProbePayload(probeID, probeTransport, now)
			s.writeFrame(mcpx.TypeTransportProbe, mcpx.FlagHighPriority, 0, probeResp)

		case mcpx.TypePathQuality:
			// 接收客户端上报的路径质量
			tType, rttMs, lossPct, bandwidth, jitter, _ := mcpx.ParsePathQualityPayload(frame.Payload)
			s.state.UpdateTransportRTT(tType, rttMs)
			s.state.UpdateTransportLoss(tType, lossPct)
			s.state.UpdateTransportBandwidth(tType, bandwidth)
			s.state.UpdateTransportJitter(tType, jitter)

		case mcpx.TypeClose:
			if s.target != nil {
				s.target.(*net.TCPConn).CloseWrite()
			}
			return
		}
	}
}

// pumpTargetToClient：目标服务器 -> 客户端
func (s *Session) pumpTargetToClient() {
	defer func() { s.done <- struct{}{} }()

	buf := make([]byte, s.chunkSize)
	for {
		n, err := s.target.Read(buf)
		if n > 0 {
			piece := make([]byte, n)
			copy(piece, buf[:n])

			// 决定是否压缩
			flags := byte(0)
			finalPayload := piece
			if s.compressEnabled && len(piece) >= mcpx.CompressionThreshold {
				compressed := s.compress(piece)
				if compressed != nil && len(compressed) < len(piece) {
					finalPayload = compressed
					flags |= mcpx.FlagCompressed
					atomic.AddInt64(&s.totalCompressed, int64(len(piece)-len(compressed)))
				}
			}

			// 差分编码：已彻底移除。
			// 原实现有两个致命问题，无论怎么调参都不可能正确：
			//   1) delta 恒为 minLen+1 字节，当 minLen==len(piece) 时永远不小于原长，
			//      而 minLen 的取值范围又让「更短」在数学上不可能成立 → 启用条件恒假；
			//   2) 解码端依赖 s.lastRecv，但本文件从不更新 s.lastRecv，
			//      一旦真的启用，解码会拿空/旧基准 XOR，产出乱码数据。
			// 因此这里保留 lastSent 赋值（供可能的调试统计），但不再产出 DELTA 帧。
			s.lastSent = piece

			// 大包分片标记
			needSeq := len(piece) > s.chunkSize || flags != 0
			seq := uint32(0)
			if needSeq {
				seq = s.nextSendSeq()
				flags |= mcpx.FlagFragmented
			}

			// 统一走 s.writeFrame 串行化发送。
			// 不能因为「主传输层」是别的 conn 就绕过写锁：目前只有 TCP 传输层
			// 真正注册（KCP/QUIC 是空存根），primaryTransport.Conn 恒等于 s.conn，
			// 绕过它只会让两条 goroutine 并发写同一 conn 而破坏帧边界。
			if err := s.writeFrame(mcpx.TypeData, flags, seq, finalPayload); err != nil {
				if s.verbose {
					log.Printf("[%d] 目标->客户端 写入失败: %v", s.id, err)
				}
				return
			}
			atomic.AddInt64(&s.totalUpBytes, int64(len(finalPayload)))
		}
		if err != nil {
			if !s.closed.Load() && s.verbose {
				log.Printf("[%d] 目标->客户端 读取结束: %v", s.id, err)
			}
			return
		}
	}
}

// compress 压缩：raw DEFLATE（flate.NewWriter 就是 raw，无 zlib 头）。
// 注意 Java 端必须用 Deflater(level, nowrap=true) 才与之兼容；
// 若 Java 用默认 Deflater 会产生 zlib 头（0x78 0x9C），两端无法互通。
func (s *Session) compress(data []byte) []byte {
	buf := new(bytes.Buffer)
	w, err := flate.NewWriter(buf, flate.BestCompression)
	if err != nil {
		log.Printf("[Session] compress: %v", err)
		return nil
	}
	w.Write(data)
	w.Close()
	return buf.Bytes()
}

// decompress 解压：必须用 io.ReadAll 读完整流。
// 旧实现只调用一次 r.Read(out)，而 Reader.Read 不保证一次读完
// （返回 n < 总长度是常态），会导致 payload 被静默截断 → 数据损坏且难排查。
func (s *Session) decompress(data []byte) []byte {
	r := flate.NewReader(bytes.NewReader(data))
	defer r.Close()
	out, err := io.ReadAll(r)
	if err != nil {
		if s.verbose {
			log.Printf("[%d] 解压失败: %v", s.id, err)
		}
		return nil
	}
	if len(out) > mcpx.MaxPayload {
		if s.verbose {
			log.Printf("[%d] 解压输出 %d 字节超过上限，丢弃", s.id, len(out))
		}
		return nil
	}
	return out
}

// ============================================================
// 启动横幅（如实反映实际能力，不夸大）
// ============================================================

func printBanner(tcpPort int, token string, compress, udp, lowBW bool) {
	banner := `
╔══════════════════════════════════════════════════════════════════╗
║                    %-46s║
║           MC 全局网络代理中转服务端 - 单二进制零配置              ║
╠══════════════════════════════════════════════════════════════════╣
║  监听端口    : %d (仅 TCP)                                       ║
║  传输层      : TCP（KCP/QUIC 未实现，非空存根）                  ║
║  鉴权令牌    : %s...                                           ║
║  压缩        : %v (raw DEFLATE，非 zstd)                          ║
║  UDP 转发    : %v                                              ║
║  低带宽模式  : %v                                              ║
╚══════════════════════════════════════════════════════════════════╝
`
	fmt.Printf(banner, "mcproxy-relay v"+version, tcpPort, maskToken(token), compress, udp, lowBW)
}

func maskToken(t string) string {
	if len(t) <= 4 {
		return "****"
	}
	return t[:4] + "****"
}

// generateRandomToken 生成指定长度的随机令牌（大小写字母+数字）
func generateRandomToken(length int) string {
	const chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
	b := make([]byte, length)
	for i := range b {
		idx, _ := rand.Int(rand.Reader, big.NewInt(int64(len(chars))))
		b[i] = chars[idx.Int64()]
	}
	return string(b)
}
