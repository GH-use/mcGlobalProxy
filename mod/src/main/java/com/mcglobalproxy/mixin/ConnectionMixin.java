package com.mcglobalproxy.mixin;

// ============================================================
// Connection Mixin —— 全模组的核心注入点
// ------------------------------------------------------------
// 注入目标：net.minecraft.network.Connection（Forge 1.20.1，Mojang 官方映射）
//
// 三个注入点，覆盖全部网络流量：
//   1. configureSerialization(ChannelPipeline, PacketFlow)  [静态方法]
//      —— 由 Bootstrap 的 ChannelInitializer.initChannel 调用，此时
//         pipeline 与 channel 都已经创建，且 TCP connect 还没有发起。
//         这是唯一能「干净地改 pipeline」的时机。
//         注意：不要注入 connect() HEAD —— 那里 connection.channel 必为 null
//         （channel 正是 connect 内部由 initChannel 赋值的），代理永远不会安装。
//
//   2. sendPacket(Packet, PacketSendListener)
//      —— 所有出站包的最终汇聚点（send/sendImmediate/排队冲刷
//         全部经由这里写入 channel）。HEAD 处捕获，100% 无遗漏。
//        1.20.1 中该方法就是 2 参数；3 参数 boolean flush 重载是 1.20.2 才引入的。
//
//   3. channelRead0(ChannelHandlerContext, Packet)
//      —— 所有入站包解码完成后的唯一入口（含 bundle 包）。
//         HEAD 处捕获，100% 无遗漏。
// ============================================================

import com.mcglobalproxy.capture.PacketCapture;
import com.mcglobalproxy.proxy.ProxyPipelineInstaller;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPipeline;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Connection.class)
public abstract class ConnectionMixin {

    // ============================================================
    // 注入点 1：pipeline 装配阶段安装代理
    // 方法签名（Mojang 官方映射 1.20.1）：
    //   public static void configureSerialization(ChannelPipeline, PacketFlow)
    //
    // 选择这个时机的理由：
    //   - 它在 Bootstrap.handler(ChannelInitializer) 的 initChannel 里被调用；
    //   - 此时 pipeline 已存在、channel 已绑定、connect 尚未发起；
    //   - 只有 CLIENTBOUND（客户端收包方向）才需要安装代理，服务端方向跳过。
    //
    // 为什么不用 ThreadLocal 传 target：
    //   initChannel 由 Netty 在 event loop 线程执行，而 connect() 在调用方线程执行，
    //   ThreadLocal 跨线程读到的必然是 null，方案会静默失效。
    //   真实目标地址由 Socks5ConnectHandler.connect(remoteAddress) 直接拿到，无需传递。
    // ============================================================
    @Inject(
            method = "configureSerialization(Lio/netty/channel/ChannelPipeline;Lnet/minecraft/network/protocol/PacketFlow;)V",
            at = @At("RETURN")
    )
    private static void mcproxy$onConfigureSerialization(ChannelPipeline pipeline, PacketFlow flow, CallbackInfo ci) {
        if (flow != PacketFlow.CLIENTBOUND) {
            return; // 只处理客户端连接
        }
        // 防御性判断：本地通道（单人游戏）不装配代理
        try {
            if (pipeline.channel() instanceof io.netty.channel.local.LocalChannel) {
                return;
            }
        } catch (Throwable ignored) {
        }
        try {
            ProxyPipelineInstaller.install(pipeline);
        } catch (Throwable t) {
            // 代理安装失败绝不崩溃游戏：降级为直连并记录错误
            System.err.println("[MC 全局代理] 代理安装失败，本次连接将直连：" + t);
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
