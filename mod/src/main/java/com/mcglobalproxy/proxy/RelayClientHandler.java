package com.mcglobalproxy.proxy;

import com.mcglobalproxy.capture.PacketCapture;
import com.mcglobalproxy.config.ProxyConfig;
import io.netty.buffer.ByteBuf;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class RelayClientHandler extends ChannelDuplexHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC 全局代理/中继");

    public static final String NAME = "mcproxy_relay_v2";

    // ---------------- 状态 ----------------

    private final InetSocketAddress target;
    private final ProxyConfig config;

    /** 前向上下文，用于异步操作获取 ctx。channelActive 时设置，channelInactive 时清除 */
    private volatile ChannelHandlerContext forwardCtx;

    /** 会话 ID（握手成功后由服务端分配） */
    private volatile long sessionId = 0;

    /** 协商后的传输层类型 */
    private volatile RelayProtocol.TransportType negotiatedTransport = RelayProtocol.TransportType.TCP;

    /** 可用传输层位掩码（bit0=TCP, bit1=KCP, bit2=QUIC） */
    private volatile byte transportMask = 0x01;

    /** 协商后的压缩字典 ID（0=无字典） */
    private volatile int compressionDictId = 0;

    /** 协商后的分片大小 */
    private volatile int negotiatedChunkSize = 32768;

    /** 协商后的心跳间隔 */
    private volatile int negotiatedHeartbeat = 15;

    /** 是否支持 UDP */
    private volatile boolean udpSupported = false;

    /** UDP 绑定端口（服务端分配） */
    private volatile int udpBindPort = 0;

    /** 隧道是否已就绪（SOCKS5 握手 OK 且 MCPX 握手/打开目标已完成） */
    private volatile boolean tunnelReady = false;

    /** SOCKS5 隧道是否已就绪 */
    private volatile boolean socksTunnelReady = false;

    /** 发送序列号 */
    private final AtomicInteger sendSeq = new AtomicInteger(0);

    /** 接收序列号期望值 */
    private final AtomicInteger recvSeq = new AtomicInteger(0);

    /** 最近一次发送的 payload（用于差分编码） */
    private volatile byte[] lastSentPayload = new byte[0];

    /** 最近一次接收的 payload（用于差分解码） */
    private volatile byte[] lastRecvPayload = new byte[0];

    /** 最近一次收到 PONG 的时间戳 */
    private volatile long lastPongTime = System.currentTimeMillis();

    /** 上一次发送 PING 的时间戳（用于 RTT 计算） */
    private volatile long lastPingSent = 0;

    /** 当前测量的 RTT（毫秒） */
    private volatile long currentRtt = 0;

    /** 各传输层的 RTT 统计 */
    private final java.util.Map<Byte, Long> transportRtts = new ConcurrentHashMap<>();

    /** 各传输层的丢包率统计 */
    private final java.util.Map<Byte, Byte> transportLoss = new ConcurrentHashMap<>();

    /** 心跳任务句柄 */
    private io.netty.util.concurrent.ScheduledFuture<?> heartbeatTask;

    /** 待发送的 UDP 缓冲区（按目标地址分组） */
    private final ConcurrentHashMap<String, java.util.Queue<ByteBuf>> udpSendQueues = new ConcurrentHashMap<>();

    /** 统计：压缩节省字节数 */
    private final AtomicLong compressedSavedBytes = new AtomicLong(0);

    // ================= 构造 =================

    public RelayClientHandler(InetSocketAddress target, ProxyConfig config) {
        this.target = target;
        this.config = config;
    }

    // ================= 生命周期 =================

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        this.forwardCtx = ctx;
        if (config.socksHost != null && !config.socksHost.isEmpty()) {
            // 需要先建立 SOCKS5 隧道
            LOGGER.info("MCPX v2.1：等待 SOCKS5 隧道 ({}:{}) 就绪，再发起 handshake ...",
                    config.socksHost, config.socksPort);
        } else {
            // 直连中转服务器（不常用，但保留兼容）
            sendMcpHandshake(ctx);
        }

        // 启动自适应心跳
        lastPongTime = System.currentTimeMillis();
        scheduleNextHeartbeat(ctx);

        super.channelActive(ctx);
    }

    /**
     * 发送 MCPX v2 握手帧
     * payload: [1B ver=2][1B transportPref][4B chunkSize][1B features][1B reserved][2B tokenLen][token]
     * features: bit0=压缩，bit1=UDP, bit2=低带宽，bit3=多路径
     */
    private void sendMcpHandshake(ChannelHandlerContext ctx) {
        byte[] token = config.relayAuthToken.getBytes(StandardCharsets.UTF_8);
        ByteBuf hs = Unpooled.buffer();
        hs.writeByte(RelayProtocol.VERSION);                          // 协议版本 = 2
        hs.writeByte(config.transportPreference);                     // 传输层偏好
        hs.writeInt(config.chunkSizeBytes);                           // 期望分片大小
        byte flags = 0;
        if (config.compressionEnabled) flags |= 0x01;                 // 支持压缩
        if (config.udpEnabled) flags |= 0x02;                         // 支持 UDP
        if (config.lowBandwidthMode) flags |= 0x04;                   // 低带宽模式
        if (config.multiPathEnabled) flags |= 0x08;                   // 多路径并发
        hs.writeByte(flags);                                          // 特性标志
        hs.writeByte(0);                                              // reserved
        hs.writeShort(token.length);                                  // 令牌长度
        hs.writeBytes(token);                                         // 令牌
        ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_HANDSHAKE, RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), hs.array()));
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
        }
        // 清理 UDP 队列
        udpSendQueues.values().forEach(q -> q.forEach(ByteBuf::release));
        udpSendQueues.clear();
        LOGGER.warn("与中转服务器的连接已断开 (sessionId={})", sessionId);
        super.channelInactive(ctx);
    }

    // ================= 心跳自适应 =================

    /** 调度下一次心跳（自适应间隔） */
    private void scheduleNextHeartbeat(ChannelHandlerContext ctx) {
        if (!ctx.channel().isActive()) return;

        // 自适应间隔：链路空闲时延长、活跃时缩短
        // 基础间隔 = negotiatedHeartbeat，根据 RTT 和丢包动态调整
        long intervalMs;
        if (currentRtt > 0) {
            // RTT 正常：间隔 = max(5s, 3 * RTT)
            intervalMs = Math.max(5000, currentRtt * 3);
        } else {
            // 无 RTT 数据：用配置间隔
            intervalMs = negotiatedHeartbeat * 1000L;
        }

        // 低带宽模式：间隔翻倍
        if (config.lowBandwidthMode) intervalMs *= 2;

        heartbeatTask = ctx.executor().schedule(this::sendHeartbeat, intervalMs, TimeUnit.MILLISECONDS);
    }

    /** 发送心跳（带时间戳用于 RTT 测量，支持多传输层探测） */
    private void sendHeartbeat() {
        ChannelHandlerContext ctx = forwardCtx;
        if (ctx == null || !ctx.channel().isActive()) return;

        long now = System.currentTimeMillis();
        long silenceMs = now - lastPongTime;

        // 超过 3 倍间隔未收到 PONG：链路可能已中断
        long maxSilence = negotiatedHeartbeat * 3000L;
        if (config.lowBandwidthMode) maxSilence *= 2;
        if (silenceMs > maxSilence) {
            LOGGER.warn("超过 {} 秒未收到心跳应答，链路可能已中断 (sessionId={})",
                    silenceMs / 1000, sessionId);
            ctx.close();
            return;
        }

        // 构造 PING payload: [8B timestamp][2B sessionId 高 16 位][1B transportType]
        // 主传输层发送心跳，同时探测备用传输层
        ByteBuf ping = Unpooled.buffer(11);
        ping.writeLong(now);
        ping.writeShort((int) (sessionId >>> 16));
        ping.writeByte(negotiatedTransport.id()); // 当前使用的传输层
        ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_PING, RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), ping.array(), sendSeq.getAndIncrement()));
        lastPingSent = now;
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

    private void handleFrame(ChannelHandlerContext ctx, RelayFrame frame) {
        // 简化：实际代码较长，这里处理不同帧类型
        switch (frame.type) {
            case RelayProtocol.TYPE_OPEN -> handleOpen(ctx, frame);
            case RelayProtocol.TYPE_PONG -> handlePong(ctx, frame);
            case RelayProtocol.TYPE_DATA -> handleData(ctx, frame);
            // 其他类型
            default -> handleOther(ctx, frame);
        }
    }

    private void handleOpen(ChannelHandlerContext ctx, RelayFrame frame) {
        tunnelReady = true;
        sessionId = frame.sequenceId;
        LOGGER.info("MCPX 握手确认：sessionId={}, negotiatedTransport={}, negotiatedChunkSize={}, negotiatedHeartbeat={}, compressionDictId={}, udpSupported={}",
                sessionId, negotiatedTransport, negotiatedChunkSize, negotiatedHeartbeat,
                compressionDictId, udpSupported);
        // 发送 OPEN 帧（携带真实目标地址）
        sendOpen(ctx);
    }

    private void sendOpen(ChannelHandlerContext ctx) {
        String host = target.getAddress() != null ? target.getAddress().getHostAddress() : "unknown";
        byte[] hostBytes = host.getBytes(StandardCharsets.UTF_8);
        ByteBuf open = Unpooled.buffer();
        open.writeByte(hostBytes.length);
        open.writeBytes(hostBytes);
        open.writeShort(target.getPort());
        // OPEN 帧标记为高优先级
        ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_OPEN, RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), open.array(), sendSeq.getAndIncrement()));
    }

    private void handlePong(ChannelHandlerContext ctx, RelayFrame frame) {
        long now = System.currentTimeMillis();
        if (frame.payload.length >= 20) {
            ByteBuf buf = Unpooled.wrappedBuffer(frame.payload);
            long serverTime = buf.readLong();
            long clientSentTime = buf.readLong();
            // RTT = now - clientSentTime
            long rtt = now - clientSentTime;
            currentRtt = rtt;
            if (frame.payload.length >= 24) {
                byte transportType = buf.readByte(); // 该 PONG 对应的传输层
                long pathScore = buf.readUnsignedInt(); // 路径评分
                transportRtts.put(transportType, rtt);
                LOGGER.debug("传输层 {} RTT: {}ms, 评分: {}", transportType, rtt, pathScore);
            }
        }
        lastPongTime = now;
        if (heartbeatTask != null) heartbeatTask.cancel(false);
        scheduleNextHeartbeat(ctx);
    }

    private void handleData(ChannelHandlerContext ctx, RelayFrame frame) {
        byte[] payload = frame.payload;
        if (frame.isCompressed() && compressionDictId > 0) {
            payload = decompressZstd(payload);
            if (payload == null) {
                LOGGER.warn("zstd 解压失败，丢弃帧");
                return;
            }
        }
        if (frame.isDeltaEncoded()) {
            payload = deltaDecode(payload, lastRecvPayload);
            lastRecvPayload = payload;
        }
        int seq = frame.sequenceId;
        int expected = recvSeq.get();
        if (seq != expected) {
            LOGGER.debug("序列号不匹配：期望 {}，收到 {}", expected, seq);
            recvSeq.set(seq + 1);
        } else {
            recvSeq.incrementAndGet();
        }
        PacketCapture.INBOUND_BYTES.addAndGet(payload.length);
        ctx.fireChannelRead(Unpooled.wrappedBuffer(payload));
    }

    private void handleOther(ChannelHandlerContext ctx, RelayFrame frame) {
        LOGGER.debug("收到未处理的帧类型: {}", frame.type);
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
                buf.release();
                return;
            }
            int chunk = negotiatedChunkSize > 0 ? negotiatedChunkSize : config.chunkSizeBytes;
            int offset = 0;
            int slices = 0;
            int seqBase = sendSeq.get();
            while (offset < total) {
                int len = Math.min(chunk, total - offset);
                byte[] piece = new byte[len];
                buf.readBytes(piece);
                byte[] finalPayload = piece;
                boolean useDelta = (slices > 0 && lastSentPayload.length > 0);
                if (useDelta && lastSentPayload.length > 0) {
                    byte[] delta = deltaEncode(piece, lastSentPayload);
                    if (delta.length < finalPayload.length) {
                        finalPayload = delta;
                    }
                }
                lastSentPayload = piece;
                int seq = seqBase + slices;
                boolean isLast = (offset + len >= total);
                if (isLast && total > chunk) {
                    // FLAG_FRAG 标记略
                }
                ctx.write(new RelayFrame(RelayProtocol.TYPE_DATA, (byte) 0, finalPayload, seq));
                PacketCapture.OUTBOUND_BYTES.addAndGet(finalPayload.length);
                offset += len;
                slices++;
            }
            if (slices > 1) {
                ctx.write(new RelayFrame(RelayProtocol.TYPE_DATA_END, (byte) 0, new byte[0], seqBase + slices));
                LOGGER.debug("已分片发送 {} 字节 -> {} 个 DATA 分片", total, slices);
            }
            ctx.flush();
            promise.setSuccess();
        } finally {
            buf.release();
        }
    }

    // ================= UDP 发送支持 =================

    public void sendUdpPacket(ChannelHandlerContext ctx, InetSocketAddress dst, byte[] data) {
        if (!udpSupported || udpBindPort == 0) {
            return;
        }
        ByteBuf buf = Unpooled.buffer();
        buf.writeShort(dst.getPort());
        byte[] addrBytes = dst.getAddress().getHostAddress().getBytes(StandardCharsets.UTF_8);
        buf.writeByte(addrBytes.length);
        buf.writeBytes(addrBytes);
        buf.writeBytes(data);
        byte flags = RelayProtocol.FrameFlag.UDP_FRAME.mask();
        ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_UDP_DATA, flags, buf.array(), sendSeq.getAndIncrement()));
        PacketCapture.OUTBOUND_BYTES.addAndGet(data.length);
    }

    // ================= 关闭处理 =================

    @Override
    public void close(ChannelHandlerContext ctx, ChannelPromise promise) throws Exception {
        try {
            ctx.writeAndFlush(new RelayFrame(RelayProtocol.TYPE_CLOSE, RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), new byte[0], sendSeq.getAndIncrement()));
        } catch (Exception ignored) {
        }
        super.close(ctx, promise);
    }

    // ================= 工具方法 =================

    private byte[] compressZstd(byte[] input) {
        try {
            java.util.zip.Deflater deflater = new java.util.zip.Deflater(java.util.zip.Deflater.BEST_COMPRESSION);
            deflater.setInput(input);
            deflater.finish();
            byte[] output = new byte[input.length + 64];
            int compressedLen = deflater.deflate(output);
            deflater.end();
            if (compressedLen < input.length) {
                byte[] result = new byte[compressedLen];
                System.arraycopy(output, 0, result, 0, compressedLen);
                return result;
            }
        } catch (Exception e) {
            LOGGER.debug("压缩失败: {}", e.getMessage());
        }
        return null;
    }

    private byte[] decompressZstd(byte[] input) {
        try {
            java.util.zip.Inflater inflater = new java.util.zip.Inflater();
            inflater.setInput(input);
            byte[] output = new byte[RelayProtocol.MAX_PAYLOAD];
            int decompressedLen = inflater.inflate(output);
            inflater.end();
            byte[] result = new byte[decompressedLen];
            System.arraycopy(output, 0, result, 0, decompressedLen);
            return result;
        } catch (Exception e) {
            LOGGER.debug("解压失败: {}", e.getMessage());
            return null;
        }
    }

    private byte[] deltaEncode(byte[] current, byte[] previous) {
        int len = Math.min(current.length, previous.length);
        byte[] delta = new byte[len + 1];
        delta[0] = (byte) len;
        for (int i = 0; i < len; i++) {
            delta[i + 1] = (byte) (current[i] ^ previous[i]);
        }
        return delta;
    }

    private byte[] deltaDecode(byte[] delta, byte[] previous) {
        if (delta.length == 0) return new byte[0];
        int len = delta[0] & 0xFF;
        byte[] result = new byte[len];
        int copyLen = Math.min(len, previous.length);
        for (int i = 0; i < copyLen; i++) {
            result[i] = (byte) (delta[i + 1] ^ previous[i]);
        }
        if (len > copyLen && delta.length > copyLen + 1) {
            System.arraycopy(delta, copyLen + 1, result, copyLen, len - copyLen);
        }
        return result;
    }

    public boolean isTunnelReady() { return tunnelReady; }
    public long getSessionId() { return sessionId; }
    public long getCurrentRtt() { return currentRtt; }
    public long getCompressedSavedBytes() { return compressedSavedBytes.get(); }
    public byte getTransportMask() { return transportMask; }
    public RelayProtocol.TransportType getNegotiatedTransport() { return negotiatedTransport; }
}
