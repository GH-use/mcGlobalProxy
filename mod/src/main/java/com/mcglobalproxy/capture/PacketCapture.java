package com.mcglobalproxy.capture;

// ============================================================
// 全局数据包捕获模块
// ------------------------------------------------------------
// 职责：
//   1. 统计客户端收到的所有 Minecraft 数据包（入站 / 出站）
//   2. 按数据包类型分类计数，方便排查协议问题
//   3. 统计底层原始字节流量（由 TrafficCounterHandler 回填）
//   4. 可选：逐包详细日志（captureVerboseLog）
//
// 数据来源：
//   - Mixin 注入 Connection#sendPacket   —— 所有出站包的唯一汇聚点
//   - Mixin 注入 Connection#channelRead0 —— 所有入站包的解码出口
// 这两个注入点覆盖 100% 的 MC 网络数据包（含握手/加密/压缩/分bundles等全部阶段）。
// ============================================================

import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class PacketCapture {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理/捕获");

    // ---------------- 计数器 ----------------

    /** 出站数据包总数（客户端 -> 服务端） */
    public static final AtomicLong OUTBOUND_COUNT = new AtomicLong();

    /** 入站数据包总数（服务端 -> 客户端） */
    public static final AtomicLong INBOUND_COUNT = new AtomicLong();

    /** 出站原始字节数（代理链路实际发送） */
    public static final AtomicLong OUTBOUND_BYTES = new AtomicLong();

    /** 入站原始字节数（代理链路实际接收） */
    public static final AtomicLong INBOUND_BYTES = new AtomicLong();

    /** 按数据包类型统计：类简单名 -> 数量（并发安全） */
    private static final Map<String, AtomicLong> PACKET_TYPE_STATS = new ConcurrentHashMap<>();

    /** 逐包详细日志开关（来自配置） */
    private static volatile boolean verboseLog = false;

    private PacketCapture() {
    }

    /** 设置详细日志开关（模组初始化时调用） */
    public static void setVerboseLog(boolean verbose) {
        verboseLog = verbose;
    }

    // ---------------- 捕获入口 ----------------

    /**
     * 捕获一个出站数据包。
     * 由 ConnectionMixin 在 Connection#sendPacket 头部调用 ——
     * 该方法是 MC 所有发包逻辑（直接发送、排队延迟发送）的唯一出口。
     */
    public static void onOutbound(Packet<? extends PacketListener> packet) {
        OUTBOUND_COUNT.incrementAndGet();
        record(packet, "出站");
    }

    /**
     * 捕获一个入站数据包。
     * 由 ConnectionMixin 在 Connection#channelRead0 头部调用 ——
     * 该方法是 Netty 解码后、交给 PacketListener 处理前的最后一站，
     * 覆盖所有入站包（包括 bundle 包）。
     */
    public static void onInbound(Packet<? extends PacketListener> packet) {
        INBOUND_COUNT.incrementAndGet();
        record(packet, "入站");
    }

    /** 通用记录：按类型统计 + 可选详细日志 */
    private static void record(Packet<? extends PacketListener> packet, String direction) {
        if (packet == null) {
            return;
        }
        String name = packet.getClass().getSimpleName();
        PACKET_TYPE_STATS.computeIfAbsent(name, k -> new AtomicLong()).incrementAndGet();

        if (verboseLog) {
            LOGGER.info("[{}] {} ({})", direction, name,
                    packet.getClass().getName());
        }
    }

    // ---------------- 统计输出 ----------------

    /**
     * 生成当前统计摘要（由模组主类定时调用打印）。
     * 格式为多行文本，包含总量、字节量与 Top 类型的计数。
     */
    public static String buildStatsSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("==== MC 全局代理 - 网络统计 ====\n");
        sb.append(String.format("出站包: %d 个 / %.2f MB%n", OUTBOUND_COUNT.get(),
                OUTBOUND_BYTES.get() / 1048576.0));
        sb.append(String.format("入站包: %d 个 / %.2f MB%n", INBOUND_COUNT.get(),
                INBOUND_BYTES.get() / 1048576.0));
        sb.append("---- Top 数据包类型 ----\n");
        PACKET_TYPE_STATS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                .limit(10)
                .forEach(e -> sb.append(String.format("  %-45s %d%n", e.getKey(), e.getValue().get())));
        return sb.toString();
    }
}
