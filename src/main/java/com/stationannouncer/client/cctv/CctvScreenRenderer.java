package com.stationannouncer.client.cctv;

import com.stationannouncer.cctv.CctvCameraBlockEntity;
import com.stationannouncer.cctv.CctvScreenBlock;
import com.stationannouncer.cctv.CctvScreenBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.joml.Matrix4f;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Draws a monitor's picture onto its glass: one camera full screen, two side
 * by side (each the middle of its picture) or a 2×2 grid, or one at a time in
 * cycle mode. The overlay prints each camera's name and a clock in the
 * corner, like a real CCTV mux. Asking {@link CctvFeeds} for the cameras every
 * frame is what keeps their feeds refreshing.
 */
@Environment(EnvType.CLIENT)
public class CctvScreenRenderer implements BlockEntityRenderer<CctvScreenBlockEntity> {
    private static final double DRAW_DISTANCE_SQ = 56 * 56;

    @Override
    public void render(CctvScreenBlockEntity screen, float tickDelta, MatrixStack matrices,
                       VertexConsumerProvider consumers, int light, int overlay) {
        World world = screen.getWorld();
        BlockState state = screen.getCachedState();
        if (world == null || !(state.getBlock() instanceof CctvScreenBlock block)) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.gameRenderer.getCamera().getPos().squaredDistanceTo(Vec3d.ofCenter(screen.getPos())) > DRAW_DISTANCE_SQ) {
            return;
        }
        CctvScreenBlock.Kind kind = block.kind;
        CctvScreenBlockEntity.Settings settings = screen.getSettings();
        List<BlockPos> shown = shownCameras(screen, settings);

        Direction facing = state.get(CctvScreenBlock.FACING);
        matrices.push();
        matrices.translate(0.5, 0, 0.5);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180 - facing.asRotation()));
        // Canvas: model pixels, origin at the picture's top-left as the viewer sees it, y down.
        matrices.translate(kind.x1 / 16f - 0.5f, kind.y1 / 16f, kind.z / 16f - 0.5f);
        matrices.scale(-1 / 16f, -1 / 16f, 1 / 16f);
        float w = kind.x1 - kind.x0;
        float h = kind.y1 - kind.y0;
        Matrix4f m = matrices.peek().getPositionMatrix();

        String reason = CctvFeeds.unavailableReason();
        float tube = kind.crt ? (settings.scanlines() ? 1f : 0.35f) : (settings.scanlines() ? 0.5f : 0f);
        boolean bw = !settings.colour();
        List<Tile> labels = new ArrayList<>();
        if (shown.isEmpty()) {
            CctvPicture.draw(m, 0, 0, w, h, 0, 0, 0, 1, 1, 0, 0, 1, 1, -1, true, kind.crt ? tube : 0f,
                    kind.crt ? 0.55f : 0.0f);
            labels.add(new Tile("", "NO CAMERAS", 0, 0, w, h));
        } else {
            int n = shown.size();
            int cols = n == 1 ? 1 : 2;
            int rows = n <= 2 ? 1 : 2;
            float tw = w / cols;
            float th = h / rows;
            for (int i = 0; i < n; i++) {
                BlockPos camPos = shown.get(i);
                float tx = (i % cols) * tw;
                float ty = (i / cols) * th;
                CctvCameraBlockEntity camera = world.getBlockEntity(camPos) instanceof CctvCameraBlockEntity c ? c : null;
                int texture = -1;
                String name = "CAM " + (i + 1);
                if (camera != null) {
                    name = camera.displayName();
                    CctvFeeds.want(camPos, settings.refreshHz());
                    if (reason == null && !camPos.equals(CctvFeeds.renderingCamera())) {
                        texture = CctvFeeds.texture(camPos);
                    }
                }
                // Fit the 4:3 feed into the tile by trimming its sides (two side-by-side tiles are tall).
                float feedAspect = CctvFeeds.WIDTH / (float) CctvFeeds.HEIGHT;
                float tileAspect = tw / th;
                float u0 = 0, u1 = 1, v0 = 0, v1 = 1;
                if (tileAspect < feedAspect) {
                    float keep = tileAspect / feedAspect;
                    u0 = (1 - keep) / 2;
                    u1 = 1 - u0;
                } else if (tileAspect > feedAspect) {
                    float keep = feedAspect / tileAspect;
                    v0 = (1 - keep) / 2;
                    v1 = 1 - v0;
                }
                CctvPicture.draw(m, tx, ty, tx + tw, ty + th, 0, u0, v0, u1, v1,
                        tx / w, ty / h, (tx + tw) / w, (ty + th) / h, texture, bw, tube, 1f);
                String status = camera == null ? "NO SIGNAL" : texture < 0 ? (reason != null ? reason : "NO SIGNAL") : null;
                labels.add(new Tile(name, status, tx, ty, tw, th));
            }
        }
        drawLabels(matrices, consumers, labels, settings.overlay(), w, h);
        matrices.pop();
    }

    /** All cameras, or the current one in cycle mode. */
    private static List<BlockPos> shownCameras(CctvScreenBlockEntity screen, CctvScreenBlockEntity.Settings settings) {
        List<BlockPos> all = screen.getCameras();
        if (!settings.cycle() || all.size() <= 1) {
            return all;
        }
        long seconds = System.currentTimeMillis() / 1000L;
        int index = (int) ((seconds / settings.cycleSeconds()) % all.size());
        return List.of(all.get(index));
    }

    private record Tile(String name, String status, float x, float y, float w, float h) {
    }

    private static void drawLabels(MatrixStack matrices, VertexConsumerProvider consumers, List<Tile> tiles,
                                   boolean overlay, float w, float h) {
        TextRenderer font = MinecraftClient.getInstance().textRenderer;
        // Overlay text size follows the glass: ~1/14 of its height per line, smaller on a grid.
        boolean grid = tiles.size() > 2;
        float scale = h / (grid ? 150f : 110f);
        for (Tile tile : tiles) {
            matrices.push();
            matrices.translate(tile.x(), tile.y(), -0.02f);
            matrices.scale(scale, scale, scale);
            Matrix4f m = matrices.peek().getPositionMatrix();
            float innerW = tile.w() / scale;
            float innerH = tile.h() / scale;
            if (overlay && !tile.name().isEmpty()) {
                text(font, tile.name(), 3, innerH - 11, m, consumers, 0);
            }
            if (tile.status() != null) {
                text(font, tile.status(), (innerW - font.getWidth(tile.status())) / 2f, innerH / 2f - 4, m, consumers,
                        0x99000000);
            }
            matrices.pop();
        }
        if (overlay && !tiles.isEmpty() && !tiles.get(0).name().isEmpty()) {
            matrices.push();
            matrices.translate(0, 0, -0.02f);
            matrices.scale(scale, scale, scale);
            String clock = clock();
            text(font, clock, w / scale - font.getWidth(clock) - 3, 3, matrices.peek().getPositionMatrix(), consumers, 0);
            matrices.pop();
        }
    }

    private static void text(TextRenderer font, String text, float x, float y, Matrix4f m,
                             VertexConsumerProvider consumers, int background) {
        font.draw(text, x, y, 0xFFFFFFFF, true, m, consumers, TextRenderer.TextLayerType.POLYGON_OFFSET,
                background, LightmapTextureManager.MAX_LIGHT_COORDINATE);
    }

    private static String clock() {
        LocalTime t = LocalTime.now();
        return String.format("%02d:%02d:%02d", t.getHour(), t.getMinute(), t.getSecond());
    }

    @Override
    public int getRenderDistance() {
        return 64;
    }
}
