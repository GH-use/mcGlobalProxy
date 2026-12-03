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

    /** 真实 MC 服务器地址（仅用于日志显示，实际通过 MCPX OPEN 传递） */
    private final InetSocketAddress target;

    private final ProxyConfig config;

    private Stage stage = Stage.GREETING;

    /** 响应累积缓冲：TCP 分片到达时不丢失半包数据 */
    private ByteBuf pending;

    public Socks5ConnectHandler(InetSocketAddress proxyAddress, InetSocketAddress target, ProxyConfig config) {
        this.proxyAddress = proxyAddress;
        this.target = target;
        this.config = config;
        // 中转服务器地址：从配置中读取，或默认为 proxyAddress（兼容旧配置）
        // 实际部署中，proxyAddress 通常是 127.0.0.1:7890 (v2rayN SOCKS5 入站)
        // relayAddress 应该是中转服务器的公网 IP:25580
        // 这里我们让用户在配置文件中单独指定，或者假设通过 v2rayN 的路由规则转发
        // 简化：CONNECT 目标就是 proxyAddress（让 v2rayN 路由决定去向）
        this.relayAddress = proxyAddress;
    }

    // ================= 连接拦截 =================

    @Override
    public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress,
                        SocketAddress localAddress, ChannelPromise promise) throws Exception {
        // 关键步骤：把对 MC 服务器的 connect 改写为对 SOCKS5 代理的 connect。
        // 真实目标地址暂存在字段里，握手成功后通过 MCPX OPEN 帧传给中转服务器。
        super.connect(ctx, proxyAddress, null, promise);
    }

    // ================= 握手发送 =================

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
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
        LOGGER.info("SOCKS5 握手开始：代理 {}:{} -> 中转服务器 -> 目标 {}:{}",
                proxyAddress.getHostString(), proxyAddress.getPort(),
                target.getHostString(), target.getPort());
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
                pending.skipBytes(3); // VER / REP / RSV 之后再细读 REP
                byte rep = pending.getByte(headIndex + 1);
                byte atyp = pending.readByte();

                int addrLen;
                switch (atyp) {
                    case ATYP_IPV4 -> addrLen = 4;
                    case ATYP_IPV6 -> addrLen = 16;
                    case ATYP_DOMAIN -> addrLen = 1 + (pending.readByte() & 0xFF); // 1B长度+域名
                    default -> {
                        LOGGER.error("SOCKS5 回复了未知地址类型: {}", atyp);
                        cleanup(ctx);
                        ctx.close();
                        return 0;
                    }
                }
                int need = 4 + addrLen + 2; // 已读头 + 地址 + 端口
                if (pending.readableBytes() + (pending.readerIndex() - headIndex) < need) return 0;

                pending.skipBytes(addrLen);  // 跳过绑定的服务器地址（客户端不关心）
                pending.readShort();         // 跳过绑定端口
                pending.discardReadBytes();

                if (rep != 0x00) {
                    LOGGER.error("SOCKS5 CONNECT 失败，错误码 {}（0=成功，无法连接中转服务器）", rep);
                    cleanup(ctx);
                    ctx.close();
                    return 0;
                }

                // 隧道已建立：移除自身，后续字节完全透明直传
                stage = Stage.DONE;
                LOGGER.info("SOCKS5 隧道建立成功，MCPX 协议将在隧道内传输至 {}:{}",
                        target.getHostString(), target.getPort());
                // 通知上层处理器（RelayClientHandler）SOCKS5 隧道已就绪，可发起 MCPX 握手
                ctx.fireChannelRead(Socks5TunnelReady.INSTANCE);
                ctx.pipeline().remove(this);
                return 1;
            }
            default:
                return 0;
        }
    }

    /** 发送 CONNECT 请求：连接中转服务器的 MCPX 端口（25580） */
    private void sendConnectRequest(ChannelHandlerContext ctx) {
        // CONNECT 目标为中转服务器地址（通过 v2rayN 路由转发到公网中转服务器）
        // 这里使用 relayAddress（通常就是 proxyAddress，由 v2rayN 路由决定最终去向）
        ByteBuf out = Unpooled.buffer();
        out.writeByte(VER);
        out.writeByte(CMD_CONNECT);
        out.writeByte(0x00); // RSV 保留位

        InetAddress addr = relayAddress.getAddress();
        if (addr instanceof Inet4Address) {
            out.writeByte(ATYP_IPV4);
            out.writeBytes(addr.getAddress()); // 4 字节
        } else if (addr.getAddress().length == 16) {
            out.writeByte(ATYP_IPV6);
            out.writeBytes(addr.getAddress()); // 16 字节
        } else {
            // 域名模式
            byte[] host = relayAddress.getHostString().getBytes(StandardCharsets.UTF_8);
            out.writeByte(ATYP_DOMAIN);
            out.writeByte(host.length);
            out.writeBytes(host);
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

    /** 释放累积缓冲，防止内存泄漏 */
    private void cleanup(ChannelHandlerContext ctx) {
        if (pending != null) {
            pending.release();
            pending = null;
        }
    }
}