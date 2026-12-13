package com.mcglobalproxy.gui;

import com.mcglobalproxy.config.ProxyConfig;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 逐服务器绕过代理管理界面。
 * 显示已保存的服务器地址列表，每行有勾选框（绿=走代理/红=绕过直连）。
 * 可手动添加/删除地址。
 * 适配 Minecraft 1.20.1 API
 */
public class ServerBypassScreen extends Screen {

    private static final Logger LOGGER = LoggerFactory.getLogger("MC 全局代理/服务器绕过");

    private final Screen parent;
    private List<ServerEntry> entries = new ArrayList<>();
    private int scrollOffset = 0;
    private static final int ENTRY_HEIGHT = 28;
    private static final int MAX_VISIBLE = 10;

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

        this.newAddressEdit = new EditBox(this.font, cx, cy, cw - 100, 20,
                Component.literal("新增服务器地址（IP:端口 或 域名:端口）"));
        this.newAddressEdit.setMaxLength(255);
        this.addRenderableWidget(this.newAddressEdit);

        Button addBtn = Button.builder(
                Component.literal("添加"),
                btn -> onAddAddress()
        )
                .pos(cx + cw - 90, cy)
                .size(80, 20)
                .build();
        this.addRenderableWidget(addBtn);
        cy += 30;

        Button doneBtn = Button.builder(
                Component.literal("返回"),
                btn -> onDone()
        )
                .pos(cx, cy + MAX_VISIBLE * ENTRY_HEIGHT + 10)
                .size(cw, 20)
                .build();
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
        config.serverBypass.put(addr, false);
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
            // 必须刷新列表：entries 是 init() 时快照出来的副本，
            // 只改 config 不重建 entries 的话，界面上的「走代理/绕过」永远不变，
            // 玩家会以为点击没生效而反复点（旧版就是这个症状）。
            reloadEntries();
            LOGGER.info("切换服务器 {} 绕过状态：{}", addr, bypass ? "绕过 (直连)" : "走代理");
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
    public void render(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        this.renderBackground(guiGraphics);

        drawCenteredString(guiGraphics, this.title.getString(), this.width / 2, 15, 0xFFFFFF);

        drawCenteredString(guiGraphics, "§7 绿色 = 走代理（默认）  红色 = 绕过代理直连", this.width / 2, 32, 0xAAAAAA);

        int cx = this.width / 2 - 180;
        int cy = 70;
        int cw = 360;

        for (int i = scrollOffset; i < Math.min(entries.size(), scrollOffset + MAX_VISIBLE); i++) {
            ServerEntry entry = entries.get(i);
            int y = cy + (i - scrollOffset) * ENTRY_HEIGHT;

            String text = entry.address;
            guiGraphics.drawString(this.font, text, cx + 10, y + 5, 0xFFFFFF);

            String statusText = entry.bypass ? "§c[绕过代理]" : "§a[走代理]";
            guiGraphics.drawString(this.font, statusText, cx + cw - 120, y + 5, 0xFFFFFF);

            String delText = "§c[删除]";
            guiGraphics.drawString(this.font, delText, cx + cw - 40, y + 5, 0xFFFFFF);
        }

        super.render(guiGraphics, mouseX, mouseY, partialTick);
    }

    private void drawCenteredString(GuiGraphics guiGraphics, String text, int centerX, int centerY, int color) {
        int textWidth = this.font.width(text);
        guiGraphics.drawString(this.font, text, centerX - textWidth / 2, centerY, color);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0) {
            int cx = this.width / 2 - 180;
            int cy = 70;
            int cw = 360;

            if (mouseY >= cy && mouseY < cy + MAX_VISIBLE * ENTRY_HEIGHT) {
                int index = scrollOffset + (int) ((mouseY - cy) / ENTRY_HEIGHT);
                if (index >= 0 && index < entries.size()) {
                    ServerEntry entry = entries.get(index);
                    int relX = (int) (mouseX - cx);

                    // 状态文字画在 cx+cw-120 起，删除画在 cx+cw-40 起。
                    // 命中区必须与绘制位置对齐且互不重叠：旧版是 [cw-130, cw-20]，
                    // 把删除区完全吞掉，导致「删除」永远点不到。
                    if (relX >= cw - 130 && relX < cw - 55) {
                        onToggleBypass(entry.address, !entry.bypass);
                        return true;
                    }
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
