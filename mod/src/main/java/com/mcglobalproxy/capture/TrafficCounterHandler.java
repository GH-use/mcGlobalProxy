package com.mcglobalproxy.capture;

// ============================================================
// 原始字节流量统计处理器（Netty 双向处理器）
// ------------------------------------------------------------
// 位置：插在 Minecraft 网络管道的最前端（socket 直接上游），
//       因此可以看到经过/未经过 MC 编解码器的所有原始字节。
//
// 作用：
//   - 统计链路上真实的字节收发量（含 MC 协议帧头、加密、压缩开销）
//   - 完全透传数据，不做任何修改，保证零额外延迟
// ============================================================

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;

public class TrafficCounterHandler extends ChannelDuplexHandler {

    /** 本处理器在 pipeline 中的名称 */
    public static final String NAME = "mcproxy_traffic_counter";

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        // 入站字节统计：只统计 ByteBuf 及其包装类型（压缩后的解码输入等）
        int size = sizeOf(msg);
        if (size > 0) {
            PacketCapture.INBOUND_BYTES.addAndGet(size);
        }
        // 必须透传给后续处理器（MC 的 splitter/decoder）
        super.channelRead(ctx, msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, io.netty.channel.ChannelPromise promise) throws Exception {
        // 出站字节统计：MC 编码器输出的最终字节
        int size = sizeOf(msg);
        if (size > 0) {
            PacketCapture.OUTBOUND_BYTES.addAndGet(size);
        }
        // 必须透传给后续处理器（socket）
        super.write(ctx, msg, promise);
    }

    /** 估算一个 Netty 消息的字节大小（ByteBuf / ByteBufHolder），其他类型返回 0 */
    private static int sizeOf(Object msg) {
        if (msg instanceof ByteBuf buf) {
            return buf.readableBytes();
        }
        if (msg instanceof ByteBufHolder holder) {
            return holder.content().readableBytes();
        }
        return 0;
    }
}
