package com.mcglobalproxy.gui;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 逐服务器绕过代理管理界面。
 * 显示已保存的服务器地址列表，每行有勾选框（绿=走代理/红=绕过直连）。
 * 可手动添加/删除地址。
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

        // 标题提示
        // 列表区域：每行一个条目

        // 新地址输入框
        this.newAddressEdit = new EditBox(this.font, cx, cy, cw - 100, 20, Component.literal("新增服务器地址（IP:端口 或 域名:端口）"));
        this.newAddressEdit.setMaxLength(255);
        this.addRenderableWidget(this.newAddressEdit);

        Button addBtn = Button.builder(
                Component.literal("添加"),
                cx + cw - 90, cy, 80, 20,
                btn -> onAddAddress())
                .create();
        this.addRenderableWidget(addBtn);
        cy += 30;

        // 底部按钮
        Button doneBtn = Button.builder(
                Component.literal("返回"),
                cx, cy + MAX_VISIBLE * ENTRY_HEIGHT + 10, cw, 20,
                btn -> onDone())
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
    public void render(int mouseX, int mouseY, float partialTicks) {
        this.renderBackground();

        // 标题
        drawCenteredString(this.font, this.title, this.width / 2, 15, 0xFFFFFF);

        // 说明文字
        drawCenteredString(this.font, "§7绿色 = 走代理（默认）  红色 = 绕过代理直连", this.width / 2, 32, 0xAAAAAA);

        // 渲染列表项
        int cx = this.width / 2 - 180;
        int cy = 70;
        int cw = 360;

        for (int i = scrollOffset; i < Math.min(entries.size(), scrollOffset + MAX_VISIBLE); i++) {
            ServerEntry entry = entries.get(i);
            int y = cy + (i - scrollOffset) * ENTRY_HEIGHT;

            // 背景
            fill(cx, y, cx + cw, y + ENTRY_HEIGHT - 2, (i % 2 == 0) ? 0x33000000 : 0x22000000);

            // 地址文字
            String text = entry.address;
            if (this.font.width(text) > cw - 60) {
                text = this.font.plainSubstrByWidth(text, cw - 60) + "...";
            }
            this.font.drawInBatch(text, cx + 10, y + 5, 0xFFFFFF, false, this.minecraft.getMainRenderTarget().getMainRenderTarget(), RenderSystem.getModelViewStack().last().pose(), net.minecraft.client.renderer.MultiBufferSource.BufferSource.NULL, true, 0xFFFFFF, net.minecraft.client.renderer.LightTexture.FULL_BRIGHT, net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY, this.minecraft.getMainRenderTarget().getMainRenderTarget());

            // 勾选框状态（用文字模拟，点击时切换）
            String statusText = entry.bypass ? "§c[绕过代理]" : "§a[走代理]";
            this.font.drawInBatch(statusText, cx + cw - 120, y + 5, 0xFFFFFF, false, this.minecraft.getMainRenderTarget().getMainRenderTarget(), RenderSystem.getModelViewStack().last().pose(), net.minecraft.client.renderer.MultiBufferSource.BufferSource.NULL, true, 0xFFFFFF, net.minecraft.client.renderer.LightTexture.FULL_BRIGHT, net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY, this.minecraft.getMainRenderTarget().getMainRenderTarget());

            // 删除按钮区域（文字模拟）
            String delText = "§c[删除]";
            this.font.drawInBatch(delText, cx + cw - 40, y + 5, 0xFFFFFF, false, this.minecraft.getMainRenderTarget().getMainRenderTarget(), RenderSystem.getModelViewStack().last().pose(), net.minecraft.client.renderer.MultiBufferSource.BufferSource.NULL, true, 0xFFFFFF, net.minecraft.client.renderer.LightTexture.FULL_BRIGHT, net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY, this.minecraft.getMainRenderTarget().getMainRenderTarget());
        }

        super.render(mouseX, mouseY, partialTicks);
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