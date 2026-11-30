package com.mcglobalproxy.gui;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.screens.MainMenuScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

/**
 * Forge 客户端 GUI 事件订阅器。
 * 在主菜单添加“代理设置”按钮，点击后打开 {@link ProxyConfigScreen}。
 */
@Mod.EventBusSubscriber(modid = "mcglobalproxy", bus = Mod.EventBusSubscriber.Bus.FORGE)
public class ClientGuiEvents {

    @SubscribeEvent
    public static void onInitGuiMainMenu(GuiScreenEvent.InitGuiEvent.Post event) {
        if (!(event.getScreen() instanceof MainMenuScreen)) {
            return;
        }

        ProxyConfig config = ProxyConfig.get();

        // 在主菜单按钮列表中添加“代理设置”按钮
        int buttonWidth = 98;
        int buttonHeight = 20;
        int left = event.getScreen().width / 2 - 154 + 50; // 右侧按钮列
        int top = event.getScreen().height / 4 + 48 + 6 * 24 + 6; // 最后一行按钮下方

        Screen screen = event.getScreen();

        event.addButton(new net.minecraft.client.gui.components.Button(
                left, top, buttonWidth, buttonHeight,
                net.minecraft.network.chat.Component.literal("代理设置"),
                btn -> screen.minecraft.setScreen(new ProxyConfigScreen(screen))));
    }
}
