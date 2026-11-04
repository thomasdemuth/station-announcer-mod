package com.stationannouncer.client.mtr;

import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.client.render.QuadLines;
import com.stationannouncer.mtr.ItemArchBridgeCreator;
import com.stationannouncer.mtr.SweepGeometry;
import com.stationannouncer.client.render.GhostBlocks;
import net.minecraft.client.world.ClientWorld;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.BlockRenderManager;
import net.minecraft.client.render.model.BakedModel;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.EmptyBlockView;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Draws a picked arch before it is built: the picked track (cyan, arrow at
 * the first node) and every block Build would place as a see-through,
 * full-bright ghost — while the arch panel is open or the tool is held.
 * Same technique as the sweeper's ghost: only unburied faces, nearest first.
 */
@Environment(EnvType.CLIENT)
public final class ArchGhostRenderer {
    private static final int MAX_DRAW = 16000;
    private static final float ALPHA = 0.75f;
    private static final Direction[] FACES = {Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH,
            Direction.WEST, Direction.EAST, null};

    private static List<ArchPreview.Cell> visible = List.of();
    private static Map<BlockPos, BlockState> lookup = Map.of();
    private static int builtFor = -1;
    private static Vec3d builtAt = Vec3d.ZERO;

    private ArchGhostRenderer() {
    }

    static boolean shouldShow(MinecraftClient client) {
        if (ArchPreview.track() == null || client.player == null) {
            return false;
        }
        return client.currentScreen instanceof ArchScreen
                || client.player.getMainHandStack().getItem() instanceof ItemArchBridgeCreator
                || client.player.getOffHandStack().getItem() instanceof ItemArchBridgeCreator;
    }

    public static void render(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        VertexConsumerProvider consumers = OverlayBuffers.get();
        if (consumers == null || !shouldShow(client)) {
            return;
        }
        ArchPreview.update();
        Vec3d cam = context.camera().getPos();
        MatrixStack matrices = context.matrixStack();
        prepare(cam);
        if (visible.isEmpty()) {
            return;
        }
        ClientWorld world = client.world;
        if (world == null) {
            return;
        }
        RenderLayer layer = RenderLayer.getEntityTranslucent(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
        VertexConsumer ghost = GhostBlocks.faded(consumers.getBuffer(layer), ALPHA, matrices);
        BlockRenderManager brm = client.getBlockRenderManager();
        Random random = Random.create();
        for (ArchPreview.Cell cell : visible) {
            BlockState state = cell.state();
            BakedModel model = brm.getModel(state);
            BlockPos pos = cell.pos();
            matrices.push();
            matrices.translate(pos.getX() - cam.x, pos.getY() - cam.y, pos.getZ() - cam.z);
            MatrixStack.Entry entry = matrices.peek();
            for (Direction face : FACES) {
                if (face != null && covered(pos.offset(face))) {
                    continue;
                }
                random.setSeed(42L);
                for (BakedQuad quad : model.getQuads(state, face, random)) {
                    GhostBlocks.quad(world, ghost, entry, state, pos, quad, 0.85f, 0.95f, 1f);
                }
            }
            matrices.pop();
        }
        if (consumers instanceof VertexConsumerProvider.Immediate immediate) {
            immediate.draw(layer);
        }
    }

    private static boolean covered(BlockPos neighbour) {
        BlockState n = lookup.get(neighbour);
        return n != null && n.isOpaqueFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN);
    }

    private static void prepare(Vec3d cam) {
        if (builtFor == ArchPreview.version() && builtAt.squaredDistanceTo(cam) < 16) {
            return;
        }
        builtFor = ArchPreview.version();
        builtAt = cam;
        List<ArchPreview.Cell> cells = ArchPreview.ghost();
        Map<BlockPos, BlockState> map = new HashMap<>(cells.size() * 2);
        for (ArchPreview.Cell c : cells) {
            map.put(c.pos(), c.state());
        }
        lookup = map;
        List<ArchPreview.Cell> open = new ArrayList<>();
        for (ArchPreview.Cell c : cells) {
            for (Direction d : Direction.values()) {
                if (!covered(c.pos().offset(d))) {
                    open.add(c);
                    break;
                }
            }
        }
        if (open.size() > MAX_DRAW) {
            open.sort((a, b) -> Double.compare(a.pos().getSquaredDistance(cam), b.pos().getSquaredDistance(cam)));
            open = new ArrayList<>(open.subList(0, MAX_DRAW));
        }
        visible = open;
    }

    /** The picked track: a bar just above the rail, with an arrow at the first node. */
    public static void renderTrack(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        VertexConsumerProvider consumers = OverlayBuffers.get();
        SweepGeometry.Polyline track = ArchPreview.track();
        if (consumers == null || track == null || track.size() < 2 || !shouldShow(client)) {
            return;
        }
        Vec3d cam = context.camera().getPos();
        MatrixStack matrices = context.matrixStack();
        VertexConsumer quads = consumers.getBuffer(RenderLayer.getDebugQuads());
        matrices.push();
        matrices.translate(-cam.x, -cam.y, -cam.z);
        Matrix4f m = matrices.peek().getPositionMatrix();
        for (int i = 1; i < track.size(); i++) {
            seg(m, quads, track.x[i - 1], track.y[i - 1] + 0.15, track.z[i - 1], track.x[i], track.y[i] + 0.15, track.z[i]);
        }
        double[] a = track.at(0), b = track.at(Math.min(2.0, track.length()));
        double dx = b[0] - a[0], dz = b[2] - a[2], len = Math.sqrt(dx * dx + dz * dz);
        if (len > 1e-6) {
            dx /= len;
            dz /= len;
            double tipX = a[0] + dx * 1.5, tipZ = a[2] + dz * 1.5, y = a[1] + 0.15;
            double px = -dz, pz = dx;
            seg(m, quads, tipX, y, tipZ, tipX - dx * 0.7 + px * 0.5, y, tipZ - dz * 0.7 + pz * 0.5);
            seg(m, quads, tipX, y, tipZ, tipX - dx * 0.7 - px * 0.5, y, tipZ - dz * 0.7 - pz * 0.5);
        }
        matrices.pop();
    }

    private static void seg(Matrix4f m, VertexConsumer quads, double x1, double y1, double z1, double x2, double y2, double z2) {
        QuadLines.segment(m, quads, x1, y1, z1, x2, y2, z2, 0.04, 0.25f, 0.85f, 1f);
    }
}
