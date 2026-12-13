package com.mcglobalproxy.proxy;

// ============================================================
// 代理管道安装器 v2 —— 仅 SOCKS5 接入中转服务器
// ------------------------------------------------------------
// 架构：
//   MC 流量 → Mod → SOCKS5 (127.0.0.1:7890) → 中转服务器 mcproxy-relay
//                                           → 真实 MC 服务器
//
// Netty pipeline 方向约定（务必牢记）：
//   出站 write：tail → ... → head → Socket
//   入站 read ：Socket → head → ... → tail
//   所以「越靠近 Socket」的 handler 越靠 head，「越靠近 MC 业务」越靠 tail。
//
// 目标顺序（从 Socket 到 MC）：
//   head → TrafficCounterHandler → Socks5ConnectHandler
//        → RelayFrameDecoder → RelayFrameEncoder → RelayClientHandler
//        → splitter → (MC 原生 handlers) → tail
//
// 注入时机是 configureSerialization 的 RETURN：该方法体里才把 splitter 等
// MC 原生 handler 装配进 pipeline，HEAD 处 pipeline 还是空的，无法 addBefore 锚定。
//
// 装配策略（双保险）：
//   1. 若 pipeline 中能找到 splitter（MC 1.20.1 标准名），用 addBefore 由内向外
//      逐个锚定插入，顺序确定、不依赖已有 handler 数量。
//   2. 找不到时回退到「逆序 addFirst」：连续 addFirst 会把后插的排到最前，
//      所以必须按 tail→head 的逆序书写，才能得到 head→...→tail 的正序结果。
//      旧实现按正序写了 5 次 addFirst，结果整条 pipeline 完全颠倒，
//      SOCKS5 握手帧被当成 MCPX 数据帧封装，隧道永远建不起来。
// ============================================================

import com.mcglobalproxy.capture.TrafficCounterHandler;
import com.mcglobalproxy.config.ProxyConfig;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelPipeline;
import io.netty.util.AttributeKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

public final class ProxyPipelineInstaller {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理");

    /** 防止重复安装的 channel 属性标记 */
    private static final AttributeKey<Boolean> INSTALLED = AttributeKey.valueOf("mcproxy_installed");

    /** MC 1.20.1 原生拆包器名字（pipeline 里最靠 head 的业务解包节点） */
    private static final String MC_SPLITTER = "splitter";

    private ProxyPipelineInstaller() {
    }

    /**
     * 在 TCP 连接发起前安装代理处理器。
     *
     * @param pipeline MC 刚配置好、尚未连接的 Netty pipeline
     */
    public static void install(ChannelPipeline pipeline) {
        ProxyConfig config = ProxyConfig.get();
        config.sanitize();

        // 幂等保护：一条 pipeline 只安装一次
        if (pipeline.channel().attr(INSTALLED).get() != null) {
            return;
        }
        pipeline.channel().attr(INSTALLED).set(Boolean.TRUE);

        // 全局代理开关关闭：仅安装字节统计，完全直连
        if (!config.globalEnabled) {
            installByAnchor(pipeline, TrafficCounterHandler.NAME, new TrafficCounterHandler());
            LOGGER.info("全局代理已关闭（直连仅统计）");
            return;
        }

        // 说明：逐服务器绕过 / 排除名单需要「真实目标地址」，而本方法执行时
        // connect 还未发生、拿不到 remoteAddress。这两项判断下沉到
        // Socks5ConnectHandler.connect() 内执行，避免在拿不到地址时误判。

        InetSocketAddress socksProxyAddr = new InetSocketAddress(config.socksHost, config.socksPort);

        // 组装 5 个 handler 的「从 Socket 到 MC」正序表
        ChannelHandler[] socketToMc = {
                new TrafficCounterHandler(),                                   // 1. 最靠近 Socket
                new Socks5ConnectHandler(socksProxyAddr, config),              // 2. SOCKS5 握手
                new RelayFrameDecoder(),                                       // 3. MCPX 解码
                new RelayFrameEncoder(),                                       // 4. MCPX 编码
                new RelayClientHandler(config)                                 // 5. 最靠近 MC
        };
        String[] names = {
                TrafficCounterHandler.NAME,
                Socks5ConnectHandler.NAME,
                RelayFrameDecoder.class.getSimpleName(),
                RelayFrameEncoder.class.getSimpleName(),
                RelayClientHandler.NAME
        };

        if (pipeline.get(MC_SPLITTER) != null) {
            // addBefore 锚定：后插入的紧贴锚点，所以必须「由外向内」正序插入。
            for (int i = 0; i < socketToMc.length; i++) {
                pipeline.addBefore(MC_SPLITTER, names[i], socketToMc[i]);
            }
        } else {
            // 回退：addFirst 后插入的在最前，所以必须「由内向外」逆序插入。
            LOGGER.warn("未找到 '{}' handler，回退为逆序 addFirst 装配", MC_SPLITTER);
            for (int i = socketToMc.length - 1; i >= 0; i--) {
                pipeline.addFirst(names[i], socketToMc[i]);
            }
        }

        LOGGER.info("SOCKS5 接入中转模式：SOCKS5 {}:{} -> 中转 {}:{}（分片 {} 字节，心跳 {} 秒，UDP={}, 压缩={}, 传输偏好={}）",
                config.socksHost, config.socksPort, config.relayHost, config.relayPort,
                config.chunkSizeBytes, config.heartbeatIntervalSeconds,
                config.udpEnabled, config.compressionEnabled,
                config.transportPreference);
    }

    /** 幂等添加单个 handler（用于「仅统计」的降级分支） */
    private static void installByAnchor(ChannelPipeline pipeline, String name, ChannelHandler handler) {
        if (pipeline.get(name) != null) {
            return;
        }
        if (pipeline.get(MC_SPLITTER) != null) {
            pipeline.addBefore(MC_SPLITTER, name, handler);
        } else {
            pipeline.addFirst(name, handler);
        }
    }
}
