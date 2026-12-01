package com.mcglobalproxy.mixin;

// ============================================================
// Connection Mixin —— 全模组的核心注入点
// ------------------------------------------------------------
// 注入目标：net.minecraft.network.Connection（Forge 1.20.1，Mojang 官方映射）
//
// 三个注入点，覆盖全部网络流量：
//   1. connect(InetSocketAddress, boolean, Connection)  [静态方法]
//      —— MC 客户端连接真实服务器的唯一 TCP 入口。
//         在 HEAD 处（连接尚未发起）把代理处理器装入 pipeline，
//         实现「全局代理」：所有对外连接一律改道。
//         单人游戏/局域网走 connectLocal，不经过本方法，绝不误代理。
//
//   2. sendPacket(Packet, PacketSendListener)
//      —— 所有出站包的最终汇聚点（send/sendImmediate/排队冲刷
//         全部经由这里写入 channel）。HEAD 处捕获，100% 无遗漏。
//
//   3. channelRead0(ChannelHandlerContext, Packet)
//      —— 所有入站包解码完成后的唯一入口（含 bundle 包）。
//         HEAD 处捕获，100% 无遗漏。
// ============================================================

import com.mcglobalproxy.capture.PacketCapture;
import com.mcglobalproxy.proxy.ProxyPipelineInstaller;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.net.InetSocketAddress;

@Mixin(Connection.class)
public abstract class ConnectionMixin {

    // ============================================================
    // 注入点 1：连接发起前安装代理
    // 方法签名（Mojang 官方映射 1.20.1）：
    //   public static ChannelFuture connect(InetSocketAddress, boolean, Connection)
    // 在 HEAD 处 channel 尚未 connect，pipeline 可以自由修改。
    // ============================================================
    @Inject(
            method = "connect(Ljava/net/InetSocketAddress;ZLnet/minecraft/network/Connection;)Lio/netty/channel/ChannelFuture;",
            at = @At("HEAD")
    )
    private static void mcproxy$beforeConnect(InetSocketAddress address, boolean useEpoll,
                                               Connection connection,
                                               CallbackInfoReturnable<ChannelFuture> cir) {
        try {
            // 通过反射获取私有的 channel 字段
            java.lang.reflect.Field channelField = net.minecraft.network.Connection.class.getDeclaredField("channel");
            channelField.setAccessible(true);
            Channel channel = (Channel) channelField.get(connection);
            if (channel != null) {
                ProxyPipelineInstaller.install(channel, address);
            }
        } catch (Exception e) {
            // 代理安装失败绝不崩溃游戏：降级为直连并记录错误
            System.err.println("[MC 全局代理] 代理安装失败，本次连接将直连：" + e);
        }
    }

    // ============================================================
    // 注入点 2：捕获全部出站数据包
    // 方法签名：private void sendPacket(Packet, PacketSendListener)
    // MC 的 send / sendImmediate / 排队冲刷最终都会调用本方法。
    // ============================================================
    @Inject(
            method = "sendPacket(Lnet/minecraft/network/protocol/Packet;Lnet/minecraft/network/PacketSendListener;)V",
            at = @At("HEAD")
    )
    private void mcproxy$onSendPacket(Packet<?> packet, PacketSendListener listener, CallbackInfo ci) {
        PacketCapture.onOutbound(packet);
    }

    // ============================================================
    // 注入点 3：捕获全部入站数据包
    // 方法签名：protected void channelRead0(ChannelHandlerContext, Packet)
    // 这是 SimpleChannelInboundHandler<Packet> 的重写（非桥接方法）。
    // ============================================================
    @Inject(
            method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lnet/minecraft/network/protocol/Packet;)V",
            at = @At("HEAD")
    )
    private void mcproxy$onChannelRead0(ChannelHandlerContext ctx, Packet<?> packet, CallbackInfo ci) {
        PacketCapture.onInbound(packet);
    }
}
