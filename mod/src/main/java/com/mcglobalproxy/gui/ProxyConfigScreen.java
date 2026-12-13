package com.mcglobalproxy.gui;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MC 全局网络代理模组 —— 设置 GUI（多人游戏菜单可调出）。
 * 适配 Minecraft 1.20.1 API
 *
 * 布局约束（重要）：
 *   本界面在最小 GUI 缩放下的逻辑高度只有 240px（854x480 窗口 @ scale 2）。
 *   所有控件必须在 ~222px 内放完，否则底部按钮会被裁掉、点不到。
 *   因此采用「双列 + 标签压在输入框上方 10px」的紧凑排布，行距 26px。
 *
 * 坐标约定：init() 计算出的各行 y 值同时存进字段，render() 直接复用，
 * 避免两处各写一套常量后慢慢漂移（旧版就是这样错位的）。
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

    // --- 中转设置 ---
    private EditBox relayHostEdit;
    private EditBox relayPortEdit;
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

    // --- 布局常量（init 时算出，render 复用） ---
    private int leftX;
    private int rightX;
    private int colW;
    private int row1Y;
    private int row2Y;
    private int row3Y;
    private int row4Y;
    private int checkRow1Y;
    private int checkRow2Y;

    public ProxyConfigScreen(Screen parent) {
        super(Component.literal("MC 全局网络代理 —— 设置"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        ProxyConfig config = ProxyConfig.get();

        this.leftX = this.width / 2 - 170;
        this.rightX = this.width / 2 + 5;
        int fullW = 340;
        this.colW = 165;

        int y = 24;

        // --- 全局开关（整行） ---
        this.globalEnabledCheck = new Checkbox(this.leftX, y, fullW, 20,
                Component.literal(config.globalEnabled ? "全局代理：已开启" : "全局代理：已关闭"),
                config.globalEnabled) {
            @Override
            public void onPress() {
                // 父类 onPress() 会翻转本控件的 selected，必须先调它，
                // 再读 this.selected() 回写配置。旧版用 !config.globalEnabled
                // 手工取反，与控件状态是两条独立的事实来源，必然分叉。
                super.onPress();
                config.globalEnabled = this.selected();
                this.setMessage(Component.literal(
                        config.globalEnabled ? "全局代理：已开启" : "全局代理：已关闭"));
            }
        };
        this.addRenderableWidget(this.globalEnabledCheck);

        // --- 第 1 行：SOCKS5 地址 / 端口 ---
        this.row1Y = y + 28;
        this.socksHostEdit = new EditBox(this.font, this.leftX, this.row1Y + 10, this.colW, 18,
                Component.literal("SOCKS5 代理地址"));
        this.socksHostEdit.setValue(config.socksHost == null ? "" : config.socksHost);
        this.socksHostEdit.setMaxLength(255);
        this.addRenderableWidget(this.socksHostEdit);

        this.socksPortEdit = new EditBox(this.font, this.rightX, this.row1Y + 10, this.colW, 18,
                Component.literal("SOCKS5 代理端口"));
        this.socksPortEdit.setValue(config.socksPort > 0 ? String.valueOf(config.socksPort) : "7890");
        this.socksPortEdit.setMaxLength(6);
        this.addRenderableWidget(this.socksPortEdit);

        // --- 第 2 行：SOCKS5 认证 ---
        this.row2Y = this.row1Y + 26;
        this.socksUsernameEdit = new EditBox(this.font, this.leftX, this.row2Y + 10, this.colW, 18,
                Component.literal("SOCKS5 用户名"));
        this.socksUsernameEdit.setValue(config.socksUsername == null ? "" : config.socksUsername);
        this.socksUsernameEdit.setMaxLength(128);
        this.addRenderableWidget(this.socksUsernameEdit);

        this.socksPasswordEdit = new EditBox(this.font, this.rightX, this.row2Y + 10, this.colW, 18,
                Component.literal("SOCKS5 密码"));
        this.socksPasswordEdit.setValue(config.socksPassword == null ? "" : config.socksPassword);
        this.socksPasswordEdit.setMaxLength(128);
        this.addRenderableWidget(this.socksPasswordEdit);

        // --- 第 3 行：中转服务器地址 / 端口 ---
        this.row3Y = this.row2Y + 26;
        this.relayHostEdit = new EditBox(this.font, this.leftX, this.row3Y + 10, this.colW, 18,
                Component.literal("中转服务器地址"));
        this.relayHostEdit.setValue(
                config.relayHost == null || config.relayHost.isBlank() ? "127.0.0.1" : config.relayHost);
        this.relayHostEdit.setMaxLength(255);
        this.addRenderableWidget(this.relayHostEdit);

        this.relayPortEdit = new EditBox(this.font, this.rightX, this.row3Y + 10, this.colW, 18,
                Component.literal("中转服务器端口"));
        this.relayPortEdit.setValue(config.relayPort > 0 ? String.valueOf(config.relayPort) : "25580");
        this.relayPortEdit.setMaxLength(6);
        this.addRenderableWidget(this.relayPortEdit);

        // --- 第 4 行：鉴权令牌 / 分片+心跳 ---
        this.row4Y = this.row3Y + 26;
        this.relayTokenEdit = new EditBox(this.font, this.leftX, this.row4Y + 10, this.colW, 18,
                Component.literal("中继鉴权令牌"));
        this.relayTokenEdit.setValue(config.relayAuthToken == null ? "" : config.relayAuthToken);
        this.relayTokenEdit.setMaxLength(256);
        this.addRenderableWidget(this.relayTokenEdit);

        int halfW = (this.colW - 5) / 2;
        this.chunkSizeEdit = new EditBox(this.font, this.rightX, this.row4Y + 10, halfW, 18,
                Component.literal("分片字节"));
        this.chunkSizeEdit.setValue(String.valueOf(config.chunkSizeBytes));
        this.chunkSizeEdit.setMaxLength(10);
        this.addRenderableWidget(this.chunkSizeEdit);

        this.heartbeatEdit = new EditBox(this.font, this.rightX + halfW + 5, this.row4Y + 10,
                this.colW - halfW - 5, 18, Component.literal("心跳秒"));
        this.heartbeatEdit.setValue(String.valueOf(config.heartbeatIntervalSeconds));
        this.heartbeatEdit.setMaxLength(5);
        this.addRenderableWidget(this.heartbeatEdit);

        // --- 高级特性（双列复选框，2 行） ---
        // 说明：差分编码（delta）已从协议中移除（原实现数学上永不生效，
        // 且解码基准不更新会产出乱码），因此这里不提供开关，避免给出
        // 「打开就能省流量」的假承诺。Zstd 压缩本身已覆盖同类收益。
        this.checkRow1Y = this.row4Y + 28;
        this.compressionCheck = new Checkbox(this.leftX, this.checkRow1Y, this.colW, 20,
                Component.literal("Zstd 压缩"), config.compressionEnabled) {
            @Override
            public void onPress() {
                super.onPress();
            }
        };
        this.addRenderableWidget(this.compressionCheck);

        this.udpCheck = new Checkbox(this.rightX, this.checkRow1Y, this.colW, 20,
                Component.literal("UDP 转发"), config.udpEnabled) {
            @Override
            public void onPress() {
                super.onPress();
            }
        };
        this.addRenderableWidget(this.udpCheck);

        this.checkRow2Y = this.checkRow1Y + 22;
        this.multiPathCheck = new Checkbox(this.leftX, this.checkRow2Y, this.colW, 20,
                Component.literal("多路径 (KCP/QUIC)"), config.multiPathEnabled) {
            @Override
            public void onPress() {
                super.onPress();
            }
        };
        this.addRenderableWidget(this.multiPathCheck);

        this.lowBandwidthCheck = new Checkbox(this.rightX, this.checkRow2Y, this.colW, 20,
                Component.literal("低带宽模式"), config.lowBandwidthMode) {
            @Override
            public void onPress() {
                super.onPress();
            }
        };
        this.addRenderableWidget(this.lowBandwidthCheck);

        // --- 底部操作按钮 ---
        int btnY = this.checkRow2Y + 24;
        this.serverBypassButton = Button.builder(
                        Component.literal("逐服务器绕过..."),
                        btn -> this.minecraft.setScreen(new ServerBypassScreen(this)))
                .pos(this.leftX, btnY).size(this.colW, 20).build();
        this.addRenderableWidget(this.serverBypassButton);

        this.saveButton = Button.builder(
                        Component.literal("保存设置"), btn -> onSave())
                .pos(this.rightX, btnY).size((this.colW - 5) / 2, 20).build();
        this.addRenderableWidget(this.saveButton);

        this.doneButton = Button.builder(
                        Component.literal("完成"), btn -> onDone())
                .pos(this.rightX + (this.colW - 5) / 2 + 5, btnY)
                .size(this.colW - (this.colW - 5) / 2 - 5, 20).build();
        this.addRenderableWidget(this.doneButton);
    }

    private void onSave() {
        ProxyConfig config = ProxyConfig.get();

        config.globalEnabled = this.globalEnabledCheck.selected();
        // 留空 socksHost 是合法配置：表示直连中转服务器（Socks5ConnectHandler 会跳过 SOCKS5）
        config.socksHost = this.socksHostEdit.getValue().trim();
        try {
            config.socksPort = Integer.parseInt(this.socksPortEdit.getValue().trim());
        } catch (NumberFormatException e) {
            config.socksPort = 7890;
        }
        config.socksUsername = this.socksUsernameEdit.getValue().trim();
        config.socksPassword = this.socksPasswordEdit.getValue().trim();

        config.relayHost = this.relayHostEdit.getValue().trim();
        try {
            config.relayPort = Integer.parseInt(this.relayPortEdit.getValue().trim());
        } catch (NumberFormatException e) {
            config.relayPort = 25580;
        }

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

        LOGGER.info("代理配置已保存：socks={}:{} relay={}:{} global={} zstd={} udp={} mp={} lb={}",
                config.socksHost, config.socksPort, config.relayHost, config.relayPort,
                config.globalEnabled, config.compressionEnabled,
                config.udpEnabled, config.multiPathEnabled, config.lowBandwidthMode);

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

        pPoseStack.drawCenteredString(this.font, this.title, this.width / 2, 10, 0xFFFFFF);

        int labelGray = 0xA0A0A0;
        pPoseStack.drawString(this.font, "SOCKS5 代理地址（留空 = 直连中转）", this.leftX, this.row1Y, labelGray);
        pPoseStack.drawString(this.font, "SOCKS5 代理端口", this.rightX, this.row1Y, labelGray);
        pPoseStack.drawString(this.font, "SOCKS5 用户名（可选）", this.leftX, this.row2Y, labelGray);
        pPoseStack.drawString(this.font, "SOCKS5 密码（可选）", this.rightX, this.row2Y, labelGray);
        pPoseStack.drawString(this.font, "中转服务器地址", this.leftX, this.row3Y, labelGray);
        pPoseStack.drawString(this.font, "中转服务器端口", this.rightX, this.row3Y, labelGray);
        pPoseStack.drawString(this.font, "中继鉴权令牌（与服务端 -t 一致）", this.leftX, this.row4Y, labelGray);
        pPoseStack.drawString(this.font, "分片字节 / 心跳（秒）", this.rightX, this.row4Y, labelGray);

        // 必须调用 super.render：子控件（输入框/复选框/按钮）全部由它绘制，
        // 漏掉就只剩背景和标题 —— 这就是「打开设置白屏」的根因。
        super.render(pPoseStack, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
