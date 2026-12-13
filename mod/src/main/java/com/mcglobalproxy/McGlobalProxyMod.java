package com.mcglobalproxy;

// ============================================================
// MC 全局网络代理模组 —— 主入口
// ------------------------------------------------------------
// Forge 1.20.1 客户端模组。职责：
//   1. 游戏启动时加载配置（config/mcglobalproxy.json）
//   2. 打印初始化横幅，展示当前代理模式
//   3. 定时输出网络统计摘要（借助 ClientTickEvent）
//
// 实际的网络工作由以下模块完成：
//   - mixin.ConnectionMixin        ：注入 Connection 完成捕获与代理安装
//   - proxy.ProxyPipelineInstaller ：按配置把代理处理器装入 pipeline
//   - proxy.RelayClientHandler     ：自定义 TCP 中继（分片/心跳）
//   - proxy.Socks5ConnectHandler   ：SOCKS5 握手
//   - capture.PacketCapture        ：数据包统计
// ============================================================

import com.mcglobalproxy.capture.PacketCapture;
import com.mcglobalproxy.config.ProxyConfig;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod("mcglobalproxy")
public class McGlobalProxyMod {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理");

    /** 上次打印统计的时间戳（毫秒） */
    private long lastStatsTime = System.currentTimeMillis();

    public McGlobalProxyMod() {
        // 步骤 1：加载并校验配置（首次运行自动生成默认配置文件）
        ProxyConfig config = ProxyConfig.get();
        config.sanitize();

        // 步骤 2：按配置设置捕获模块
        PacketCapture.setVerboseLog(config.captureVerboseLog);

        // 步骤 3：注册 tick 事件（用于周期性统计输出）
        MinecraftForge.EVENT_BUS.register(this);

        // 步骤 4：初始化横幅
        // 版本号从 manifest 取（gradle 的 Implementation-Version），取不到回退 dev。
        // 旧版硬编码 v1.0.0，与 gradle.properties 的 mod_version 长期不一致。
        String modVer = McGlobalProxyMod.class.getPackage().getImplementationVersion();
        if (modVer == null || modVer.isBlank()) {
            modVer = "dev";
        }
        LOGGER.info("================================================");
        LOGGER.info("  MC 全局网络代理模组 v{}（Forge 1.20.1）", modVer);
        LOGGER.info("  代理链: SOCKS5 {}:{} -> 中转 {}:{}", config.socksHost, config.socksPort,
                config.relayHost, config.relayPort);
        LOGGER.info("  分片大小: {} 字节  心跳间隔: {} 秒",
                config.chunkSizeBytes, config.heartbeatIntervalSeconds);
        LOGGER.info("  配置文件: config/mcglobalproxy.json");
        LOGGER.info("================================================");

        if ("change-me".equals(config.relayAuthToken)) {
            LOGGER.warn("提醒：正在使用默认鉴权令牌 'change-me'，请修改为与中继服务端一致的值！");
        }
    }

    /**
     * 每个客户端 tick 触发；按配置间隔打印一次网络统计摘要。
     * statsIntervalSeconds <= 0 时关闭统计打印。
     */
    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        ProxyConfig config = ProxyConfig.get();
        int interval = config.statsIntervalSeconds;
        if (interval <= 0) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastStatsTime >= interval * 1000L) {
            lastStatsTime = now;
            // 只在有流量时打印，避免空转刷屏
            if (PacketCapture.OUTBOUND_COUNT.get() > 0 || PacketCapture.INBOUND_COUNT.get() > 0) {
                LOGGER.info("\n{}", PacketCapture.buildStatsSummary());
            }
        }
    }
}
