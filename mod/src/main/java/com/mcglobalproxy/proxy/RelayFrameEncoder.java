package com.mcglobalproxy.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;

/**
 * MCPX v2 帧编码器
 * 帧格式：magic(4) + version(1) + type(1) + payloadLen(4) + flags(1) + sequenceId(4, 可选) + payload
 * 当 flags 中包含 FRAGMENTED 或 DELTA_ENCODED 时，强制包含 sequenceId（共 12 字节基础头）
 */
public class RelayFrameEncoder extends MessageToByteEncoder<RelayFrame> {

    @Override
    protected void encode(ChannelHandlerContext ctx, RelayFrame frame, ByteBuf out) {
        // 预计算是否需要 sequenceId
        boolean needSeq = frame.isFragmented() || frame.isDeltaEncoded();

        int headerLen = RelayProtocol.BASE_HEADER_LENGTH + 1; // 11 字节（含 flags）
        if (needSeq) headerLen += 4; // +4 字节 sequenceId = 15 字节

        // 预留头部空间
        int writerIndex = out.writerIndex();
        out.writerIndex(writerIndex + headerLen);

        // 写入 payload（先写，后回填头部长度）
        if (frame.payload.length > 0) {
            out.writeBytes(frame.payload);
        }

        // 回填头部
        out.setInt(writerIndex, RelayProtocol.MAGIC);          // magic
        out.setByte(writerIndex + 4, RelayProtocol.VERSION);   // version
        out.setByte(writerIndex + 5, frame.type);              // type
        out.setInt(writerIndex + 6, frame.payload.length);     // payloadLen
        out.setByte(writerIndex + 10, frame.flags);            // flags

        if (needSeq) {
            out.setInt(writerIndex + 11, frame.sequenceId);    // sequenceId
        }

        // 注意：不做 flush，由上层统一 flush 以降低延迟
    }
}