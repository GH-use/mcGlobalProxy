package com.mcglobalproxy.proxy;

// ============================================================
// 代理管道安装器 v2 —— 仅 SOCKS5 接入中转服务器
// ------------------------------------------------------------
// 架构：
//   MC 流量 → Mod → SOCKS5 (127.0.0.1:7890) → 中转服务器 mcproxy-relay
//                                           → 真实 MC 服务器
//
// MCPX 协议在 SOCKS5 隧道内自动协商：
//   - 传输层：TCP / KCP / QUIC
//   - 压缩：zstd 字典压缩
//   - UDP：广播包转发、NAT 穿透
//   - 低带宽：差分编码、选择性丢弃
// 服务端零配置：单命令运行
// ============================================================

import com.mcglobalproxy.capture.TrafficCounterHandler;
import com.mcglobalproxy.config.ProxyConfig;
import io.netty.channel.Channel;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

public final class ProxyPipelineInstaller {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理");

    /** 防止重复安装的 channel 属性标记 */
    private static final AttributeKey<Boolean> INSTALLED = AttributeKey.valueOf("mcproxy_installed");

    private ProxyPipelineInstaller() {
    }

    /**
     * 在连接建立前安装代理处理器。
     *
     * @param channel MC 刚创建的 Netty channel（尚未连接）
     * @param target  MC 将要连接的真实服务器地址（已解析）
     */
    public static void install(Channel channel, InetSocketAddress target) {
        ProxyConfig config = ProxyConfig.get();
        config.sanitize();

        // 幂等保护：一个 channel 只安装一次
        if (channel.attr(INSTALLED).get() != null) {
            return;
        }
        channel.attr(INSTALLED).set(Boolean.TRUE);

        String host = target.getHostString();

        // 全局代理开关关闭：仅安装字节统计，完全直连
        if (!config.globalEnabled) {
            channel.pipeline().addFirst(TrafficCounterHandler.NAME, new TrafficCounterHandler());
            LOGGER.info("全局代理已关闭（直连仅统计）：目标 {}:{}", host, target.getPort());
            return;
        }

        // 逐服务器绕过：若该地址在 serverBypass 且值为 true，则直连（仅统计）
        if (config.serverBypass != null && Boolean.TRUE.equals(config.serverBypass.get(host))) {
            channel.pipeline().addFirst(TrafficCounterHandler.NAME, new TrafficCounterHandler());
            LOGGER.info("服务器 {}:{} 设置为绕过代理（直连仅统计）", host, target.getPort());
            return;
        }

        // 排除名单内的主机直连（仅保留流量统计）
        boolean excluded = config.isExcluded(host);
        if (excluded) {
            channel.pipeline().addFirst(TrafficCounterHandler.NAME, new TrafficCounterHandler());
            LOGGER.info("主机 {} 在排除名单中（直连仅统计）", host);
            return;
        }

        // 统一模式：SOCKS5 接入中转服务器
        // 1. 先装流量统计（最先入队，统计最准确）
        channel.pipeline().addFirst(TrafficCounterHandler.NAME, new TrafficCounterHandler());

        // 2. SOCKS5 握手处理器：连接配置的 SOCKS5 代理（如 v2rayN/clash）
        //    CONNECT 目标为中转服务器地址（由服务端启动参数决定，这里不需要知道）
        //    实际上：客户端连 SOCKS5，发 CONNECT 到中转服务器的 MCPX 端口
        //    但 SOCKS5 不支持在握手阶段指定目标地址（需要 CONNECT 命令）
        //    我们在 RelayClientHandler 中通过 MCPX OPEN 帧指定真实目标
        InetSocketAddress socksProxyAddr = new InetSocketAddress(config.socksHost, config.socksPort);
        channel.pipeline().addFirst(Socks5ConnectHandler.NAME,
                new Socks5ConnectHandler(socksProxyAddr, target, config));

        // 3. MCPX 编解码器
        channel.pipeline().addFirst(RelayFrameEncoder.class.getSimpleName(), new RelayFrameEncoder());
        channel.pipeline().addFirst(RelayFrameDecoder.class.getSimpleName(), new RelayFrameDecoder());

        // 4. 业务处理器：MCPX 握手、心跳、分片、UDP 支持
        channel.pipeline().addFirst(RelayClientHandler.NAME,
                new RelayClientHandler(target, config));

        LOGGER.info("SOCKS5 接入中转模式：SOCKS5 {}:{} -> 中转服务器 -> 目标 {}:{}（分片 {} 字节，心跳 {} 秒，UDP={}, 压缩={}, 传输偏好={}）",
                config.socksHost, config.socksPort,
                host, target.getPort(),
                config.chunkSizeBytes, config.heartbeatIntervalSeconds,
                config.udpEnabled, config.compressionEnabled,
                config.transportPreference);
    }
}