package com.mcglobalproxy.proxy;

import java.util.EnumSet;

/**
 * MCPX 协议 v2 —— 重新设计的低延迟、低带宽、支持压缩与多传输层的中继协议
 *
 * 帧格式 v2（Big-Endian，帧头 11-12 字节，支持扩展）：
 *   +--------+--------+--------+----------------+--------+------------+
 *   | magic  | ver    | type   | payloadLen(4B) | flags  | payload    |
 *   | 4 字节 | 1 字节 | 1 字节 | 4 字节         | 1 字节 | 0~1MiB    |
 *   +--------+--------+--------+----------------+--------+------------+
 *   magic = 0x4D 0x43 0x50 0x58（ASCII "MCPX"）
 *   ver = 2
 *   flags: bit0=压缩(zstd), bit1=优先级, bit2=UDP帧, bit3=差分编码, bit4=分片, bit5=加密
 */
public final class RelayFrame {

    /** 帧类型（见 RelayProtocol.TYPE_* 常量） */
    public final byte type;

    /** 帧标志位（组合 FrameFlag） */
    public final byte flags;

    /** 帧载荷（可为 null 或空数组） */
    public final byte[] payload;

    /** 序列号（用于差分编码、乱序检测、大帧分片重组） */
    public final int sequenceId;

    public RelayFrame(byte type) {
        this(type, (byte) 0, null, 0);
    }

    public RelayFrame(byte type, byte[] payload) {
        this(type, (byte) 0, payload, 0);
    }

    public RelayFrame(byte type, byte flags, byte[] payload) {
        this(type, flags, payload, 0);
    }

    public RelayFrame(byte type, byte flags, byte[] payload, int sequenceId) {
        this.type = type;
        this.flags = flags;
        this.payload = payload == null ? new byte[0] : payload;
        this.sequenceId = sequenceId;
    }

    /** 是否启用了压缩 */
    public boolean isCompressed() {
        return (flags & RelayProtocol.FrameFlag.COMPRESSED.mask()) != 0;
    }

    /** 是否为高优先级 */
    public boolean isHighPriority() {
        return (flags & RelayProtocol.FrameFlag.HIGH_PRIORITY.mask()) != 0;
    }

    /** 是否为 UDP 帧 */
    public boolean isUdpFrame() {
        return (flags & RelayProtocol.FrameFlag.UDP_FRAME.mask()) != 0;
    }

    /** 是否为差分编码 */
    public boolean isDeltaEncoded() {
        return (flags & RelayProtocol.FrameFlag.DELTA_ENCODED.mask()) != 0;
    }

    /** 是否为分片帧 */
    public boolean isFragmented() {
        return (flags & RelayProtocol.FrameFlag.FRAGMENTED.mask()) != 0;
    }

    /** 是否为传输层切换指示 */
    public boolean isTransportSwitch() {
        return (flags & RelayProtocol.FrameFlag.TRANSPORT_SWITCH.mask()) != 0;
    }

    /** 是否启用多路径 */
    public boolean isMultiPath() {
        return (flags & RelayProtocol.FrameFlag.MULTI_PATH.mask()) != 0;
    }

    /** 便捷构造：把字符串作为 payload（用于错误信息等） */
    public static RelayFrame text(byte type, String text) {
        return new RelayFrame(type, text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** 便捷构造：高优先级控制帧 */
    public static RelayFrame control(byte type, byte[] payload) {
        return new RelayFrame(type, RelayProtocol.FrameFlag.HIGH_PRIORITY.mask(), payload);
    }

    /** 便捷读取：把 payload 按 UTF-8 还原为字符串 */
    public String payloadAsText() {
        return new String(payload, java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return "RelayFrame{type=" + type + ", flags=" + Integer.toHexString(flags & 0xFF) +
                ", seq=" + sequenceId + ", len=" + payload.length + "}";
    }
}