package com.stationannouncer.client.cctv;

import com.stationannouncer.cctv.Cctv;
import com.stationannouncer.cctv.CctvCameraBlock;
import com.stationannouncer.cctv.CctvCameraBlockEntity;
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
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationPropertyHelper;

/**
 * Brush screen for a camera: name, heading, tilt and zoom, with the live
 * picture as it will look on a monitor. The panel sits at the right so the
 * camera itself stays in view — its housing turns with the sliders, and so
 * does the preview, before anything is saved.
 */
@Environment(EnvType.CLIENT)
public class CctvCameraScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 210;
    private static final int S_HEADING = 1, S_TILT = 2, S_ZOOM = 3;
    private static final int H_SAVE = 1, H_CANCEL = 2, H_RESET = 3, H_COLOUR = 4;

    private final CctvCameraBlockEntity camera;
    private final FlatUi.TextBox name;
    private final float baseYaw;
    private int heading;
    private int tilt;
    private int fov;
    private final String savedName;
    private final int savedHeading, savedTilt, savedFov;
    private boolean previewColour = true;

    public CctvCameraScreen(CctvCameraBlockEntity camera) {
        super(Text.literal("CCTV Camera"));
        this.camera = camera;
        int rotation = camera.getCachedState().contains(CctvCameraBlock.ROTATION)
                ? camera.getCachedState().get(CctvCameraBlock.ROTATION) : 0;
        this.baseYaw = RotationPropertyHelper.toDegrees(rotation);
        this.heading = toHeading(camera.yaw());
        this.tilt = Math.round(camera.getTilt());
        this.fov = Math.round(camera.getFov());
        this.name = new FlatUi.TextBox(net.minecraft.client.MinecraftClient.getInstance().textRenderer,
                CctvCameraBlockEntity.MAX_NAME, false);
        this.name.load(camera.getName());
        this.savedName = camera.getName();
        this.savedHeading = heading;
        this.savedTilt = tilt;
        this.savedFov = fov;
    }

    /** Compass heading 0..359, 0 = north, clockwise (what a player reads on F3 is yaw; this is friendlier). */
    private static int toHeading(float yaw) {
        return Math.floorMod(Math.round(yaw + 180), 360);
    }

    private float yawOf(int heading) {
        return MathHelper.wrapDegrees(heading - 180f);
    }

    private static String compass(int heading) {
        String[] names = {"N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW"};
        return names[Math.floorMod(Math.round(heading / 22.5f), 16)];
    }

    @Override
    public boolean hasUnsavedChanges() {
        return heading != savedHeading || tilt != savedTilt || fov != savedFov || !name.getText().trim().equals(savedName);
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
    public void removed() {
        CctvFeeds.setOverride(camera.getPos(), null);
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        CctvFeeds.setOverride(camera.getPos(), new CctvFeeds.View(yawOf(heading), tilt, fov));
        CctvFeeds.want(camera.getPos(), 4);
        int x0 = width - W - 10;
        int h = Math.min(height - 20, 262);
        int y0 = Math.max(10, (height - h) / 2);
        FlatUi.rect(c, x0, y0, W, h, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, h, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int w = W - 16;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        c.drawText(textRenderer, camera.getPos().toShortString(), x + textWidth(title.getString()) + 6, y, FlatUi.TEXT_FAINT, false);
        y += 13;
        c.drawText(textRenderer, "Name", x, y + 3, FlatUi.TEXT_DIM, false);
        box(c, name, x + 34, y, w - 34, 14, mx, my);
        y += 19;

        // Live preview, 4:3.
        int pw = w;
        int ph = Math.min(pw * 3 / 4, h - 150);
        pw = ph * 4 / 3;
        int px = x + (w - pw) / 2;
        FlatUi.rect(c, px - 1, y - 1, pw + 2, ph + 2, 0xFF000000);
        c.draw();
        int texture = CctvFeeds.unavailableReason() == null ? CctvFeeds.texture(camera.getPos()) : -1;
        CctvPicture.draw(c.getMatrices().peek().getPositionMatrix(), px, y, px + pw, y + ph, 0,
                0, 0, 1, 1, 0, 0, 1, 1, texture, !previewColour, 0.35f, 1f);
        if (texture < 0) {
            String why = CctvFeeds.unavailableReason() != null ? CctvFeeds.unavailableReason() : "Starting feed…";
            c.drawText(textRenderer, why, px + (pw - textWidth(why)) / 2, y + ph / 2 - 4, FlatUi.TEXT, true);
        }
        String label = name.getText().isBlank() ? camera.displayName() : name.getText().trim();
        c.drawText(textRenderer, label, px + 3, y + ph - 11, 0xFFFFFFFF, true);
        y += ph + 5;
        button(c, mx, my, previewColour ? "Preview: colour" : "Preview: B&W", x, y, 92, 14, FlatUi.ButtonStyle.GHOST,
                true, H_COLOUR, 0);
        c.drawText(textRenderer, "monitors choose", x + 98, y + 3, FlatUi.TEXT_FAINT, false);
        y += 19;

        slider(c, mx, my, S_HEADING, "Heading", 46, heading, 0, 359, heading + "° " + compass(heading), x, y, w);
        y += 15;
        slider(c, mx, my, S_TILT, "Tilt", 46, tilt, (int) CctvCameraBlockEntity.MIN_TILT, (int) CctvCameraBlockEntity.MAX_TILT,
                (tilt > 0 ? "+" : "") + tilt + "°", x, y, w);
        y += 15;
        slider(c, mx, my, S_ZOOM, "Zoom", 46, (int) CctvCameraBlockEntity.MAX_FOV + (int) CctvCameraBlockEntity.MIN_FOV - fov,
                (int) CctvCameraBlockEntity.MIN_FOV, (int) CctvCameraBlockEntity.MAX_FOV, fov + "° view", x, y, w);
        y += 16;
        c.drawText(textRenderer, trim("Placed facing " + compass(toHeading(baseYaw)) + " (Reset)", w),
                x, y, FlatUi.TEXT_FAINT, false);

        int by = y0 + h - 22;
        button(c, mx, my, "Reset", x, by, 44, 16, FlatUi.ButtonStyle.GHOST, true, H_RESET, 0);
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, true, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 100, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_SAVE -> save();
            case H_CANCEL -> close();
            case H_COLOUR -> previewColour = !previewColour;
            case H_RESET -> {
                heading = toHeading(baseYaw);
                tilt = Math.round(CctvCameraBlockEntity.defaultTilt(camera.getCachedState()));
                fov = 70;
            }
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        switch (key) {
            case S_HEADING -> heading = value;
            case S_TILT -> tilt = value;
            case S_ZOOM -> fov = (int) CctvCameraBlockEntity.MAX_FOV + (int) CctvCameraBlockEntity.MIN_FOV - value;
            default -> {
            }
        }
    }

    @Override
    protected boolean onEnter() {
        save();
        return true;
    }

    private void save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(camera.getPos());
        buf.writeString(name.getText().trim(), CctvCameraBlockEntity.MAX_NAME);
        buf.writeFloat(MathHelper.wrapDegrees(yawOf(heading) - baseYaw));
        buf.writeFloat(tilt);
        buf.writeFloat(fov);
        ClientPlayNetworking.send(Cctv.UPDATE_CAMERA_C2S, buf);
        close();
    }

    /** Dev rig hook: set the sliders as if dragged. */
    void devSet(int heading, int tilt, int fov) {
        this.heading = Math.floorMod(heading, 360);
        this.tilt = tilt;
        this.fov = fov;
    }
}
