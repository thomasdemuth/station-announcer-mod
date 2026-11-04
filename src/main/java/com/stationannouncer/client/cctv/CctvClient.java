package com.stationannouncer.client.cctv;

import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.cctv.Cctv;
import com.stationannouncer.cctv.CctvCameraBlockEntity;
import com.stationannouncer.cctv.CctvLinkItem;
import com.stationannouncer.cctv.CctvScreenBlockEntity;
import com.stationannouncer.client.render.QuadLines;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRendererFactories;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Util;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.chunk.WorldChunk;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

/** Client side of CCTV: renderers, the picture shader, brush screens and the link beams. */
@Environment(EnvType.CLIENT)
public final class CctvClient {
    private CctvClient() {
    }

    private static final int SCAN_CHUNKS = 6;
    private static final List<CctvScreenBlockEntity> SCREENS = new ArrayList<>();
    private static long scannedAt;
    private static ChunkPos scannedFrom;

    public static void init() {
        BlockEntityRendererFactories.register(Cctv.SCREEN_BLOCK_ENTITY, context -> new CctvScreenRenderer());
        BlockEntityRendererFactories.register(Cctv.CAMERA_BLOCK_ENTITY, context -> new CctvCameraRenderer());
        CctvPicture.registerShader();
        Cctv.OPEN_SCREEN = be -> {
            MinecraftClient client = MinecraftClient.getInstance();
            if (be instanceof CctvCameraBlockEntity camera) {
                client.setScreen(new CctvCameraScreen(camera));
            } else if (be instanceof CctvScreenBlockEntity screen) {
                client.setScreen(new CctvMonitorScreen(screen));
            }
        };
        WorldRenderEvents.AFTER_ENTITIES.register(CctvClient::renderLinks);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            CctvFeeds.clear();
            SCREENS.clear();
        }));
    }

    /** While the CCTV Link is held: a beam from every monitor to each of its cameras, the selection boxed. */
    private static void renderLinks(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (CctvFeeds.isRendering() || client.player == null || client.world == null) {
            return;
        }
        ItemStack held = client.player.getMainHandStack();
        if (!(held.getItem() instanceof CctvLinkItem)) {
            held = client.player.getOffHandStack();
            if (!(held.getItem() instanceof CctvLinkItem)) {
                return;
            }
        }
        rescan(client.world, client.player.getChunkPos());
        MatrixStack ms = context.matrixStack();
        Vec3d cam = context.camera().getPos();
        VertexConsumerProvider consumers = OverlayBuffers.get();
        if (consumers == null) {
            return;
        }
        VertexConsumer vc = consumers.getBuffer(RenderLayer.getDebugQuads());
        ms.push();
        ms.translate(-cam.x, -cam.y, -cam.z);
        Matrix4f m = ms.peek().getPositionMatrix();
        float pulse = 0.75f + 0.25f * (float) Math.sin(Util.getMeasuringTimeMs() / 220.0);
        for (CctvScreenBlockEntity screen : SCREENS) {
            Vec3d from = Vec3d.ofCenter(screen.getPos());
            for (BlockPos camera : screen.getCameras()) {
                Vec3d to = Vec3d.ofCenter(camera);
                QuadLines.segment(m, vc, from.x, from.y, from.z, to.x, to.y, to.z, 0.035,
                        0.35f * pulse, 0.85f * pulse, 1.0f * pulse);
            }
        }
        BlockPos selected = CctvLinkItem.selected(held);
        if (selected != null) {
            QuadLines.box(m, vc, selected.getX() - 0.02, selected.getY() - 0.02, selected.getZ() - 0.02,
                    selected.getX() + 1.02, selected.getY() + 1.02, selected.getZ() + 1.02, 0.025,
                    1.0f, 0.85f * pulse, 0.2f);
        }
        ms.pop();
    }

    private static void rescan(ClientWorld world, ChunkPos center) {
        long now = Util.getMeasuringTimeMs();
        if (now - scannedAt < 250 && center.equals(scannedFrom)) {
            return;
        }
        scannedAt = now;
        scannedFrom = center;
        SCREENS.clear();
        for (int dx = -SCAN_CHUNKS; dx <= SCAN_CHUNKS; dx++) {
            for (int dz = -SCAN_CHUNKS; dz <= SCAN_CHUNKS; dz++) {
                WorldChunk chunk = world.getChunkManager().getWorldChunk(center.x + dx, center.z + dz);
                if (chunk == null) {
                    continue;
                }
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    if (be instanceof CctvScreenBlockEntity screen && !screen.getCameras().isEmpty()) {
                        SCREENS.add(screen);
                    }
                }
            }
        }
    }

    /** Dev rig: {@code #cctv-open x y z}, {@code #cctv-view heading tilt fov} (open camera screen), {@code #cctv-close}. */
    public static void devHook(MinecraftClient client, String cmd) {
        String[] a = cmd.trim().split("\\s+");
        try {
            if (a[0].equals("#cctv-open") && a.length >= 4 && client.world != null) {
                BlockPos pos = new BlockPos(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
                BlockEntity be = client.world.getBlockEntity(pos);
                if (be != null) {
                    Cctv.OPEN_SCREEN.accept(be);
                }
            } else if (a[0].equals("#cctv-view") && a.length >= 4 && client.currentScreen instanceof CctvCameraScreen screen) {
                screen.devSet(Integer.parseInt(a[1]), Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            } else if (a[0].equals("#cctv-close")) {
                client.setScreen(null);
            }
        } catch (RuntimeException e) {
            com.stationannouncer.StationAnnouncer.LOGGER.warn("cctv dev hook failed: {}", cmd, e);
        }
    }
}
