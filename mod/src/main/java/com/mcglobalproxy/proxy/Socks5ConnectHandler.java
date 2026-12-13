package com.mcglobalproxy.proxy;

// ============================================================
// SOCKS5 客户端握手处理器 v2（自实现，零第三方依赖）
// ------------------------------------------------------------
// 架构变更：
//   旧：SOCKS5 -> v2rayN -> xray隧道 -> 服务端xray -> mcproxy-relay (双重隧道)
//   新：SOCKS5 -> v2rayN/clash -> mcproxy-relay:25580(MCPX v2) -> 真实MC服务器
//
// SOCKS5 CONNECT 目标直接指向中转服务器的 MCPX 端口（25580）。
// 真实 MC 服务器地址通过 MCPX OPEN 帧在隧道内传递。
// 无需配置 xray、dokodemo-door 等复杂路由。
// ============================================================

import com.mcglobalproxy.config.ProxyConfig;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;

public class Socks5ConnectHandler extends ChannelDuplexHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理/SOCKS5");

    public static final String NAME = "mcproxy_socks5";

    // ---- SOCKS5 协议常量（RFC 1928） ----
    private static final byte VER = 0x05;              // SOCKS5 版本号
    private static final byte METHOD_NO_AUTH = 0x00;   // 无需认证
    private static final byte METHOD_USER_PASS = 0x02; // 用户名/密码认证
    private static final byte METHOD_INVALID = (byte) 0xFF;
    private static final byte ATYP_IPV4 = 0x01;        // 地址类型：IPv4
    private static final byte ATYP_DOMAIN = 0x03;      // 地址类型：域名
    private static final byte ATYP_IPV6 = 0x04;        // 地址类型：IPv6
    private static final byte CMD_CONNECT = 0x01;      // 命令：CONNECT

    /** 状态机阶段 */
    private enum Stage { GREETING, AUTH, CONNECT_REQUEST, DONE }

    /** 事件：SOCKS5 隧道就绪（CONNECT 响应成功），供 RelayClientHandler 监听 */
    public static final class Socks5TunnelReady {
        public static final Socks5TunnelReady INSTANCE = new Socks5TunnelReady();
        private Socks5TunnelReady() {}
    }

    /** SOCKS5 代理地址（如 127.0.0.1:7890） */
    private final InetSocketAddress proxyAddress;

    /** 中转服务器地址（MCPX 监听端口，如 relay.example.com:25580） */
    private final InetSocketAddress relayAddress;

    /** 真实 MC 服务器地址（connect() 时从 remoteAddress 回填，通过 MCPX OPEN 传递） */
    private volatile InetSocketAddress target;

    private final ProxyConfig config;

    private Stage stage = Stage.GREETING;

    /** 响应累积缓冲：TCP 分片到达时不丢失半包数据 */
    private ByteBuf pending;

    /**
     * socksHost 为空时跳过 SOCKS5，TCP 建连后直接进入 MCPX 握手。
     * 场景：中转服务器直连可达（同机 / 内网 / 已有全局透明代理），
     * 此时再套一层 socks 只是多一跳。
     */
    private boolean skipSocks5 = false;

    public Socks5ConnectHandler(InetSocketAddress proxyAddress, ProxyConfig config) {
        this.proxyAddress = proxyAddress;
        this.config = config;
        // target 不在此处传入：本 handler 通过 pipeline 安装时尚未发生 connect，
        // 拿不到真实目标。真实目标由 connect(remoteAddress) 回填。
        // CONNECT 目标必须是「中转服务器」，绝不是 SOCKS5 代理自身。
        // 若把 CONNECT 指向 proxyAddress，会导致 v2rayN 回连到它自己，形成自环。
        this.relayAddress = new InetSocketAddress(config.relayHost, config.relayPort);
    }

    // ================= 连接拦截 =================

    @Override
    public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress,
                        SocketAddress localAddress, ChannelPromise promise) throws Exception {
        // remoteAddress 是 MC 真正想连接的服务器（如 mc.hypixel.net:25565）。
        // 必须在这里回填：Mixin 注入点无法可靠地把 target 传到这里
        // （ChannelInitializer.initChannel 在 event loop 线程执行，ThreadLocal 跨线程失效）。
        //
        // 注意：这里不再要求 isa.getAddress() != null —— 目标以域名形式传入
        // （尚未解析）时同样是合法目标，绕过/排除规则按 hostString 匹配即可；
        // TARGET_KEY 只在地址已解析时写入，因为 MCPX OPEN 帧必须携带可连接的地址。
        String hostString = null;
        if (remoteAddress instanceof InetSocketAddress isa) {
            hostString = isa.getHostString();
            if (isa.getAddress() != null) {
                this.target = isa;
                // 写入 channel 属性：隧道建立后本 handler 会被移出 pipeline，
                // RelayClientHandler 只能从属性里取回目标地址。
                ctx.channel().attr(TARGET_KEY).set(isa);
            }

            String hostPort = hostString + ":" + isa.getPort();
            if (config.isExcluded(hostString) || config.isExcluded(hostPort)
                    || isServerBypassed(hostString, hostPort)) {
                LOGGER.info("目标 {} 命中排除/逐服务器绕过规则，拆除代理处理器并直连", hostPort);
                removeProxyHandlers(ctx.pipeline());
                // ctx 已随本 handler 一起被移除；Netty 会把它当作转发节点继续往外传。
                super.connect(ctx, remoteAddress, localAddress, promise);
                return;
            }
        }

        if (config.socksHost == null || config.socksHost.isBlank()) {
            // 直连中转服务器：不做 SOCKS5 握手，channelActive 里直接宣布隧道就绪。
            this.skipSocks5 = true;
            super.connect(ctx, relayAddress, localAddress, promise);
            return;
        }

        // 把对 MC 服务器的 connect 改写成对 SOCKS5 代理的 connect。
        super.connect(ctx, proxyAddress, null, promise);
    }

    /** 逐服务器绕过规则匹配：支持「host」与「host:port」两种键 */
    private boolean isServerBypassed(String host, String hostPort) {
        if (config.serverBypass == null || config.serverBypass.isEmpty()) {
            return false;
        }
        for (var e : config.serverBypass.entrySet()) {
            if (Boolean.TRUE.equals(e.getValue()) && e.getKey() != null) {
                String key = e.getKey().trim();
                if (key.equalsIgnoreCase(hostPort) || key.equalsIgnoreCase(host)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** 拆除本模组装上的所有代理处理器，恢复成「原生直连」pipeline */
    private void removeProxyHandlers(io.netty.channel.ChannelPipeline p) {
        for (String name : new String[]{
                RelayClientHandler.NAME,
                RelayFrameEncoder.class.getSimpleName(),
                RelayFrameDecoder.class.getSimpleName(),
                Socks5ConnectHandler.NAME
        }) {
            if (p.get(name) != null) {
                p.remove(name);
            }
        }
    }

    // ================= 握手发送 =================

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        if (skipSocks5) {
            // 直连中转服务器：没有 SOCKS5 往返，连上即视为隧道就绪。
            stage = Stage.DONE;
            super.channelActive(ctx);
            LOGGER.info("未配置 SOCKS5（socksHost 为空），直连中转服务器 {}:{}",
                    relayAddress.getHostString(), relayAddress.getPort());
            ctx.fireChannelRead(Socks5TunnelReady.INSTANCE);
            ctx.pipeline().remove(this);
            return;
        }

        boolean hasAuth = config.socksUsername != null && !config.socksUsername.isEmpty();

        // 方法协商报文：VER NMETHODS METHOD...（一次性写入，减少 RTT）
        ByteBuf out = Unpooled.buffer();
        out.writeByte(VER);
        if (hasAuth) {
            out.writeByte(2);
            out.writeByte(METHOD_NO_AUTH);
            out.writeByte(METHOD_USER_PASS);
        } else {
            out.writeByte(1);
            out.writeByte(METHOD_NO_AUTH);
        }
        ctx.writeAndFlush(out);
        LOGGER.info("SOCKS5 握手开始：代理 {}:{} -> 中转服务器 {}:{} -> 目标 {}",
                proxyAddress.getHostString(), proxyAddress.getPort(),
                relayAddress.getHostString(), relayAddress.getPort(),
                target == null ? "(待 connect 回填)" : target.getHostString() + ":" + target.getPort());
        super.channelActive(ctx);
    }

    // ================= 响应状态机 =================

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!(msg instanceof ByteBuf data)) {
            super.channelRead(ctx, msg);
            return;
        }

        // 把新到达的字节累积到 pending，统一解析（处理 TCP 半包）
        if (pending == null) {
            pending = Unpooled.buffer();
        }
        pending.writeBytes(data);
        data.release();

        try {
            while (true) {
                int consumed = processStage(ctx);
                if (consumed == 0) {
                    break; // 数据不足，等下一批
                }
            }
        } catch (Exception e) {
            LOGGER.error("SOCKS5 握手异常，断开连接：{}", e.getMessage());
            cleanup(ctx);
            ctx.close();
        }
    }

    /**
     * 按当前阶段解析累积缓冲，返回本次消耗的字节数（0 = 数据不足）。
     */
    private int processStage(ChannelHandlerContext ctx) {
        switch (stage) {
            case GREETING: {
                // 期望：VER(1) + METHOD(1) = 2 字节
                if (pending.readableBytes() < 2) return 0;
                byte ver = pending.readByte();
                byte method = pending.readByte();
                if (ver != VER || method == METHOD_INVALID) {
                    LOGGER.error("SOCKS5 代理拒绝了所有认证方法");
                    cleanup(ctx);
                    ctx.close();
                    return 0;
                }
                pending.discardReadBytes();
                if (method == METHOD_USER_PASS) {
                    // 代理要求用户名/密码认证（RFC 1929）
                    byte[] user = config.socksUsername.getBytes(StandardCharsets.UTF_8);
                    byte[] pass = config.socksPassword == null ? new byte[0]
                            : config.socksPassword.getBytes(StandardCharsets.UTF_8);
                    ByteBuf out = Unpooled.buffer();
                    out.writeByte(0x01);            // 认证子协议版本
                    out.writeByte(user.length);
                    out.writeBytes(user);
                    out.writeByte(pass.length);
                    out.writeBytes(pass);
                    ctx.writeAndFlush(out);
                    stage = Stage.AUTH;
                } else {
                    sendConnectRequest(ctx);
                }
                return 1;
            }
            case AUTH: {
                // 期望：VER(1) + STATUS(1) = 2 字节
                if (pending.readableBytes() < 2) return 0;
                pending.readByte(); // 子协议版本
                byte status = pending.readByte();
                pending.discardReadBytes();
                if (status != 0x00) {
                    LOGGER.error("SOCKS5 用户名/密码认证失败（请检查 socksUsername / socksPassword）");
                    cleanup(ctx);
                    ctx.close();
                    return 0;
                }
                LOGGER.info("SOCKS5 认证通过");
                sendConnectRequest(ctx);
                return 1;
            }
            case CONNECT_REQUEST: {
                // 期望：VER(1) REP(1) RSV(1) ATYP(1) 变长地址 BND.PORT(2)
                if (pending.readableBytes() < 4) return 0;
                int headIndex = pending.readerIndex();
                byte rep = pending.getByte(headIndex + 1);
                byte atyp = pending.getByte(headIndex + 3);

                // 先算「这个回复总共多长」，确认收齐后再推进 readerIndex，
                // 否则半包时会读到错位的数据。
                int addrLen;
                switch (atyp) {
                    case ATYP_IPV4 -> addrLen = 4;
                    case ATYP_IPV6 -> addrLen = 16;
                    case ATYP_DOMAIN -> {
                        // 域名的长度字节在 headIndex+4，读到它需要至少 5 字节。
                        // 旧实现在只有 4 字节时直接 getByte(4) 会抛
                        // IndexOutOfBoundsException，把正常的半包变成「握手异常断链」。
                        if (pending.readableBytes() < 5) {
                            return 0;
                        }
                        addrLen = 1 + (pending.getByte(headIndex + 4) & 0xFF);
                    }
                    default -> {
                        LOGGER.error("SOCKS5 回复了未知地址类型: {}", atyp);
                        cleanup(ctx);
                        ctx.close();
                        return 0;
                    }
                }
                int need = 4 + addrLen + 2; // 头 + 地址 + 端口
                if (pending.readableBytes() < need) return 0; // 数据未收齐，等下一批

                pending.skipBytes(need);
                pending.discardReadBytes();

                if (rep != 0x00) {
                    LOGGER.error("SOCKS5 CONNECT 失败，错误码 {}（0=成功，无法连接中转服务器）", rep);
                    cleanup(ctx);
                    ctx.close();
                    return 0;
                }

                // 隧道已建立：移除自身，后续字节完全透明直传
                stage = Stage.DONE;
                LOGGER.info("SOCKS5 隧道建立成功，MCPX 协议将在隧道内传输至 {}",
                        target == null ? "(目标未知)" : target.getHostString() + ":" + target.getPort());

                // 取出 CONNECT 回复之后可能已经到达的多余字节（服务器抢先发的数据）。
                // 旧实现直接 remove(this)，这些字节会随 pending 一起被 release 掉 —— 静默丢数据。
                ByteBuf leftover = null;
                if (pending != null && pending.isReadable()) {
                    leftover = pending.readRetainedSlice(pending.readableBytes());
                }

                // 通知上层处理器（RelayClientHandler）SOCKS5 隧道已就绪，可发起 MCPX 握手
                ctx.fireChannelRead(Socks5TunnelReady.INSTANCE);
                cleanup(ctx);
                ctx.pipeline().remove(this);
                if (leftover != null) {
                    ctx.fireChannelRead(leftover);
                }
                return 0;
            }
            default:
                return 0;
        }
    }

    /** 发送 CONNECT 请求：连接中转服务器的 MCPX 端口（默认 25580） */
    private void sendConnectRequest(ChannelHandlerContext ctx) {
        ByteBuf out = Unpooled.buffer();
        out.writeByte(VER);
        out.writeByte(CMD_CONNECT);
        out.writeByte(0x00); // RSV 保留位

        InetAddress addr = relayAddress.getAddress();
        // 未解析（域名形式）时 getAddress() 返回 null，必须降级为 ATYP_DOMAIN，
        // 否则下面的 addr.getAddress() 会抛 NPE。
        if (addr == null) {
            byte[] host = relayAddress.getHostString().getBytes(StandardCharsets.UTF_8);
            out.writeByte(ATYP_DOMAIN);
            out.writeByte(host.length);
            out.writeBytes(host);
        } else if (addr instanceof Inet4Address) {
            out.writeByte(ATYP_IPV4);
            out.writeBytes(addr.getAddress()); // 4 字节
        } else {
            out.writeByte(ATYP_IPV6);
            out.writeBytes(addr.getAddress()); // 16 字节
        }
        out.writeShort(relayAddress.getPort());
        ctx.writeAndFlush(out);
        stage = Stage.CONNECT_REQUEST;
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        cleanup(ctx);
        super.channelInactive(ctx);
    }

    /**
     * handler 被移出 pipeline 时的兜底释放。
     * 隧道建立路径已显式 cleanup，这里只是保证「异常移除 / pipeline 重建」
     * 等路径不会漏掉 pending 缓冲（released 后 pending 置 null，可重入）。
     */
    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        cleanup(ctx);
        super.handlerRemoved(ctx);
    }

    /** 释放累积缓冲，防止内存泄漏 */
    private void cleanup(ChannelHandlerContext ctx) {
        if (pending != null) {
            pending.release();
            pending = null;
        }
    }

    /**
     * 从 pipeline 中取回 SOCKS5 handler 已回填的真实目标地址。
     *
     * 为什么需要这个静态方法：Socks5ConnectHandler 在隧道建立后会把自己从
     * pipeline 移除，此时 RelayClientHandler 无法再通过 pipeline.get() 找到它。
     * 所以目标地址必须在移除前被「接住」——这里用 pipeline 的 channel 属性
     * 做中转，由 Socks5ConnectHandler 在 connect() 时写入。
     */
    public static InetSocketAddress currentTarget(io.netty.channel.ChannelPipeline pipeline) {
        return pipeline.channel().attr(TARGET_KEY).get();
    }

    /** channel 属性：真实目标地址（跨 handler 传递用） */
    public static final io.netty.util.AttributeKey<InetSocketAddress> TARGET_KEY =
            io.netty.util.AttributeKey.valueOf("mcproxy_target");
}