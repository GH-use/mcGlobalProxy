package com.mcglobalproxy.gui;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * MC 全局网络代理模组 v2.1 —— 设置 GUI（多人游戏菜单可调出）。
 * 适配 Minecraft 1.20.1 API
 */
public class ProxyConfigScreen extends Screen {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC 全局代理/GUI");

    private final Screen parent;

    // --- 全局开关 ---
    private Checkbox globalEnabledCheck;

    // --- SOCKS5 设置 ---
    private EditBox socksHostEdit;
    private EditBox socksPortEdit;
    private EditBox socksUsernameEdit;
    private EditBox socksPasswordEdit;

    // --- 中继设置 ---
    private EditBox relayTokenEdit;
    private EditBox chunkSizeEdit;
    private EditBox heartbeatEdit;

    // --- 高级特性 ---
    private Checkbox compressionCheck;
    private Checkbox udpCheck;
    private Checkbox multiPathCheck;
    private Checkbox lowBandwidthCheck;

    private Button saveButton;
    private Button doneButton;
    private Button serverBypassButton;

    public ProxyConfigScreen(Screen parent) {
        super(Component.literal("MC 全局网络代理 —— 设置"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        ProxyConfig config = ProxyConfig.get();

        int cx = this.width / 2 - 150;
        int cy = 60;
        int cw = 300;
        int ch = 20;

        // --- 全局开关 ---
        final Checkbox[] check = new Checkbox[1];
        check[0] = new Checkbox(cx, cy, cw, ch,
                Component.literal(config.globalEnabled ? "全局代理：已开启" : "全局代理：已关闭"),
                config.globalEnabled) {
            @Override
            public void onPress() {
                super.onPress(); // 必须调用：由父类翻转 Checkbox.selected，否则状态永不改变
                config.globalEnabled = !config.globalEnabled;
                this.setMessage(Component.literal(config.globalEnabled ? "全局代理：已开启" : "全局代理：已关闭"));
                LOGGER.info("全局代理开关切换：{}", config.globalEnabled ? "开启" : "关闭");
            }
        };
        this.globalEnabledCheck = check[0];
        this.addRenderableWidget(this.globalEnabledCheck);
        cy += 30;

        // --- SOCKS5 设置 ---
        this.socksHostEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("SOCKS5 代理地址 (默认 127.0.0.1)"));
        this.socksHostEdit.setValue(config.socksHost.isEmpty() ? "127.0.0.1" : config.socksHost);
        this.socksHostEdit.setMaxLength(255);
        this.addRenderableWidget(this.socksHostEdit);
        cy += 26;

        this.socksPortEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("SOCKS5 代理端口 (默认 7890)"));
        this.socksPortEdit.setValue(config.socksPort > 0 ? String.valueOf(config.socksPort) : "7890");
        this.socksPortEdit.setMaxLength(6);
        this.addRenderableWidget(this.socksPortEdit);
        cy += 26;

        this.socksUsernameEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("SOCKS5 用户名（可选）"));
        this.socksUsernameEdit.setValue(config.socksUsername);
        this.socksUsernameEdit.setMaxLength(128);
        this.addRenderableWidget(this.socksUsernameEdit);
        cy += 26;

        this.socksPasswordEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("SOCKS5 密码（可选）"));
        this.socksPasswordEdit.setValue(config.socksPassword);
        this.socksPasswordEdit.setMaxLength(128);
        this.addRenderableWidget(this.socksPasswordEdit);
        cy += 32;

        // --- 中继设置 ---
        this.relayTokenEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("中继鉴权令牌 (必填，需与服务端一致)"));
        this.relayTokenEdit.setValue(config.relayAuthToken);
        this.relayTokenEdit.setMaxLength(256);
        this.addRenderableWidget(this.relayTokenEdit);
        cy += 26;

        this.chunkSizeEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("分片大小（字节，默认 32768，握手协商取最小值）"));
        this.chunkSizeEdit.setValue(String.valueOf(config.chunkSizeBytes));
        this.chunkSizeEdit.setMaxLength(10);
        this.addRenderableWidget(this.chunkSizeEdit);
        cy += 26;

        this.heartbeatEdit = new EditBox(this.font, cx, cy, cw, 20,
                Component.literal("心跳间隔（秒，默认 15，自适应调整）"));
        this.heartbeatEdit.setValue(String.valueOf(config.heartbeatIntervalSeconds));
        this.heartbeatEdit.setMaxLength(5);
        this.addRenderableWidget(this.heartbeatEdit);
        cy += 26;

        // --- 高级特性 ---
        final Checkbox[] compressCheck = new Checkbox[1];
        compressCheck[0] = new Checkbox(cx, cy, cw, ch,
                Component.literal("zstd 压缩（默认开启，阈值 256B，最大压缩率）"),
                config.compressionEnabled) {
            @Override
            public void onPress() {
                super.onPress();
                config.compressionEnabled = !config.compressionEnabled;
                this.setMessage(Component.literal(config.compressionEnabled ? "zstd 压缩：开启" : "zstd 压缩：关闭"));
            }
        };
        this.compressionCheck = compressCheck[0];
        this.addRenderableWidget(this.compressionCheck);
        cy += 24;

        final Checkbox[] udpCheck = new Checkbox[1];
        udpCheck[0] = new Checkbox(cx, cy, cw, ch,
                Component.literal("UDP 转发（语音、广播包、NAT 穿透）"),
                config.udpEnabled) {
            @Override
            public void onPress() {
                super.onPress();
                config.udpEnabled = !config.udpEnabled;
                this.setMessage(Component.literal(config.udpEnabled ? "UDP 转发：开启" : "UDP 转发：关闭"));
            }
        };
        this.udpCheck = udpCheck[0];
        this.addRenderableWidget(this.udpCheck);
        cy += 24;

        final Checkbox[] multiPathCheck = new Checkbox[1];
        multiPathCheck[0] = new Checkbox(cx, cy, cw, ch,
                Component.literal("多路径并发（TCP/KCP/QUIC 同时运行，自动 RTT 切换）"),
                config.multiPathEnabled) {
            @Override
            public void onPress() {
                super.onPress();
                config.multiPathEnabled = !config.multiPathEnabled;
                this.setMessage(Component.literal(config.multiPathEnabled ? "多路径并发：开启" : "多路径并发：关闭"));
            }
        };
        this.multiPathCheck = multiPathCheck[0];
        this.addRenderableWidget(this.multiPathCheck);
        cy += 24;

        final Checkbox[] lowBandwidthCheck = new Checkbox[1];
        lowBandwidthCheck[0] = new Checkbox(cx, cy, cw, ch,
                Component.literal("低带宽模式（减少心跳、强制差分编码、选择性丢包）"),
                config.lowBandwidthMode) {
            @Override
            public void onPress() {
                super.onPress();
                config.lowBandwidthMode = !config.lowBandwidthMode;
                this.setMessage(Component.literal(config.lowBandwidthMode ? "低带宽模式：开启" : "低带宽模式：关闭"));
            }
        };
        this.lowBandwidthCheck = lowBandwidthCheck[0];
        this.addRenderableWidget(this.lowBandwidthCheck);
        cy += 32;

        // --- 逐服务器绕过管理按钮 ---
        this.serverBypassButton = Button.builder(
                Component.literal("逐服务器绕过代理管理..."),
                btn -> this.minecraft.setScreen(new ServerBypassScreen(this))
        )
                .pos(cx, cy)
                .size(cw, 20)
                .build();
        this.addRenderableWidget(this.serverBypassButton);
        cy += 28;

        // --- 保存按钮 ---
        this.saveButton = Button.builder(
                Component.literal("保存设置"),
                btn -> onSave()
        )
                .pos(cx, cy)
                .size(cw / 2 - 5, 20)
                .build();
        this.addRenderableWidget(this.saveButton);

        // --- 完成按钮 ---
        this.doneButton = Button.builder(
                Component.literal("完成"),
                btn -> onDone()
        )
                .pos(cx + cw / 2 + 5, cy)
                .size(cw / 2 - 5, 20)
                .build();
        this.addRenderableWidget(this.doneButton);

        updateGlobalEnabledLabel();
    }

    private void updateGlobalEnabledLabel() {
        ProxyConfig config = ProxyConfig.get();
        this.globalEnabledCheck.setMessage(Component.literal(
                config.globalEnabled ? "全局代理：已开启" : "全局代理：已关闭"));
        LOGGER.info("全局代理开关：{}", config.globalEnabled ? "开启" : "关闭");
    }

    private void onSave() {
        ProxyConfig config = ProxyConfig.get();

        config.globalEnabled = this.globalEnabledCheck.selected();
        config.socksHost = this.socksHostEdit.getValue().trim();
        try {
            config.socksPort = Integer.parseInt(this.socksPortEdit.getValue().trim());
        } catch (NumberFormatException e) {
            config.socksPort = 7890;
        }
        config.socksUsername = this.socksUsernameEdit.getValue().trim();
        config.socksPassword = this.socksPasswordEdit.getValue().trim();

        config.relayAuthToken = this.relayTokenEdit.getValue().trim();
        try {
            config.chunkSizeBytes = Integer.parseInt(this.chunkSizeEdit.getValue().trim());
        } catch (NumberFormatException e) {
            config.chunkSizeBytes = 32768;
        }
        try {
            config.heartbeatIntervalSeconds = Integer.parseInt(this.heartbeatEdit.getValue().trim());
        } catch (NumberFormatException e) {
            config.heartbeatIntervalSeconds = 15;
        }

        config.compressionEnabled = this.compressionCheck.selected();
        config.udpEnabled = this.udpCheck.selected();
        config.multiPathEnabled = this.multiPathCheck.selected();
        config.lowBandwidthMode = this.lowBandwidthCheck.selected();

        config.sanitize();
        config.save();

        LOGGER.info("代理配置已保存：socks={}:{} globalEnabled={} tokenLen={} chunk={} hb={} comp={} udp={} mp={} lb={}",
                config.socksHost, config.socksPort, config.globalEnabled,
                config.relayAuthToken.length(), config.chunkSizeBytes, config.heartbeatIntervalSeconds,
                config.compressionEnabled, config.udpEnabled, config.multiPathEnabled, config.lowBandwidthMode);

        this.onDone();
    }

    private void onDone() {
        if (this.parent != null) {
            this.minecraft.setScreen(this.parent);
        } else {
            this.minecraft.setScreen(null);
        }
    }

    @Override
    public void render(GuiGraphics pPoseStack, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(pPoseStack);

        int textWidth = this.font.width(this.title);
        int drawX = this.width / 2 - textWidth / 2;
        pPoseStack.drawString(this.font, this.title, drawX, 15, 0xFFFFFF);

        ProxyConfig config = ProxyConfig.get();
        String statusText = config.globalEnabled
                ? "§a 全局代理：开启（所有服务器连接均走 SOCKS5 -> 中转服务器，除单独绕过）"
                : "§c 全局代理：关闭（仅做捕获统计，不代理任何连接）";
        textWidth = this.font.width(statusText);
        drawX = this.width / 2 - textWidth / 2;
        pPoseStack.drawString(this.font, statusText, drawX, 42, 0xFFFFFF);

        String hintText = "§7 架构：MC → SOCKS5(v2rayN/clash) → mcproxy-relay → 真实 MC 服务器";
        textWidth = this.font.width(hintText);
        drawX = this.width / 2 - textWidth / 2;
        pPoseStack.drawString(this.font, hintText, drawX, this.height - 25, 0xAAAAAA);

        String hintText2 = "§7 高级特性由 MCPX v2.1 握手自动协商（压缩/UDP/低带宽可用，KCP/QUIC 需服务端支持）";
        textWidth = this.font.width(hintText2);
        drawX = this.width / 2 - textWidth / 2;
        pPoseStack.drawString(this.font, hintText2, drawX, this.height - 12, 0xAAAAAA);

        // 关键：必须调用 super.render，否则所有子控件（输入框/复选框/按钮）都不会渲染，
        // 界面只剩背景和标题文字 —— 这就是「打开设置白屏」的根因。
        super.render(pPoseStack, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
