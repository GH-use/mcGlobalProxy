package com.mcglobalproxy.mixin;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.screens.multiplayer.MultiplayerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * MultiplayerScreen Mixin —— 在多人游戏菜单标题栏添加"代理设置"按钮。
 * 点击后打开主设置界面（已含逐服务器绕过管理入口）。
 */
@Mixin(MultiplayerScreen.class)
public abstract class MultiplayerScreenMixin {

    @Inject(method = "init", at = @At("TAIL"))
    private void mcproxy$onInit(CallbackInfo ci) {
        MultiplayerScreen screen = (MultiplayerScreen) (Object) this;
        // 添加按钮：位置在标题下方左侧
        int buttonWidth = 98;
        int buttonHeight = 20;
        int left = screen.width / 2 - 154; // 左侧列表左边缘对齐
        int top = 28; // 标题下方

        screen.addRenderableWidget(new net.minecraft.client.gui.components.Button(
                left, top, buttonWidth, buttonHeight,
                net.minecraft.network.chat.Component.literal("代理设置"),
                btn -> screen.minecraft.setScreen(
                        new com.mcglobalproxy.gui.ProxyConfigScreen(screen))));
    }
}