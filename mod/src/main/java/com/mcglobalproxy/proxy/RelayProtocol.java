package com.mcglobalproxy.proxy;

import java.util.EnumSet;

/**
 * MCPX 协议 v2.1 —— 多传输层并发、RTT 动态切换、最大压缩率、默认差分编码
 *
 * 设计目标：
 *   1. 极低延迟：TCP/KCP/QUIC 三层并发运行，共享同一会话状态
 *   2. 自动 RTT 测量与动态切换：根据 RTT 实时选择最优主传输层，备用热备快速切换
 *   3. 最大压缩率：zstd 字典压缩，分块流式传输
 *   4. 默认差分编码：XOR 差分，显著降低带宽占用
 *   5. UDP 支持：广播包捕获、UDP 连接转发、NAT 穿透辅助
 *   6. 零配置：单二进制、单命令运行、无配置文件
 *
 * 帧格式 v2.1（Big-Endian，帧头 11-15 字节，支持扩展）：
 *   +--------+--------+--------+----------------+--------+------------+
 *   | magic  | ver    | type   | payloadLen(4B) | flags  | payload    |
 *   | 4 字节 | 1 字节 | 1 字节 | 4 字节         | 1-2 字节 | 0~1MiB    |
 *   +--------+--------+--------+----------------+--------+------------+
 *   magic = 0x4D 0x43 0x50 0x58（ASCII "MCPX"）
 *   ver = 2
 *   flags: bit0=压缩(zstd), bit1=优先级, bit2=UDP帧, bit3=差分编码, bit4=分片, bit5=加密, bit6=传输层切换, bit7=多路径
 *
 * 传输层协商（握手时决定，运行时动态切换）：
 *   - TCP: 标准可靠流，兼容性最好
 *   - KCP: 弱网/高丢包环境，可配置 FEC、重传策略
 *   - QUIC: 0-RTT 重连、多路复用、内建加密
 *   - 三层并发：共享同一 session 状态，自动探测、自动切换、允许并发分担
 */
public final class RelayProtocol {

    /** 帧头魔数 "MCPX" */
    public static final int MAGIC = 0x4D435058;

    /** 协议版本 v2 */
    public static final byte VERSION = 2;

    /** 基础帧头长度（不含扩展 flags）：4+1+1+4 = 10 字节 */
    public static final int BASE_HEADER_LENGTH = 10;

    /** 扩展帧头长度（含 1 字节 flags）：11 字节 */
    public static final int EXT_HEADER_LENGTH = 11;

    /** 单帧 payload 上限（1MiB） */
    public static final int MAX_PAYLOAD = 1024 * 1024;

    /** 默认分片大小 32 KiB */
    public static final int DEFAULT_CHUNK_SIZE = 32768;

    /** zstd 压缩阈值：小于此值不压缩（避免开销） */
    public static final int COMPRESSION_THRESHOLD = 256;

    /** 默认心跳间隔（秒） */
    public static final int DEFAULT_HEARTBEAT_INTERVAL = 15;

    // ================= 传输层类型 =================

    public enum TransportType {
        TCP(0),      // 标准 TCP（默认，兼容性最好）
        KCP(1),      // KCP 协议（弱网优化，需外部 kcp-go 库）
        QUIC(2);     // QUIC 协议（0-RTT、多路复用，需 quic-go 库）

        private final byte id;

        TransportType(int id) {
            this.id = (byte) id;
        }

        public byte id() { return id; }

        public static TransportType fromId(byte id) {
            for (TransportType t : values()) {
                if (t.id == id) return t;
            }
            return TCP;
        }
    }

    // ================= 帧标志位 =================

    public enum FrameFlag {
        COMPRESSED(0x01),        // bit0: payload 已 zstd 压缩
        HIGH_PRIORITY(0x02),     // bit1: 高优先级（心跳、握手、控制帧）
        UDP_FRAME(0x04),         // bit2: UDP 帧（含 UDP 元数据）
        DELTA_ENCODED(0x08),     // bit3: 差分编码（相对前一帧，默认开启）
        FRAGMENTED(0x10),        // bit4: 大帧分片标记
        ENCRYPTED(0x20),         // bit5: 已加密（QUIC 内建或外层 TLS）
        TRANSPORT_SWITCH(0x40),  // bit6: 传输层切换指示
        MULTI_PATH(0x80);        // bit7: 多路径并发

        private final byte mask;

        FrameFlag(int mask) {
            this.mask = (byte) mask;
        }

        public byte mask() { return mask; }

        public static byte combine(EnumSet<FrameFlag> flags) {
            byte result = 0;
            for (FrameFlag f : flags) result |= f.mask;
            return result;
        }

        public static EnumSet<FrameFlag> parse(byte flags) {
            EnumSet<FrameFlag> set = EnumSet.noneOf(FrameFlag.class);
            for (FrameFlag f : values()) {
                if ((flags & f.mask) != 0) set.add(f);
            }
            return set;
        }
    }

    // ================= 帧类型 =================

    /** 客户端 -> 服务端：握手（版本+传输层协商+分片大小+压缩字典+鉴权令牌+多路径标志） */
    public static final byte TYPE_HANDSHAKE = 1;

    /** 服务端 -> 客户端：握手成功（协商后的参数、会话ID、压缩字典ID、可用传输层掩码） */
    public static final byte TYPE_HANDSHAKE_OK = 2;

    /** 服务端 -> 客户端：握手失败 */
    public static final byte TYPE_HANDSHAKE_FAIL = 3;

    /** 客户端 -> 服务端：打开目标（TCP/UDP、目标地址、传输层提示） */
    public static final byte TYPE_OPEN = 10;

    /** 服务端 -> 客户端：目标打开成功（分配的本地端口、会话参数） */
    public static final byte TYPE_OPEN_OK = 11;

    /** 服务端 -> 客户端：目标打开失败 */
    public static final byte TYPE_OPEN_FAIL = 12;

    /** 双向：数据分片（MC 原始字节流 / UDP 包） */
    public static final byte TYPE_DATA = 20;

    /** 双向：数据分片结束标记（流式传输结束） */
    public static final byte TYPE_DATA_END = 21;

    /** 客户端 -> 服务端：心跳探测（含 RTT 测量时间戳、传输层类型） */
    public static final byte TYPE_PING = 30;

    /** 服务端 -> 客户端：心跳应答（回显时间戳、链路质量指标、路径评分） */
    public static final byte TYPE_PONG = 31;

    /** 双向：优雅关闭会话 */
    public static final byte TYPE_CLOSE = 40;

    /** 服务端 -> 客户端：推送配置更新（压缩字典、路由规则、带宽限制） */
    public static final byte TYPE_CONFIG_UPDATE = 50;

    /** 客户端 -> 服务端：UDP 绑定请求（NAT 穿透、广播转发） */
    public static final byte TYPE_UDP_BIND = 60;

    /** 服务端 -> 客户端：UDP 绑定响应（分配的公网端口） */
    public static final byte TYPE_UDP_BIND_OK = 61;

    /** 双向：UDP 数据包转发 */
    public static final byte TYPE_UDP_DATA = 62;

    // 多传输层扩展帧类型
    /** 传输层探测 */
    public static final byte TYPE_TRANSPORT_PROBE = 70;

    /** 传输层切换指令 */
    public static final byte TYPE_TRANSPORT_SWITCH = 71;

    /** 路径质量上报 */
    public static final byte TYPE_PATH_QUALITY = 72;

    /**
     * 客户端 -> 服务端：副传输层（KCP/QUIC）附着到已有会话。
     * payload: [8B sessionId][1B transportType][2B tokenLen][token]
     * 与 Go 端 mcpx.TransportAttachPayload 字节布局严格一致。
     * 本版本服务端仅实现 TCP，会回 ATTACH_OK(status=1) 明确拒绝。
     */
    public static final byte TYPE_TRANSPORT_ATTACH = 73;

    /** 服务端 -> 客户端：副传输层附着响应，payload: [1B status] 0=ok 1=denied */
    public static final byte TYPE_TRANSPORT_ATTACH_OK = 74;

    private RelayProtocol() {}
}