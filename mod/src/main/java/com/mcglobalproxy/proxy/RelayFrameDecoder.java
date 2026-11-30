package com.mcglobalproxy.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.ByteToMessageDecoder;

import java.util.List;

/**
 * MCPX v2 帧解码器
 * 支持扩展帧头（flags + 可选 sequenceId）
 * 异常保护：magic 错误、版本不匹配、长度超限（>1MiB）立即断链
 */
public class RelayFrameDecoder extends ByteToMessageDecoder {

    private static final int MIN_HEADER_LENGTH = RelayProtocol.EXT_HEADER_LENGTH; // 11 字节

    @Override
    protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
        // 步骤 1：等待最小帧头（11 字节：magic+ver+type+len+flags）
        if (in.readableBytes() < MIN_HEADER_LENGTH) {
            return;
        }

        in.markReaderIndex();

        // 步骤 2：校验魔数
        int magic = in.readInt();
        if (magic != RelayProtocol.MAGIC) {
            ctx.close();
            return;
        }

        // 步骤 3：读取版本
        byte version = in.readByte();
        if (version != RelayProtocol.VERSION) {
            ctx.close();
            return;
        }

        // 步骤 4：读取类型与 payload 长度
        byte type = in.readByte();
        int payloadLen = in.readInt();

        // 步骤 5：读取 flags
        byte flags = in.readByte();

        // 步骤 6：判断是否有 sequenceId（FRAGMENTED 或 DELTA_ENCODED）
        boolean needSeq = (flags & RelayProtocol.FrameFlag.FRAGMENTED.mask()) != 0 ||
                          (flags & RelayProtocol.FrameFlag.DELTA_ENCODED.mask()) != 0;

        int sequenceId = 0;
        if (needSeq) {
            if (in.readableBytes() < 4) {
                in.resetReaderIndex();
                return;
            }
            sequenceId = in.readInt();
        }

        // 步骤 7：校验 payload 长度
        if (payloadLen < 0 || payloadLen > RelayProtocol.MAX_PAYLOAD) {
            ctx.close();
            return;
        }

        // 步骤 8：等待完整 payload
        if (in.readableBytes() < payloadLen) {
            in.resetReaderIndex();
            return;
        }

        // 步骤 9：切出 payload，构造帧对象
        byte[] payload = new byte[payloadLen];
        in.readBytes(payload);
        out.add(new RelayFrame(type, flags, payload, sequenceId));
    }
}