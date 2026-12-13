package com.mcglobalproxy.proxy;

import com.mcglobalproxy.capture.PacketCapture;
import com.mcglobalproxy.config.ProxyConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class RelayClientHandler extends ChannelDuplexHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC 全局代理/中继");

    public static final String NAME = "mcproxy_relay_v2";

    // ---------------- 状态 ----------------

    private final ProxyConfig config;

    /** 前向上下文，用于异步操作获取 ctx。channelActive 时设置，channelInactive 时清除 */
    private volatile ChannelHandlerContext forwardCtx;

    /** 会话 ID（握手成功后由服务端分配） */
    private volatile long sessionId = 0;

    /** 协商后的传输层类型 */
    private volatile RelayProtocol.TransportType negotiatedTransport = RelayProtocol.TransportType.TCP;

    /** 可用传输层位掩码（bit0=TCP, bit1=KCP, bit2=QUIC） */
    private volatile byte transportMask = 0x01;

    /** 压缩是否实际生效（服务端声明支持 且 本地配置开启） */
    private volatile boolean compressionEnabled = false;

    /** 协商后的分片大小 */
    private volatile int negotiatedChunkSize = RelayProtocol.DEFAULT_CHUNK_SIZE;

    /** 协商后的心跳间隔 */
    private volatile int negotiatedHeartbeat = RelayProtocol.DEFAULT_HEARTBEAT_INTERVAL;

    /** 是否支持 UDP */
    private volatile boolean udpSupported = false;

    /** UDP 绑定端口（服务端分配） */
    private volatile int udpBindPort = 0;

    /** 隧道是否已就绪（MCPX 握手 OK 且 OPEN 已确认） */
    private volatile boolean tunnelReady = false;

    /** SOCKS5 隧道是否已就绪 */
    private volatile boolean socksTunnelReady = false;

    /** 最近一次收到 PONG 的时间戳 */
    private volatile long lastPongTime = System.currentTimeMillis();

    /** 当前测量的 RTT（毫秒） */
    private volatile long currentRtt = 0;

    /** 各传输层的 RTT 统计 */
    private final java.util.Map<Byte, Long> transportRtts = new ConcurrentHashMap<>();

    /** 心跳任务句柄 */
    private io.netty.util.concurrent.ScheduledFuture<?> heartbeatTask;

    // ================= 构造 =================

    public RelayClientHandler(ProxyConfig config) {
        this.config = config;
    }

    // ================= 生命周期 =================

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        this.forwardCtx = ctx;
        // 不在这里发握手：必须等 Socks5ConnectHandler 报告隧道就绪。
        // 若 socksHost 为空（直连中转服务器），由 Socks5ConnectHandler 也走同一路径，
        // 这里只启动心跳调度，握手统一由 tunnelReady 事件驱动。
        lastPongTime = System.currentTimeMillis();
        scheduleNextHeartbeat(ctx);
        super.channelActive(ctx);
    }

    /**
     * 发送 MCPX v2 握手帧
     * payload 布局（与 Go 端 mcpx.HandshakePayload 严格一致）：
     *   [0]ver=2 [1]transportPref [2..5]chunkSize(4B)
     *   [6]features [7]reserved [8..9]tokenLen(2B) [10..]token
     * features: bit0=压缩，bit1=UDP, bit2=低带宽, bit3=多路径
     */
    private void sendMcpHandshake(ChannelHandlerContext ctx) {
        byte[] token = config.relayAuthToken == null
                ? new byte[0] : config.relayAuthToken.getBytes(StandardCharsets.UTF_8);

        ByteBuf hs = Unpooled.buffer();
        try {
            hs.writeByte(RelayProtocol.VERSION);              // [0] 协议版本 = 2
            hs.writeByte(config.transportPreference);         // [1] 传输层偏好
            hs.writeInt(config.chunkSizeBytes);               // [2..5] 期望分片大小
            byte features = 0;
            if (config.compressionEnabled) features |= 0x01;  // 支持压缩
            if (config.udpEnabled)         features |= 0x02;  // 支持 UDP
            if (config.lowBandwidthMode)   features |= 0x04;  // 低带宽模式
            if (config.multiPathEnabled)   features |= 0x08;  // 多路径并发
            hs.writeByte(features);                           // [6] 特性标志
            hs.writeByte(0);                                  // [7] reserved
            hs.writeShort(token.length);                      // [8..9] 令牌长度
            hs.writeBytes(token);                             // [10..] 令牌

            // 关键：必须用 ByteBufUtil.getBytes 按 readableBytes 取字节。
            // 用 Unpooled.buffer().array() 返回的是「容量」（默认 256），
            // 尾部全是垃圾零字节，会让服务端 tokenLen 之后的解析全部错位。
            byte[] payload = ByteBufUtil.getBytes(hs);
            ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_HANDSHAKE,
                    RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), payload));
        } finally {
            hs.release(); // getBytes 已复制，原始缓冲必须释放
        }
        LOGGER.info("MCPX v2.1 握手已发送：传输偏好={}, 分片={}, 压缩={}, UDP={}, 低带宽={}, 多路径={}",
                config.transportPreference, config.chunkSizeBytes, config.compressionEnabled,
                config.udpEnabled, config.lowBandwidthMode, config.multiPathEnabled);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        this.forwardCtx = null;
        tunnelReady = false;
        socksTunnelReady = false;
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
            heartbeatTask = null;
        }
        LOGGER.warn("与中转服务器的连接已断开 (sessionId={})", sessionId);
        super.channelInactive(ctx);
    }

    // ================= 心跳自适应 =================

    /** 调度下一次心跳（自适应间隔） */
    private void scheduleNextHeartbeat(ChannelHandlerContext ctx) {
        if (!ctx.channel().isActive()) return;

        long intervalMs;
        if (currentRtt > 0) {
            intervalMs = Math.max(5000, currentRtt * 3);
        } else {
            intervalMs = negotiatedHeartbeat * 1000L;
        }
        if (config.lowBandwidthMode) intervalMs *= 2;

        heartbeatTask = ctx.executor().schedule(this::sendHeartbeat, intervalMs, TimeUnit.MILLISECONDS);
    }

    /** 发送心跳（带时间戳用于 RTT 测量） */
    private void sendHeartbeat() {
        ChannelHandlerContext ctx = forwardCtx;
        if (ctx == null || !ctx.channel().isActive()) return;

        long now = System.currentTimeMillis();
        long silenceMs = now - lastPongTime;

        long maxSilence = negotiatedHeartbeat * 3000L;
        if (config.lowBandwidthMode) maxSilence *= 2;
        if (silenceMs > maxSilence) {
            LOGGER.warn("超过 {} 秒未收到心跳应答，链路可能已中断 (sessionId={})",
                    silenceMs / 1000, sessionId);
            ctx.close();
            return;
        }

        // PING payload: [8B timestamp][2B sessionIdHi][1B transportType]
        ByteBuf ping = Unpooled.buffer(11);
        try {
            ping.writeLong(now);
            ping.writeShort((int) (sessionId >>> 16));
            ping.writeByte(negotiatedTransport.id());
            byte[] payload = ByteBufUtil.getBytes(ping);
            ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_PING,
                    RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), payload));
        } finally {
            ping.release();
        }
    }

    // ================= 入站处理 =================

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        // SOCKS5 隧道就绪事件
        if (msg instanceof Socks5ConnectHandler.Socks5TunnelReady) {
            if (!socksTunnelReady) {
                socksTunnelReady = true;
                LOGGER.info("SOCKS5 隧道已就绪，开始 MCPX v2.1 握手 ...");
                sendMcpHandshake(ctx);
            }
            return;
        }

        if (msg instanceof RelayFrame frame) {
            handleFrame(ctx, frame);
        } else {
            super.channelRead(ctx, msg);
        }
    }

    /**
     * 帧分发。注意握手状态机的正确顺序：
     *   客户端发 HANDSHAKE → 服务端回 HANDSHAKE_OK(2) → 客户端发 OPEN(10)
     *   → 服务端回 OPEN_OK(11) → 隧道就绪，才开始传 DATA(20)
     * 旧实现把 OPEN(10) 当作「握手确认」并在此处调 sendOpen，
     * 既漏了 HANDSHAKE_OK，又永远等不到真正的 OPEN_OK，握手必然卡死。
     */
    private void handleFrame(ChannelHandlerContext ctx, RelayFrame frame) {
        switch (frame.type) {
            case RelayProtocol.TYPE_HANDSHAKE_OK   -> handleHandshakeOk(ctx, frame);
            case RelayProtocol.TYPE_HANDSHAKE_FAIL -> handleHandshakeFail(ctx, frame);
            case RelayProtocol.TYPE_OPEN_OK        -> handleOpenOk(ctx, frame);
            case RelayProtocol.TYPE_OPEN_FAIL      -> handleOpenFail(ctx, frame);
            case RelayProtocol.TYPE_DATA           -> handleData(ctx, frame);
            case RelayProtocol.TYPE_DATA_END       -> { /* 分片结束标记，无需额外处理 */ }
            case RelayProtocol.TYPE_PONG           -> handlePong(ctx, frame);
            case RelayProtocol.TYPE_PING           -> handlePingReply(ctx, frame);
            case RelayProtocol.TYPE_CLOSE          -> {
                LOGGER.info("服务端要求关闭会话 (sessionId={})", sessionId);
                ctx.close();
            }
            case RelayProtocol.TYPE_UDP_BIND_OK    -> handleUdpBindOk(ctx, frame);
            default -> LOGGER.debug("收到未处理的帧类型: {}", frame.type);
        }
    }

    /**
     * 解析 21 字节 HandshakeOKPayload（与 Go 端 HandshakeOKPayload 严格一致）：
     *   [0..7]sessionId(8B) [8]transportType [9..12]chunkSize(4B)
     *   [13..16]heartbeat(4B) [17]flags [18..19]dictId(2B) [20]transportMask
     */
    private void handleHandshakeOk(ChannelHandlerContext ctx, RelayFrame frame) {
        byte[] p = frame.payload;
        if (p.length < 21) {
            LOGGER.error("HANDSHAKE_OK 帧过短：{} 字节（协议要求 21），终止握手", p.length);
            ctx.close();
            return;
        }
        ByteBuf buf = Unpooled.wrappedBuffer(p);
        boolean compressionAvailable;
        try {
            sessionId = buf.readLong();
            negotiatedTransport = RelayProtocol.TransportType.fromId(buf.readByte());
            negotiatedChunkSize = buf.readInt();
            negotiatedHeartbeat = buf.readInt();
            byte hsFlags = buf.readByte();
            compressionAvailable = (hsFlags & 0x01) != 0;
            udpSupported = (hsFlags & 0x02) != 0;
            buf.readUnsignedShort();           // dictId：本版本无字典压缩，占位跳过
            transportMask = buf.readByte();
        } finally {
            buf.release(); // wrappedBuffer 需要释放包装对象
        }
        this.compressionEnabled = compressionAvailable && config.compressionEnabled;

        // 防御：服务端协商值非法时回退到安全默认值，避免后续分片逻辑除零/死循环
        if (negotiatedChunkSize < 1024) {
            negotiatedChunkSize = RelayProtocol.DEFAULT_CHUNK_SIZE;
        }
        if (negotiatedChunkSize > RelayProtocol.MAX_PAYLOAD) {
            negotiatedChunkSize = RelayProtocol.MAX_PAYLOAD;
        }
        if (negotiatedHeartbeat < 1) {
            negotiatedHeartbeat = RelayProtocol.DEFAULT_HEARTBEAT_INTERVAL;
        }

        LOGGER.info("MCPX 握手成功：sessionId={}, 传输层={}, 分片={}, 心跳={}s, 压缩={}, UDP={}, 传输掩码=0x{}",
                sessionId, negotiatedTransport, negotiatedChunkSize, negotiatedHeartbeat,
                compressionEnabled, udpSupported, Integer.toHexString(transportMask & 0xFF));

        // 握手成功后立即发 OPEN，携带真实目标地址
        sendOpen(ctx);
    }

    private void handleHandshakeFail(ChannelHandlerContext ctx, RelayFrame frame) {
        LOGGER.error("MCPX 握手被服务端拒绝：{}（请检查 relayAuthToken 是否与服务端 -t 一致）",
                frame.payloadAsText());
        ctx.close();
    }

    /** OPEN 帧 payload：[1B hostLen][host][2B port] */
    private void sendOpen(ChannelHandlerContext ctx) {
        // 真实目标地址由 Socks5ConnectHandler 在 connect() 时回填，这里取不到就报错关闭，
        // 绝不发送 "unknown" 之类的垃圾地址让服务端去连。
        InetSocketAddress target = Socks5ConnectHandler.currentTarget(ctx.pipeline());
        if (target == null || target.getAddress() == null) {
            LOGGER.error("无法取得真实目标地址，放弃 OPEN（隧道无法建立）");
            ctx.close();
            return;
        }

        byte[] hostBytes = target.getAddress().getHostAddress().getBytes(StandardCharsets.UTF_8);
        ByteBuf open = Unpooled.buffer();
        try {
            open.writeByte(hostBytes.length);
            open.writeBytes(hostBytes);
            open.writeShort(target.getPort());
            byte[] payload = ByteBufUtil.getBytes(open);
            ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_OPEN,
                    RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), payload));
            LOGGER.info("已发送 OPEN：目标 {}:{}", target.getAddress().getHostAddress(), target.getPort());
        } finally {
            open.release();
        }
    }

    private void handleOpenOk(ChannelHandlerContext ctx, RelayFrame frame) {
        tunnelReady = true;
        lastPongTime = System.currentTimeMillis();
        LOGGER.info("目标已打通，MCPX 隧道就绪 (sessionId={})", sessionId);
    }

    private void handleOpenFail(ChannelHandlerContext ctx, RelayFrame frame) {
        LOGGER.error("服务端打开目标失败：{}", frame.payloadAsText());
        ctx.close();
    }

    private void handleUdpBindOk(ChannelHandlerContext ctx, RelayFrame frame) {
        if (frame.payload.length >= 2) {
            udpBindPort = ((frame.payload[0] & 0xFF) << 8) | (frame.payload[1] & 0xFF);
            udpSupported = true;
            LOGGER.info("服务端分配 UDP 端口：{}", udpBindPort);
        }
    }

    private void handlePingReply(ChannelHandlerContext ctx, RelayFrame frame) {
        // 服务端主动 PING：原样回 PONG 即可（保持协议对称）
        ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_PONG,
                RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), frame.payload));
    }

    private void handlePong(ChannelHandlerContext ctx, RelayFrame frame) {
        long now = System.currentTimeMillis();
        // PONG payload（与 Go 端 PongPayload 一致）：
        //   [0..7]serverTime [8..15]clientTime [16..17]rttMs [18]lossPct [19]transportType [20..23]pathScore
        if (frame.payload.length >= 20) {
            ByteBuf buf = Unpooled.wrappedBuffer(frame.payload);
            try {
                buf.readLong();                     // serverTime
                long clientSentTime = buf.readLong(); // clientTime
                currentRtt = Math.max(0, now - clientSentTime);
                if (frame.payload.length >= 24) {
                    buf.readUnsignedShort();        // rttMs（服务端侧测量值）
                    buf.readByte();                 // lossPct
                    byte transportType = buf.readByte();
                    long pathScore = buf.readUnsignedInt();
                    transportRtts.put(transportType, currentRtt);
                    LOGGER.debug("传输层 {} RTT: {}ms, 评分: {}", transportType, currentRtt, pathScore);
                }
            } finally {
                buf.release();
            }
        }
        lastPongTime = now;
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
        }
        scheduleNextHeartbeat(ctx);
    }

    private void handleData(ChannelHandlerContext ctx, RelayFrame frame) {
        byte[] payload = frame.payload;
        // 解压前提：帧被标记为压缩。旧实现还额外要求 compressionDictId > 0，
        // 而服务端永远回 dictID=1 之外的值时会导致压缩帧原样当明文传出（数据损坏）。
        // 这里只按 flags 判断，压缩实际是否可用由两端算法一致性保证。
        if (frame.isCompressed()) {
            byte[] un = decompressDeflate(payload);
            if (un == null) {
                LOGGER.warn("DEFLATE 解压失败，丢弃帧（{} 字节）", payload.length);
                return;
            }
            payload = un;
        }

        if (payload.length == 0) {
            return;
        }
        PacketCapture.INBOUND_BYTES.addAndGet(payload.length);
        ctx.fireChannelRead(Unpooled.wrappedBuffer(payload));
    }

    // ================= 出站处理 =================

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (msg instanceof ByteBuf buf) {
            writeChunked(ctx, buf, promise);
        } else {
            super.write(ctx, msg, promise);
        }
    }

    private void writeChunked(ChannelHandlerContext ctx, ByteBuf buf, ChannelPromise promise) {
        try {
            int total = buf.readableBytes();
            if (total == 0) {
                promise.setSuccess();
                return; // 清空分支不再 release：统一由 finally 释放，避免双重 release
            }

            int chunk = negotiatedChunkSize > 0 ? negotiatedChunkSize : config.chunkSizeBytes;
            if (chunk <= 0) {
                chunk = RelayProtocol.DEFAULT_CHUNK_SIZE;
            }

            int offset = 0;
            int slices = 0;
            while (offset < total) {
                int len = Math.min(chunk, total - offset);
                byte[] piece = new byte[len];
                buf.readBytes(piece);

                // 压缩：仅在协商生效且达到阈值时尝试（阈值以上才有收益）
                byte flags = 0;
                byte[] outPayload = piece;
                if (compressionEnabled && len >= RelayProtocol.COMPRESSION_THRESHOLD) {
                    byte[] compressed = compressDeflate(piece);
                    if (compressed != null && compressed.length < piece.length) {
                        outPayload = compressed;
                        flags |= RelayProtocol.FrameFlag.COMPRESSED.mask();
                    }
                }

                ctx.write(new RelayFrame(RelayProtocol.TYPE_DATA, flags, outPayload));
                PacketCapture.OUTBOUND_BYTES.addAndGet(outPayload.length);
                offset += len;
                slices++;
            }
            if (slices > 1) {
                ctx.write(new RelayFrame(RelayProtocol.TYPE_DATA_END, (byte) 0, new byte[0]));
                LOGGER.debug("已分片发送 {} 字节 -> {} 个 DATA 分片", total, slices);
            }
            ctx.flush();
            promise.setSuccess();
        } catch (Throwable t) {
            promise.setFailure(t);
        } finally {
            buf.release(); // 唯一释放点
        }
    }

    // ================= UDP 发送支持 =================

    public void sendUdpPacket(ChannelHandlerContext ctx, InetSocketAddress dst, byte[] data) {
        if (!udpSupported || udpBindPort == 0 || dst == null || dst.getAddress() == null) {
            return;
        }
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeShort(dst.getPort());
            byte[] addrBytes = dst.getAddress().getHostAddress().getBytes(StandardCharsets.UTF_8);
            buf.writeByte(addrBytes.length);
            buf.writeBytes(addrBytes);
            buf.writeBytes(data);
            byte[] payload = ByteBufUtil.getBytes(buf);
            ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_UDP_DATA,
                    RelayProtocol.FrameFlag.UDP_FRAME.mask(), payload));
            PacketCapture.OUTBOUND_BYTES.addAndGet(data.length);
        } finally {
            buf.release();
        }
    }

    // ================= 关闭处理 =================

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
        try {
            if (ctx.channel().isActive()) {
                ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_CLOSE,
                        RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), new byte[0]));
            }
        } catch (Exception ignored) {
        }
        super.close(ctx, promise);
    }

    // ================= 压缩（raw DEFLATE，与 Go 端 flate 严格对齐） =================

    /**
     * 压缩：必须用 raw DEFLATE（nowrap=true）。
     * java.util.zip.Deflater 默认带 zlib 头（2 字节 0x78 0x9C），
     * 而 Go 的 compress/flate 是 raw DEFLATE，两者容器格式不兼容。
     * 旧实现的 compressZstd 用的是 zlib 封装且无调用点，属死代码，已移除。
     */
    private byte[] compressDeflate(byte[] input) {
        java.util.zip.Deflater deflater = null;
        try {
            deflater = new java.util.zip.Deflater(
                    java.util.zip.Deflater.BEST_COMPRESSION, /* nowrap = */ true);
            deflater.setInput(input);
            deflater.finish();

            // 不能用 input.length + 64 做上界：不可压缩数据会溢出，
            // 而 deflate 返回 0 表示「输出缓冲不足」，旧实现会误判为「压缩无收益」。
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(input.length + 64);
            byte[] tmp = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(tmp);
                if (n == 0 && !deflater.finished()) {
                    break; // 防御：避免极端情况死循环
                }
                bos.write(tmp, 0, n);
            }
            byte[] result = bos.toByteArray();
            return result.length < input.length ? result : null;
        } catch (Exception e) {
            LOGGER.debug("压缩失败: {}", e.getMessage());
            return null;
        } finally {
            if (deflater != null) {
                deflater.end();
            }
        }
    }

    /** 解压：raw DEFLATE（nowrap=true），与 Go 端 compress/flate 对齐 */
    private byte[] decompressDeflate(byte[] input) {
        java.util.zip.Inflater inflater = null;
        try {
            inflater = new java.util.zip.Inflater(/* nowrap = */ true);
            inflater.setInput(input);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(
                    Math.min(input.length * 4, RelayProtocol.MAX_PAYLOAD));
            byte[] tmp = new byte[8192];
            int guard = 0;
            while (!inflater.finished() && guard++ < 100_000) {
                int n = inflater.inflate(tmp);
                if (n == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break;
                }
                bos.write(tmp, 0, n);
                if (bos.size() > RelayProtocol.MAX_PAYLOAD) {
                    LOGGER.warn("解压输出超过 1MiB，判定为压缩炸弹，丢弃");
                    return null;
                }
            }
            return bos.toByteArray();
        } catch (Exception e) {
            LOGGER.debug("解压失败: {}", e.getMessage());
            return null;
        } finally {
            if (inflater != null) {
                inflater.end();
            }
        }
    }

    public boolean isTunnelReady() { return tunnelReady; }
    public long getSessionId() { return sessionId; }
    public long getCurrentRtt() { return currentRtt; }
    public byte getTransportMask() { return transportMask; }
    public RelayProtocol.TransportType getNegotiatedTransport() { return negotiatedTransport; }
}
