package com.mcglobalproxy.gui;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 逐服务器绕过代理管理界面。
 * 显示已保存的服务器地址列表，每行有勾选框（绿=走代理/红=绕过直连）。
 * 可手动添加/删除地址。
 * 适配 Minecraft 1.20.1 API
 */
public class ServerBypassScreen extends Screen {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC全局代理/服务器绕过");

    private final Screen parent;
    private List<ServerEntry> entries = new ArrayList<>();
    private int scrollOffset = 0;
    private static final int ENTRY_HEIGHT = 28;
    private static final int MAX_VISIBLE = 10;

    // 临时输入框（用于添加新地址）
    private EditBox newAddressEdit;

    public ServerBypassScreen(Screen parent) {
        super(Component.literal("逐服务器绕过代理管理"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        reloadEntries();

        int cx = this.width / 2 - 180;
        int cy = 40;
        int cw = 360;

        // 新地址输入框
        this.newAddressEdit = new EditBox(this.font, cx, cy, cw - 100, 20, Component.literal("新增服务器地址（IP:端口 或 域名:端口）"));
        this.newAddressEdit.setMaxLength(255);
        this.addRenderableWidget(this.newAddressEdit);

        Button addBtn = Button.builder(
                Component.literal("添加"))
                .pos(cx + cw - 90, cy)
                .size(80, 20)
                .onPress(btn -> onAddAddress())
                .create();
        this.addRenderableWidget(addBtn);
        cy += 30;

        // 底部按钮
        Button doneBtn = Button.builder(
                Component.literal("返回"))
                .pos(cx, cy + MAX_VISIBLE * ENTRY_HEIGHT + 10)
                .size(cw, 20)
                .onPress(btn -> onDone())
                .create();
        this.addRenderableWidget(doneBtn);
    }

    private void reloadEntries() {
        entries.clear();
        ProxyConfig config = ProxyConfig.get();
        if (config.serverBypass != null) {
            for (Map.Entry<String, Boolean> e : config.serverBypass.entrySet()) {
                entries.add(new ServerEntry(e.getKey(), e.getValue() != null && e.getValue()));
            }
        }
    }

    private void onAddAddress() {
        String addr = this.newAddressEdit.getValue().trim();
        if (addr.isEmpty()) return;

        ProxyConfig config = ProxyConfig.get();
        if (config.serverBypass == null) {
            config.serverBypass = new java.util.LinkedHashMap<>();
        }
        config.serverBypass.put(addr, false); // 默认不绕过（走代理）
        config.save();

        this.newAddressEdit.setValue("");
        reloadEntries();
        LOGGER.info("新增服务器绕过配置：{} = false (走代理)", addr);
    }

    private void onRemoveAddress(String addr) {
        ProxyConfig config = ProxyConfig.get();
        if (config.serverBypass != null) {
            config.serverBypass.remove(addr);
            config.save();
            reloadEntries();
            LOGGER.info("移除服务器绕过配置：{}", addr);
        }
    }

    private void onToggleBypass(String addr, boolean bypass) {
        ProxyConfig config = ProxyConfig.get();
        if (config.serverBypass != null) {
            config.serverBypass.put(addr, bypass);
            config.save();
            LOGGER.info("切换服务器 {} 绕过状态：{}", addr, bypass ? "绕过(直连)" : "走代理");
        }
    }

    private void onDone() {
        if (this.parent != null) {
            this.minecraft.setScreen(this.parent);
        } else {
            this.minecraft.setScreen(null);
        }
    }

    @Override
    public void render(PoseStack pPoseStack, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(pPoseStack);

        // 标题
        drawCenteredString(pPoseStack, this.title.getString(), this.width / 2, 15, 0xFFFFFF);

        // 说明文字
        drawCenteredString(pPoseStack, "§7绿色 = 走代理（默认）  红色 = 绕过代理直连", this.width / 2, 32, 0xAAAAAA);

        // 渲染列表项
        int cx = this.width / 2 - 180;
        int cy = 70;
        int cw = 360;

        for (int i = scrollOffset; i < Math.min(entries.size(), scrollOffset + MAX_VISIBLE); i++) {
            ServerEntry entry = entries.get(i);
            int y = cy + (i - scrollOffset) * ENTRY_HEIGHT;

            // 地址文字
            String text = entry.address;
            if (this.font.width(text) > cw - 60) {
                text = this.font.plainSubstrByWidth(text, cw - 60) + "...";
            }
            this.font.draw(pPoseStack, text, cx + 10, y + 5, 0xFFFFFF);

            // 勾选框状态（用文字模拟，点击时切换）
            String statusText = entry.bypass ? "§c[绕过代理]" : "§a[走代理]";
            this.font.draw(pPoseStack, statusText, cx + cw - 120, y + 5, 0xFFFFFF);

            // 删除按钮区域（文字模拟）
            String delText = "§c[删除]";
            this.font.draw(pPoseStack, delText, cx + cw - 40, y + 5, 0xFFFFFF);
        }

        super.render(pPoseStack, mouseX, mouseY, partialTick);
    }

    private void drawCenteredString(PoseStack pPoseStack, String text, int centerX, int centerY, int color) {
        int textWidth = this.font.width(text);
        this.font.draw(pPoseStack, text, centerX - textWidth / 2, centerY, color);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int cx = this.width / 2 - 180;
            int cy = 70;
            int cw = 360;

            // 检查点击是否在列表区域
            if (mouseY >= cy && mouseY < cy + MAX_VISIBLE * ENTRY_HEIGHT) {
                int index = scrollOffset + (int) ((mouseY - cy) / ENTRY_HEIGHT);
                if (index >= 0 && index < entries.size()) {
                    ServerEntry entry = entries.get(index);
                    int relX = (int) (mouseX - cx);

                    // 点击状态文字区域：切换绕过
                    if (relX >= cw - 130 && relX <= cw - 20) {
                        onToggleBypass(entry.address, !entry.bypass);
                        return true;
                    }
                    // 点击删除文字区域：删除
                    if (relX >= cw - 50 && relX <= cw - 5) {
                        onRemoveAddress(entry.address);
                        return true;
                    }
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        if (entries.size() > MAX_VISIBLE) {
            scrollOffset = Math.max(0, Math.min(entries.size() - MAX_VISIBLE, scrollOffset - (int) delta));
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, delta);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private static class ServerEntry {
        String address;
        boolean bypass;

        ServerEntry(String address, boolean bypass) {
            this.address = address;
            this.bypass = bypass;
        }
    }
}
