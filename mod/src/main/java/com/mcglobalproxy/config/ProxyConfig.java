package com.mcglobalproxy.config;

// ============================================================
// 代理配置模块 v2 —— 仅保留 SOCKS5 接入，MCPX 协议内部处理
// ------------------------------------------------------------
// 设计原则：
//   1. 模组配置极简：只需填 SOCKS5 地址/端口/鉴权
//   2. 所有高级特性（KCP/QUIC、压缩、UDP、差分编码）由 MCPX 握手自动协商
//   3. 无需用户理解传输层细节，协议自动选择最优路径
//   4. 服务端零配置：单命令运行，参数即配置
// ============================================================

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.minecraftforge.fml.loading.FMLPaths;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class ProxyConfig {

    /** Gson 实例：带格式化输出，便于玩家手动编辑配置文件 */
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    // ---------------- 配置项 ----------------

    /**
     * 全局代理开关：false 时整个模组均不代理（仅做捕获统计）
     */
    public boolean globalEnabled = true;

    /**
     * SOCKS5 代理地址（必填）：模组通过 SOCKS5 连接中转服务器
     * 默认 127.0.0.1:7890（对齐 v2rayN / clash 常用端口）
     */
    public String socksHost = "127.0.0.1";

    /** SOCKS5 代理端口 */
    public int socksPort = 7890;

    /** SOCKS5 用户名（可为空 = 匿名认证） */
    public String socksUsername = "";

    /** SOCKS5 密码（可为空） */
    public String socksPassword = "";

    /**
     * 中转服务器地址（MCPX 监听端，SOCKS5 CONNECT 的真正目标）。
     * 注意：这是「SOCKS5 握手成功后要连的地址」，不是 SOCKS5 代理本身。
     * 旧版本误把 CONNECT 目标写成 SOCKS5 代理自身，导致数据被回环到自己，已修正。
     */
    public String relayHost = "127.0.0.1";

    /** 中转服务器端口（mcproxy-relay 的 -p，默认 25580） */
    public int relayPort = 25580;

    /**
     * 中继鉴权令牌：必须与中转服务端启动参数 -t 一致
     * 握手时携带，错误即拒绝连接
     */
    public String relayAuthToken = "change-me";

    /**
     * 分片大小（字节）：MCPX 数据帧最大载荷
     * 默认 32 KiB，协商时会取客户端与服务端的最小值
     */
    public int chunkSizeBytes = 32768;

    /** 心跳间隔（秒）：自适应心跳，链路空闲时降频，活跃时提频 */
    public int heartbeatIntervalSeconds = 15;

    /** 是否启用 UDP 转发（语音、广播包、NAT 穿透辅助） */
    public boolean udpEnabled = true;

    /** 是否启用 zstd 压缩（自动协商，阈值 256 字节） */
    public boolean compressionEnabled = true;

    /**
     * 是否启用 XOR+Zstd 差分编码（需同时开启压缩）。
     * 注意：本版本两端均已移除 DELTA 帧的产生与消费（原实现数学上不可能生效，
     * 且解码端基准不更新会产出乱码）。该开关仅为向前兼容保留，握手时不产生
     * bit4 特征位，恒不影响线上行为。
     */
    public boolean deltaEnabled = false;

    /** 传输层偏好（0=TCP/1=KCP/2=QUIC，握手协商最终生效） */
    public int transportPreference = 0;

    /** 是否启用多路径并发（TCP/KCP/QUIC 同时运行，由 MCPX 握手协商） */
    public boolean multiPathEnabled = true;

    /** 低带宽模式：启用后减少心跳频率、启用差分编码、选择性丢弃非关键数据 */
    public boolean lowBandwidthMode = false;

    /** 数据包捕获：是否打印每个数据包的详细日志（默认关闭，避免刷屏） */
    public boolean captureVerboseLog = false;

    /** 统计信息：每 N 秒打印一次收发统计（0 = 关闭） */
    public int statsIntervalSeconds = 30;

    /** 不需要代理的主机名/地址列表（例如本地局域网服务器） */
    public String[] excludeHosts = new String[0];

    /**
     * 逐服务器绕过代理的地址集合（由 GUI 勾选决定）。
     * 键为服务器地址字符串，值为 true 表示该服务器绕过代理（直连）。
     * 仅在 globalEnabled=true 时生效；globalEnabled=false 时全部直连。
     */
    public java.util.Map<String, Boolean> serverBypass = new java.util.LinkedHashMap<>();

    // ---------------- 单例与加载逻辑 ----------------

    /** 全局唯一配置实例 */
    private static ProxyConfig instance;

    /** 获取全局配置实例（模组初始化时已加载） */
    public static ProxyConfig get() {
        if (instance == null) {
            load();
        }
        return instance;
    }

    /**
     * 从配置目录加载配置。
     * 配置文件路径：.minecraft/config/mcglobalproxy.json
     * 若文件不存在，会先用默认值生成一份，方便玩家修改。
     */
    public static ProxyConfig load() {
        Path path = FMLPaths.CONFIGDIR.get().resolve("mcglobalproxy.json");
        try {
            if (Files.exists(path)) {
                // 读取已有配置（缺失字段自动保留默认值）
                instance = GSON.fromJson(Files.readString(path, StandardCharsets.UTF_8), ProxyConfig.class);
            }
        } catch (Exception e) {
            System.err.println("[MC全局代理] 配置文件读取失败，使用默认配置：" + e.getMessage());
        }
        if (instance == null) {
            instance = new ProxyConfig();
        }
        instance.save(); // 无论首次还是读取成功，都回写一次，保证文件始终是最新完整格式
        return instance;
    }

    /** 把当前配置写回磁盘（UTF-8、格式化缩进） */
    public void save() {
        Path path = FMLPaths.CONFIGDIR.get().resolve("mcglobalproxy.json");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(this), StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.err.println("[MC全局代理] 配置文件保存失败：" + e.getMessage());
        }
    }

    /**
     * 判断目标主机是否被排除（不代理）。
     * 在 excludeHosts 列表中的主机将保持直连，仅做捕获统计。
     */
    public boolean isExcluded(String host) {
        if (excludeHosts == null) {
            return false;
        }
        for (String h : excludeHosts) {
            if (h != null && h.equalsIgnoreCase(host)) {
                return true;
            }
        }
        return false;
    }

    /** 校验并修正非法配置值 */
    public void sanitize() {
        chunkSizeBytes = Math.max(1024, Math.min(1024 * 1024, chunkSizeBytes));
        heartbeatIntervalSeconds = Math.max(5, heartbeatIntervalSeconds);
        socksPort = Math.max(1, Math.min(65535, socksPort));
        relayPort = Math.max(1, Math.min(65535, relayPort));
        if (relayHost == null || relayHost.isBlank()) {
            relayHost = "127.0.0.1";
        }
        transportPreference = Math.max(0, Math.min(2, transportPreference));
        if (relayAuthToken == null) {
            relayAuthToken = "";
        }
    }
}