package com.stationannouncer.client.cctv;

import com.stationannouncer.cctv.Cctv;
import com.stationannouncer.cctv.CctvCameraBlockEntity;
import com.stationannouncer.cctv.CctvScreenBlockEntity;
import com.stationannouncer.client.gui.EscGuard;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * Brush screen for a monitor: its cameras in display order (live thumbnails,
 * move up / down, remove — adding is done with the CCTV Link), and how the
 * picture looks: colour or black & white, scanlines, the name + clock
 * overlay, refresh rate, and split screen or one camera at a time.
 */
@Environment(EnvType.CLIENT)
public class CctvMonitorScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 320;
    private static final int H = 206;
    private static final int H_SAVE = 1, H_CANCEL = 2, H_UP = 3, H_DOWN = 4, H_REMOVE = 5,
            H_COLOUR = 6, H_SCAN = 7, H_OVERLAY = 8, H_MODE = 9;
    private static final int S_HZ = 1, S_CYCLE = 2;

    private final CctvScreenBlockEntity screen;
    private final List<BlockPos> cameras;
    private boolean colour, scanlines, overlay, cycle;
    private int hz, cycleSeconds;
    private final CctvScreenBlockEntity.Settings saved;
    private final List<BlockPos> savedCameras;

    public CctvMonitorScreen(CctvScreenBlockEntity screen) {
        super(Text.literal("CCTV Monitor"));
        this.screen = screen;
        this.cameras = new ArrayList<>(screen.getCameras());
        this.savedCameras = List.copyOf(cameras);
        this.saved = screen.getSettings();
        colour = saved.colour();
        scanlines = saved.scanlines();
        overlay = saved.overlay();
        cycle = saved.cycle();
        hz = saved.refreshHz();
        cycleSeconds = saved.cycleSeconds();
    }

    private CctvScreenBlockEntity.Settings settings() {
        return new CctvScreenBlockEntity.Settings(colour, scanlines, overlay, hz, cycle, cycleSeconds).clamp();
    }

    @Override
    public boolean hasUnsavedChanges() {
        return !settings().equals(saved) || !cameras.equals(savedCameras);
    }

    @Override
    public void saveAndClose() {
        save();
    }

    @Override
    public void discardAndClose() {
        close();
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int x0 = (width - W) / 2;
        int y0 = Math.max(6, height - H - 10);
        FlatUi.rect(c, x0, y0, W, H, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, H, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        c.drawText(textRenderer, screen.getPos().toShortString() + (screen.isCrt() ? "  ·  CRT" : "  ·  flat panel"),
                x + textWidth(title.getString()) + 6, y, FlatUi.TEXT_FAINT, false);
        y += 14;

        // Left: cameras.
        int lw = 170;
        c.drawText(textRenderer, "Cameras  " + cameras.size() + "/" + CctvScreenBlockEntity.MAX_CAMERAS, x, y, FlatUi.TEXT_DIM, false);
        int rowY = y + 12;
        if (cameras.isEmpty()) {
            c.drawText(textRenderer, trim("None yet. Hold the CCTV Link,", lw), x, rowY + 4, FlatUi.TEXT_FAINT, false);
            c.drawText(textRenderer, trim("click this monitor, then cameras.", lw), x, rowY + 15, FlatUi.TEXT_FAINT, false);
        }
        String reason = CctvFeeds.unavailableReason();
        for (int i = 0; i < cameras.size(); i++) {
            BlockPos pos = cameras.get(i);
            int ry = rowY + i * 37;
            FlatUi.rect(c, x, ry, lw, 34, FlatUi.PANE);
            CctvCameraBlockEntity camera = client != null && client.world != null
                    && client.world.getBlockEntity(pos) instanceof CctvCameraBlockEntity cam ? cam : null;
            int texture = -1;
            if (camera != null) {
                CctvFeeds.want(pos, hz);
                texture = reason == null ? CctvFeeds.texture(pos) : -1;
            }
            FlatUi.rect(c, x + 2, ry + 2, 40, 30, 0xFF000000);
            c.draw();
            CctvPicture.draw(c.getMatrices().peek().getPositionMatrix(), x + 2, ry + 2, x + 42, ry + 32, 0,
                    0, 0, 1, 1, 0, 0, 1, 1, texture, !colour, screen.isCrt() && scanlines ? 0.6f : 0f, 1f);
            String name = camera != null ? camera.displayName() : "Camera " + (i + 1);
            c.drawText(textRenderer, trim(name, lw - 92), x + 47, ry + 5, FlatUi.TEXT, false);
            String status = camera == null ? "not found / not loaded" : pos.toShortString();
            c.drawText(textRenderer, trim(status, lw - 92), x + 47, ry + 18, camera == null ? FlatUi.DANGER : FlatUi.TEXT_FAINT, false);
            int bx = x + lw - 44;
            button(c, mx, my, "↑", bx, ry + 9, 13, 16, FlatUi.ButtonStyle.GHOST, i > 0, H_UP, i);
            button(c, mx, my, "↓", bx + 14, ry + 9, 13, 16, FlatUi.ButtonStyle.GHOST, i < cameras.size() - 1, H_DOWN, i);
            button(c, mx, my, "×", bx + 28, ry + 9, 13, 16, FlatUi.ButtonStyle.DANGER, true, H_REMOVE, i);
        }

        // Right: picture options.
        int rx = x + lw + 10;
        int rw = W - 16 - lw - 10;
        int ry = y;
        c.drawText(textRenderer, "Picture", rx, ry, FlatUi.TEXT_DIM, false);
        ry += 11;
        FlatUi.segmented(c, textRenderer, new String[]{"Colour", "B&W"}, colour ? 0 : 1, rx, ry, rw, 14, mx, my);
        hit(rx, ry, rw / 2, 14, H_COLOUR, 1);
        hit(rx + rw / 2, ry, rw - rw / 2, 14, H_COLOUR, 0);
        ry += 19;
        toggleRow(c, mx, my, screen.isCrt() ? "Scanlines" : "Soft scanlines", scanlines, rx, ry, rw, H_SCAN, 0);
        ry += 15;
        toggleRow(c, mx, my, "Name + clock", overlay, rx, ry, rw, H_OVERLAY, 0);
        ry += 17;
        slider(c, mx, my, S_HZ, "Refresh", 42, hz, 2, 4, hz + "/s", rx, ry, rw);
        ry += 18;
        c.drawText(textRenderer, "Several cameras", rx, ry, FlatUi.TEXT_DIM, false);
        ry += 11;
        FlatUi.segmented(c, textRenderer, new String[]{"Split", "Cycle"}, cycle ? 1 : 0, rx, ry, rw, 14, mx, my);
        hit(rx, ry, rw / 2, 14, H_MODE, 0);
        hit(rx + rw / 2, ry, rw - rw / 2, 14, H_MODE, 1);
        ry += 19;
        if (cycle) {
            slider(c, mx, my, S_CYCLE, "Every", 42, cycleSeconds, 2, 30, cycleSeconds + " s", rx, ry, rw);
        } else {
            c.drawText(textRenderer, trim(cameras.size() <= 1 ? "One camera fills the screen" :
                    cameras.size() == 2 ? "Two side by side" : "2 × 2 grid", rw), rx, ry + 2, FlatUi.TEXT_FAINT, false);
        }
        ry += 18;
        if (reason != null) {
            c.drawText(textRenderer, trim("Live feeds off: " + reason.toLowerCase(), rw), rx, ry, 0xFFE0B341, false);
        }

        int by = y0 + H - 22;
        c.drawText(textRenderer, trim("Sneak-click with the Link clears all cameras", W - 130), x, by + 4, FlatUi.TEXT_FAINT, false);
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, true, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 100, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_SAVE -> save();
            case H_CANCEL -> close();
            case H_UP -> {
                if (arg > 0) {
                    cameras.add(arg - 1, cameras.remove(arg));
                }
            }
            case H_DOWN -> {
                if (arg < cameras.size() - 1) {
                    cameras.add(arg + 1, cameras.remove(arg));
                }
            }
            case H_REMOVE -> {
                if (arg < cameras.size()) {
                    cameras.remove(arg);
                }
            }
            case H_COLOUR -> colour = arg == 1;
            case H_SCAN -> scanlines = !scanlines;
            case H_OVERLAY -> overlay = !overlay;
            case H_MODE -> cycle = arg == 1;
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_HZ) {
            hz = value;
        } else if (key == S_CYCLE) {
            cycleSeconds = value;
        }
    }

    @Override
    protected boolean onEnter() {
        save();
        return true;
    }

    private void save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(screen.getPos());
        buf.writeVarInt(cameras.size());
        for (BlockPos pos : cameras) {
            buf.writeBlockPos(pos);
        }
        settings().write(buf);
        ClientPlayNetworking.send(Cctv.UPDATE_SCREEN_C2S, buf);
        close();
    }
}
