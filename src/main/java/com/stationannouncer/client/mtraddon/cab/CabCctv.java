package com.stationannouncer.client.mtraddon.cab;

import com.stationannouncer.cctv.CctvCameraBlockEntity;
import com.stationannouncer.cctv.CctvScreenBlockEntity;
import com.stationannouncer.client.cctv.CctvFeeds;
import com.stationannouncer.client.cctv.CctvPicture;
import com.stationannouncer.client.mtraddon.AddonClientConfig;
import com.stationannouncer.client.mtraddon.crew.CrewView;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;
import org.mtr.mod.client.VehicleRidingMovement;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * PLATFORM CCTV ON THE CAB HUD (CONDUCTOR_PLAN.md §3.3, Thomas's answer 3): while a crew member's
 * train stands at a platform, the cameras shown by CCTV MONITORS within {@link #RADIUS} blocks of
 * the crew member (the seated crew spot = the player's position) appear as a small picture in the
 * top-right corner — the hanging monitors a conductor watches, brought into the HUD. Only cameras
 * of monitors count: no monitor nearby = no picture. Hidden while moving.
 *
 * <p>Monitors are found by scanning the client world's loaded block entities a few times a second
 * (never per frame); the cameras of the nearest monitor come first, deduplicated, at most four.
 * Each shown camera is requested from {@link CctvFeeds} every tick (the feeds keep their own ≤1
 * render per frame and 2–4 Hz budget) and drawn through the monitor's {@code cctv_crt} picture
 * style ({@link CctvPicture}: B&amp;W + scanlines on a CRT unless that monitor is set to colour).</p>
 *
 * <p>Setting {@code cabCctv}. Dev hook {@code #cab-cctv} forces the panel on/off (no train needed).
 * Client thread only.</p>
 */
@Environment(EnvType.CLIENT)
public final class CabCctv {
    /** Monitors this far from the crew spot (blocks) feed the panel. */
    private static final double RADIUS = 16;
    private static final int SCAN_TICKS = 5;
    private static final int HZ = 3;
    private static final double STOPPED_KPH = 3;

    /** One camera on the panel and how its monitor draws it. */
    private record Shown(BlockPos camera, boolean bw, float tube) {
    }

    private static final List<Shown> SHOWN = new ArrayList<>();
    private static boolean showing;
    private static boolean forced;
    private static int scanCountdown;

    private CabCctv() {
    }

    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(CabCctv::tick);
        HudRenderCallback.EVENT.register(CabCctv::render);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(CabCctv::clear));
    }

    /** Dev rig: force the panel on (nearest monitors, no train needed) or back to normal. */
    public static void devToggle() {
        forced = !forced;
        scanCountdown = 0;
        com.stationannouncer.StationAnnouncer.LOGGER.info("[cab-cctv] forced {}", forced);
    }

    private static void clear() {
        SHOWN.clear();
        showing = false;
        forced = false;
        scanCountdown = 0;
    }

    // ------------------------------------------------------------------ tick

    private static void tick(MinecraftClient client) {
        if (client.player == null || client.world == null || !(forced || wanted())) {
            if (showing) {
                SHOWN.clear();
                showing = false;
            }
            return;
        }
        if (!showing || --scanCountdown <= 0) {
            scanCountdown = SCAN_TICKS;
            scan(client.world, client.player.getPos());
        }
        showing = true;
        for (Shown shown : SHOWN) {
            CctvFeeds.want(shown.camera(), HZ);
        }
        if (forced && client.world.getTime() % 100 == 0) {
            com.stationannouncer.StationAnnouncer.LOGGER.info("[cab-cctv] showing {} camera(s)", SHOWN.size());
        }
    }

    /** Crew on its train, cab HUD live, standing at a platform. */
    private static boolean wanted() {
        if (!AddonClientConfig.get().cabCctv || !CrewView.active()) {
            return false;
        }
        long vehicleId = CrewView.vehicleId();
        if (vehicleId == 0 || !VehicleRidingMovement.isRiding(vehicleId)) {
            return false;
        }
        CabSnapshot snapshot = CabHud.current();
        return snapshot != null && snapshot.atPlatform && Math.abs(snapshot.speedKph) < STOPPED_KPH;
    }

    private static void scan(ClientWorld world, Vec3d spot) {
        SHOWN.clear();
        List<CctvScreenBlockEntity> monitors = new ArrayList<>();
        ChunkPos center = new ChunkPos(BlockPos.ofFloored(spot));
        int reach = MathHelper.ceil(RADIUS / 16) + 1;
        double radiusSq = RADIUS * RADIUS;
        for (int dx = -reach; dx <= reach; dx++) {
            for (int dz = -reach; dz <= reach; dz++) {
                WorldChunk chunk = world.getChunkManager().getWorldChunk(center.x + dx, center.z + dz);
                if (chunk == null) {
                    continue;
                }
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be instanceof CctvScreenBlockEntity monitor && !monitor.getCameras().isEmpty()
                            && be.getPos().toCenterPos().squaredDistanceTo(spot) <= radiusSq) {
                        monitors.add(monitor);
                    }
                }
            }
        }
        monitors.sort(Comparator.comparingDouble(m -> m.getPos().toCenterPos().squaredDistanceTo(spot)));
        for (CctvScreenBlockEntity monitor : monitors) {
            CctvScreenBlockEntity.Settings settings = monitor.getSettings();
            boolean crt = monitor.isCrt();
            float tube = crt ? (settings.scanlines() ? 1f : 0.35f) : (settings.scanlines() ? 0.5f : 0f);
            for (BlockPos camera : monitor.getCameras()) {
                if (SHOWN.size() >= CctvScreenBlockEntity.MAX_CAMERAS) {
                    return;
                }
                if (SHOWN.stream().noneMatch(s -> s.camera().equals(camera))) {
                    SHOWN.add(new Shown(camera, !settings.colour(), tube));
                }
            }
        }
    }

    // ---------------------------------------------------------------- render

    private static void render(DrawContext c, float tickDelta) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (!showing || SHOWN.isEmpty() || client.world == null || client.options.hudHidden) {
            return;
        }
        TextRenderer font = client.textRenderer;
        int screenW = c.getScaledWindowWidth();
        int right = screenW - 4;
        int top = 4;
        String reason = CctvFeeds.unavailableReason();
        if (reason != null || !CctvPicture.ready()) {
            String line = "CCTV off: " + (reason != null ? reason : "no shader");
            c.drawText(font, line, right - font.getWidth(line), top, 0xFF9AA0A6, true);
            return;
        }
        int n = SHOWN.size();
        int panelW = MathHelper.clamp(Math.round(screenW * 0.27f), 90, 150) & ~1;
        int cols = n == 1 ? 1 : 2;
        int rows = n <= 2 ? 1 : 2;
        float tileW = panelW / (float) cols;
        float tileH = tileW * 3 / 4f;
        float panelH = tileH * rows;
        int x0 = right - panelW;

        // Frame: a dark bezel one pixel out, drawn before the pictures (flushed below).
        c.fill(x0 - 2, top - 2, right + 2, Math.round(top + panelH) + 2, 0xFF101214);
        c.fill(x0 - 1, top - 1, right + 1, Math.round(top + panelH) + 1, 0xFF3A3F44);
        c.draw(); // CctvPicture draws immediately: nothing batched may be held across it

        Matrix4f m = c.getMatrices().peek().getPositionMatrix();
        List<String> names = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Shown shown = SHOWN.get(i);
            float tx = x0 + (i % cols) * tileW;
            float ty = top + (i / cols) * tileH;
            CctvCameraBlockEntity camera = client.world.getBlockEntity(shown.camera()) instanceof CctvCameraBlockEntity cam ? cam : null;
            int texture = camera == null || shown.camera().equals(CctvFeeds.renderingCamera()) ? -1 : CctvFeeds.texture(shown.camera());
            float gx0 = (tx - x0) / panelW;
            float gy0 = (ty - top) / panelH;
            CctvPicture.draw(m, tx, ty, tx + tileW, ty + tileH, 0, 0, 0, 1, 1,
                    gx0, gy0, gx0 + tileW / panelW, gy0 + tileH / panelH, texture, shown.bw(), shown.tube(), 1f);
            names.add(camera == null ? "NO SIGNAL" : camera.displayName());
        }

        // Camera names, small, in each tile's bottom-left corner.
        c.getMatrices().push();
        c.getMatrices().translate(0, 0, 50);
        for (int i = 0; i < n; i++) {
            float tx = x0 + (i % cols) * tileW;
            float ty = top + (i / cols) * tileH;
            c.getMatrices().push();
            c.getMatrices().translate(tx + 2, ty + tileH - 5, 0);
            c.getMatrices().scale(0.5f, 0.5f, 1);
            String name = trim(font, names.get(i), Math.round((tileW - 4) * 2));
            c.drawText(font, name, 0, 0, 0xFFE8EAED, true);
            c.getMatrices().pop();
        }
        c.getMatrices().pop();
    }

    private static String trim(TextRenderer font, String text, int width) {
        if (font.getWidth(text) <= width) {
            return text;
        }
        return font.trimToWidth(text, Math.max(0, width - font.getWidth("…"))) + "…";
    }
}
