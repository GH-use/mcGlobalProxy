package com.mcglobalproxy.gui;

// ============================================================
// GUI 入口 —— 往「多人游戏」界面注入代理设置按钮
// ------------------------------------------------------------
// 设计选择：
//   原实现用 MultiplayerScreenMixin 想往多人游戏界面加按钮，但该 Mixin 类
//   根本不存在（mixins.json 里却声明了它，且 required:true），
//   导致客户端启动期直接崩溃。
//
//   这里改用 Forge 官方事件 ScreenEvent.Init.Post，完全不依赖 Mixin 与
//   版本映射，零崩溃风险：
//     - Init.Post 在屏幕每次初始化（含窗口缩放重建）时触发
//     - 向 widget 列表追加一个按钮即可，不触碰原屏幕逻辑
// ============================================================

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ScreenEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod.EventBusSubscriber(modid = "mcglobalproxy", value = Dist.CLIENT)
public final class ClientGuiEvents {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理/GUI入口");

    /** 按钮尺寸 */
    private static final int BTN_W = 100;
    private static final int BTN_H = 20;

    private ClientGuiEvents() {
    }

    /**
     * 屏幕初始化完成后追加「代理设置」按钮。
     * 只在多人游戏列表界面（JoinMultiplayerScreen）显示。
     */
    @SubscribeEvent
    public static void onScreenInit(ScreenEvent.Init.Post event) {
        if (!(event.getScreen() instanceof JoinMultiplayerScreen screen)) {
            return;
        }
        try {
            ProxyConfig config = ProxyConfig.get();
            // 按钮文案直接反映当前开关状态，玩家不进设置页也能看到代理是否生效
            String label = config.globalEnabled ? "代理设置 [已开启]" : "代理设置 [已关闭]";

            int x = 6;
            int y = screen.height - BTN_H - 6;

            Button btn = Button.builder(
                            Component.literal(label),
                            b -> screen.getMinecraft().setScreen(new ProxyConfigScreen(screen)))
                    .pos(x, y)
                    .size(BTN_W, BTN_H)
                    .build();

            event.addListener(btn);
            LOGGER.debug("已在多人游戏界面注入代理设置按钮（开关={}）", config.globalEnabled);
        } catch (Throwable t) {
            // 注入失败绝不影响原界面
            LOGGER.warn("注入代理设置按钮失败：{}", t.toString());
        }
    }
}
