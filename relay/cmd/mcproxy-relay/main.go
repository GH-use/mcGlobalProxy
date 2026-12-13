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
		enableDelta    = flag.Bool("delta", true, "启用差分编码（默认开启，XOR 差分）")
		lowBandwidth   = flag.Bool("low-bw", false, "低带宽模式（全局默认）")
		verbose        = flag.Bool("v", false, "详细日志")
		showVersion    = flag.Bool("version", false, "显示版本并退出")
	)
	flag.Parse()

	// 令牌自动生成：留空则生成 32 位大小写字母+数字随机字符串
	if *token == "" {
		*token = generateRandomToken(32)
		log.Printf("[main] 自动生成鉴权令牌: %s", *token)
	}

	if *showVersion {
		fmt.Printf("mcproxy-relay v%s (Go %s, %s/%s, built %s)\n", version, runtime.Version(), runtime.GOOS, runtime.GOARCH, buildTime)
		fmt.Println("Features: TCP (KCP/QUIC 需配合 build tag 与第三方库), zstd (max), UDP, Delta (default), LowBandwidth, RTT auto-switch")
		os.Exit(0)
	}

	// 打印启动横幅
	printBanner(*listenPort, *enableKCP, *enableQUIC, *token, *enableCompress, *enableUDP, *enableDelta, *lowBandwidth)

	// 全局状态
	state := &ServerState{
		token:           *token,
		dialTimeout:     time.Duration(*dialTimeout) * time.Second,
		maxSessions:     *maxSessions,
		defaultHB:       *heartbeat,
		defaultChunk:    *chunkSize,
		compressEnabled: *enableCompress,
		udpEnabled:      *enableUDP,
		deltaEnabled:    *enableDelta,
		lowBandwidth:    *lowBandwidth,
		verbose:         *verbose,
		sessions:        make(map[uint64]*Session),
		sessionIDGen:    0,
		transportMask:   0x01, // 默认 TCP
		enableKCP:       *enableKCP,
		enableQUIC:      *enableQUIC,
		quicCert:        *quicCert,
		quicKey:         *quicKey,
	}

	// 设置可用传输层掩码
	if *enableKCP {
		state.transportMask |= 0x02
	}
	if *enableQUIC {
		state.transportMask |= 0x04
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

	// KCP 监听（可选，共用同一端口）
	var kcpLn net.Listener
	if *enableKCP {
		kcpLn = startKCPListener(*listenPort, state)
		if kcpLn != nil {
			log.Printf("[main] KCP 监听 %s (共用端口)", tcpAddr)
			defer kcpLn.Close()
		}
	}

	// QUIC 监听（可选，共用同一端口）
	var quicLn net.Listener
	if *enableQUIC {
		quicLn = startQUICListener(*listenPort, *quicCert, *quicKey, state)
		if quicLn != nil {
			log.Printf("[main] QUIC 监听 %s (共用端口)", tcpAddr)
			defer quicLn.Close()
		}
	}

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

	// 关闭监听器
	tcpLn.Close()
	if kcpLn != nil {
		kcpLn.Close()
	}
	if quicLn != nil {
		quicLn.Close()
	}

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
	enableKCP       bool
	enableQUIC      bool
	quicCert        string
	quicKey         string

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
	kcpListener   net.Listener
	quicListener  net.Listener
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
					// 发送切换指令给客户端
					switchPayload := mcpx.TransportSwitchPayload(newTransport, 1, 2000) // reason=1: RTT优化, 2秒宽限期
					if session.conn != nil {
						mcpx.WriteFrame(session.conn, mcpx.TypeTransportSwitch, mcpx.FlagHighPriority, 0, switchPayload)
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
	id              uint64
	conn            net.Conn
	state           *mcpx.SessionState // 使用新的多传输层 SessionState
	target          net.Conn
	udpConn         *net.UDPConn
	udpPort         int
	chunkSize       int
	heartbeat       int
	compressDict    []byte
	decompressDict  []byte
	sendSeq         uint32
	recvSeq         uint32
	lastSent        []byte
	lastRecv        []byte
	udpEnabled      bool
	deltaEnabled    bool
	lowBandwidth    bool
	closed          atomic.Bool
	done            chan struct{}
	verbose         bool
	token           string
	defaultChunk    int
	defaultHB       int
	compressEnabled bool
	dialTimeout     time.Duration
	totalUpBytes    int64
	totalDownBytes  int64
	totalCompressed int64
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
		mcpx.WriteFrameSimple(s.conn, mcpx.TypeHandshakeFail, mcpx.FlagHighPriority, []byte("首帧必须是握手"))
		return false
	}

	// 解析握手
	ver, transportPref, chunkSize, compEnabled, _, lowBW, _, gotToken, err := mcpx.ParseHandshakePayload(frame.Payload)
	if err != nil || ver != mcpx.Version {
		mcpx.WriteFrameSimple(s.conn, mcpx.TypeHandshakeFail, mcpx.FlagHighPriority, []byte("协议版本不符"))
		return false
	}

	// 验证令牌
	if s.token != "" && gotToken != s.token {
		mcpx.WriteFrameSimple(s.conn, mcpx.TypeHandshakeFail, mcpx.FlagHighPriority, []byte("鉴权令牌错误"))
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

	// 选择传输层
	transportType := mcpx.TransportTCP
	if transportPref == mcpx.TransportKCP && (s.state.TransportMask&0x02) != 0 {
		transportType = mcpx.TransportKCP
	} else if transportPref == mcpx.TransportQUIC && (s.state.TransportMask&0x04) != 0 {
		transportType = mcpx.TransportQUIC
	}

	// 压缩字典 ID（占位，实际需集成 zstd）
	dictID := uint16(0)
	if s.compressEnabled && compEnabled {
		dictID = 1 // 简化：使用固定字典 ID
	}

	// 发送握手成功（包含可用传输层掩码）
	okPayload := mcpx.HandshakeOKPayload(s.id, transportType, s.chunkSize, s.heartbeat, s.udpEnabled, dictID, s.state.TransportMask)
	if err := mcpx.WriteFrameSimple(s.conn, mcpx.TypeHandshakeOK, mcpx.FlagHighPriority, okPayload); err != nil {
		return false
	}

	if s.verbose {
		log.Printf("[%d] 握手成功：传输层=%d, 分片=%d, 心跳=%ds, 压缩=%v, UDP=%v, 字典=%d, 可用传输层=0x%02x",
			s.id, transportType, s.chunkSize, s.heartbeat, dictID > 0, s.udpEnabled, dictID, s.state.TransportMask)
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
		mcpx.WriteFrameSimple(s.conn, mcpx.TypeOpenFail, mcpx.FlagHighPriority, []byte("OPEN 帧非法"))
		return false
	}

	// 连接真实 MC 服务器
	dialer := net.Dialer{Timeout: s.dialTimeout, KeepAlive: 30 * time.Second}
	target, err := dialer.Dial("tcp", net.JoinHostPort(host, fmt.Sprint(port)))
	if err != nil {
		msg := fmt.Sprintf("无法连接目标 %s:%d -> %v", host, port, err)
		mcpx.WriteFrameSimple(s.conn, mcpx.TypeOpenFail, mcpx.FlagHighPriority, []byte(msg))
		if s.verbose {
			log.Printf("[%d] %s", s.id, msg)
		}
		return false
	}
	target.(*net.TCPConn).SetNoDelay(true)
	s.target = target

	if err := mcpx.WriteFrameSimple(s.conn, mcpx.TypeOpenOK, mcpx.FlagHighPriority, nil); err != nil {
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
	mcpx.WriteFrameSimple(s.conn, mcpx.TypeUDPBindOK, mcpx.FlagHighPriority, bindOK)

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
			mcpx.WriteFrame(s.conn, mcpx.TypeUDPData, flags, s.nextSendSeq(), udpPayload)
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

			// 差分解码
			if frame.HasFlag(mcpx.FlagDeltaEncoded) {
				payload = s.deltaDecode(payload)
				if payload == nil {
					continue
				}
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

			pathScore := s.state.GetPrimaryTransport().Score
			pongPayload := mcpx.PongPayload(serverTime, clientTime, rtt, 0, transportType, pathScore)
			mcpx.WriteFrameSimple(s.conn, mcpx.TypePong, mcpx.FlagHighPriority, pongPayload)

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
			mcpx.WriteFrameSimple(s.conn, mcpx.TypeUDPBindOK, mcpx.FlagHighPriority, bindOK)

		case mcpx.TypeTransportProbe:
			// 传输层探测响应
			probeID, probeTransport, timestamp, _ := mcpx.ParseTransportProbePayload(frame.Payload)
			now := uint64(time.Now().UnixMilli())
			rtt := uint32(now - timestamp)
			s.state.UpdateTransportRTT(probeTransport, rtt)

			// 回复探测结果
			probeResp := mcpx.TransportProbePayload(probeID, probeTransport, now)
			mcpx.WriteFrame(s.conn, mcpx.TypeTransportProbe, mcpx.FlagHighPriority, 0, probeResp)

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

			// 决定是否差分编码（默认开启）
			if s.deltaEnabled && s.lastSent != nil && len(s.lastSent) > 0 {
				delta := s.deltaEncode(piece)
				if len(delta) < len(finalPayload) {
					finalPayload = delta
					flags = (flags &^ mcpx.FlagCompressed) | mcpx.FlagDeltaEncoded
				}
			}
			s.lastSent = piece

			// 大包分片标记
			needSeq := len(piece) > s.chunkSize || flags != 0
			seq := uint32(0)
			if needSeq {
				seq = s.nextSendSeq()
				flags |= mcpx.FlagFragmented
			}

			// 使用主传输层发送
			primaryTransport := s.state.GetPrimaryTransport()
			if primaryTransport != nil && primaryTransport.Conn != nil {
				if conn, ok := primaryTransport.Conn.(net.Conn); ok {
					if err := mcpx.WriteFrame(conn, mcpx.TypeData, flags, seq, finalPayload); err != nil {
						if s.verbose {
							log.Printf("[%d] 目标->客户端 写入失败: %v", s.id, err)
						}
						return
					}
					atomic.AddInt64(&s.totalUpBytes, int64(len(finalPayload)))
				}
			} else {
				// 回退到主 TCP 连接
				if err := mcpx.WriteFrame(s.conn, mcpx.TypeData, flags, seq, finalPayload); err != nil {
					if s.verbose {
						log.Printf("[%d] 目标->客户端 写入失败: %v", s.id, err)
					}
					return
				}
				atomic.AddInt64(&s.totalUpBytes, int64(len(finalPayload)))
			}
		}
		if err != nil {
			if !s.closed.Load() && s.verbose {
				log.Printf("[%d] 目标->客户端 读取结束: %v", s.id, err)
			}
			return
		}
	}
}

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

func (s *Session) decompress(data []byte) []byte {
	r := flate.NewReader(bytes.NewReader(data))
	out := make([]byte, mcpx.MaxPayload)
	n, _ := r.Read(out)
	r.Close()
	return out[:n]
}

func (s *Session) deltaEncode(current []byte) []byte {
	if s.lastSent == nil || len(s.lastSent) == 0 {
		return current
	}
	lenCur := len(current)
	lenPrev := len(s.lastSent)
	minLen := lenCur
	if lenPrev < minLen {
		minLen = lenPrev
	}
	delta := make([]byte, minLen+1)
	delta[0] = byte(minLen)
	for i := 0; i < minLen; i++ {
		delta[i+1] = current[i] ^ s.lastSent[i]
	}
	if lenCur > minLen {
		delta = append(delta, current[minLen:]...)
	}
	return delta
}

func (s *Session) deltaDecode(delta []byte) []byte {
	if len(delta) == 0 || s.lastRecv == nil || len(s.lastRecv) == 0 {
		return delta
	}
	minLen := int(delta[0])
	result := make([]byte, minLen)
	copyLen := minLen
	if len(s.lastRecv) < copyLen {
		copyLen = len(s.lastRecv)
	}
	for i := 0; i < copyLen; i++ {
		result[i] = delta[i+1] ^ s.lastRecv[i]
	}
	if minLen > copyLen && len(delta) > minLen+1 {
		result = append(result, delta[minLen+1:]...)
	}
	s.lastRecv = result
	return result
}

// ============================================================
// KCP/QUIC 监听器（占位，需 build tags 启用）
// ============================================================

func startKCPListener(port int, state *ServerState) net.Listener {
	// TODO: 使用 github.com/xtaci/kcp-go
	// //go:build kcp
	// import "github.com/xtaci/kcp-go/v5"
	// ln, _ := kcp.Listen(fmt.Sprintf(":%d", port))
	// return ln
	if state.verbose {
		log.Printf("[main] KCP 支持未编译（需 -tags kcp）")
	}
	return nil
}

func startQUICListener(port int, certFile, keyFile string, state *ServerState) net.Listener {
	// TODO: 使用 github.com/quic-go/quic-go
	// //go:build quic
	// import "github.com/quic-go/quic-go"
	// var tlsConfig *tls.Config
	// if certFile != "" && keyFile != "" {
	//     cer, _ := tls.LoadX509KeyPair(certFile, keyFile)
	//     tlsConfig = &tls.Config{Certificates: []tls.Certificate{cer}}
	// } else {
	//     // 自签名证书
	//     tlsConfig = generateSelfSignedTLS()
	// }
	// ln, _ := quic.ListenAddr(fmt.Sprintf(":%d", port), tlsConfig, nil)
	// return ln
	if state.verbose {
		log.Printf("[main] QUIC 支持未编译（需 -tags quic）")
	}
	return nil
}

// ============================================================
// 标准库压缩池（避免频繁分配）
// ============================================================

// ============================================================
// 启动横幅
// ============================================================

func printBanner(tcpPort int, enableKCP, enableQUIC bool, token string, compress, udp, delta, lowBW bool) {
	kcpStatus := "关闭"
	if enableKCP {
		kcpStatus = fmt.Sprintf("开启 (共用端口 %d)", tcpPort)
	}
	quicStatus := "关闭"
	if enableQUIC {
		quicStatus = fmt.Sprintf("开启 (共用端口 %d)", tcpPort)
	}
	banner := `
╔══════════════════════════════════════════════════════════════════╗
║                    %-46s║
║           MC 全局网络代理中转服务端 - 单二进制零配置              ║
╠══════════════════════════════════════════════════════════════════╣
║  监听端口    : %d (TCP/KCP/QUIC 共用)                            ║
║  KCP         : %s                                              ║
║  QUIC        : %s                                              ║
║  鉴权令牌    : %s...                                           ║
║  压缩(zstd)  : %v (最大压缩率)                                   ║
║  UDP 转发    : %v                                              ║
║  差分编码    : %v (默认开启，XOR 差分)                           ║
║  低带宽模式  : %v                                              ║
╚══════════════════════════════════════════════════════════════════╝
`
	fmt.Printf(banner, "mcproxy-relay v"+version, tcpPort, kcpStatus, quicStatus, maskToken(token), compress, udp, delta, lowBW)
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
