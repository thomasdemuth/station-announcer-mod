package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.mtraddon.dispatch.StreetNamerItem;
import com.stationannouncer.mtraddon.dispatch.Streets;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.Heightmap;
import org.joml.Matrix4f;

/**
 * Street Namer, client half: opens its screen and draws the points being clicked as an
 * amber line along the block tops (with a rubber band to the block under the crosshair),
 * and the street being edited while its screen is open.
 */
@Environment(EnvType.CLIENT)
public final class StreetsClient {
    /** The street whose screen is open (XZ points), drawn at the ground; null = none. */
    static volatile List<double[]> editing;

    private static final float R = 0.06f;

    private StreetsClient() {
    }

    public static void register() {
        Streets.NEW_SCREEN_OPENER = (hand, points) -> MinecraftClient.getInstance().setScreen(new StreetNamerScreen(hand, points));
        ClientPlayNetworking.registerGlobalReceiver(Streets.EDIT_S2C, (client, handler, buf, responseSender) -> {
            Hand hand = buf.readBoolean() ? Hand.OFF_HAND : Hand.MAIN_HAND;
            String id = buf.readString(32);
            String name = buf.readString(256);
            String kind = buf.readString(16);
            int n = buf.readVarInt();
            if (n < 0 || n > 4096) {
                return;
            }
            List<double[]> pts = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                pts.add(new double[] {buf.readFloat(), buf.readFloat()});
            }
            client.execute(() -> {
                client.setScreen(new StreetNamerScreen(hand, id, name, kind, n));
                editing = pts;
            });
        });
        WorldRenderEvents.AFTER_ENTITIES.register(StreetsClient::render);
    }

    private static void render(WorldRenderContext context) {
        MinecraftClient mc = MinecraftClient.getInstance();
        PlayerEntity player = mc.player;
        ClientWorld world = context.world();
        MatrixStack matrices = context.matrixStack();
        VertexConsumerProvider consumers = OverlayBuffers.get();
        if (player == null || world == null || matrices == null || consumers == null) {
            return;
        }
        List<Vec3d> line = new ArrayList<>();
        List<double[]> edit = editing;
        if (edit != null) {
            for (double[] p : edit) {
                int top = world.getTopY(Heightmap.Type.MOTION_BLOCKING, (int) Math.floor(p[0]), (int) Math.floor(p[1]));
                line.add(new Vec3d(p[0], top + 0.08, p[1]));
            }
        } else {
            ItemStack stack = player.getMainHandStack().getItem() instanceof StreetNamerItem ? player.getMainHandStack()
                    : player.getOffHandStack().getItem() instanceof StreetNamerItem ? player.getOffHandStack() : null;
            if (stack == null) {
                return;
            }
            for (BlockPos pos : StreetNamerItem.blocks(stack)) {
                line.add(new Vec3d(pos.getX() + 0.5, pos.getY() + 1.08, pos.getZ() + 0.5));
            }
            if (mc.crosshairTarget != null && mc.crosshairTarget.getType() == HitResult.Type.BLOCK && !line.isEmpty()) {
                BlockPos target = ((BlockHitResult) mc.crosshairTarget).getBlockPos();
                line.add(new Vec3d(target.getX() + 0.5, target.getY() + 1.08, target.getZ() + 0.5));
            }
        }
        if (line.isEmpty()) {
            return;
        }
        Vec3d camera = context.camera().getPos();
        matrices.push();
        matrices.translate(-camera.x, -camera.y, -camera.z);
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        VertexConsumer buffer = consumers.getBuffer(RenderLayer.getDebugQuads());
        int last = edit == null && line.size() > 1 && mc.crosshairTarget instanceof BlockHitResult ? line.size() - 2 : line.size() - 1;
        for (int i = 0; i < line.size(); i++) {
            Vec3d p = line.get(i);
            if (i <= last) {
                post(matrix, buffer, p);
            }
            if (i + 1 < line.size()) {
                boolean band = i + 1 > last;
                flat(matrix, buffer, p, line.get(i + 1), band ? 0.55f : 1f);
            }
        }
        matrices.pop();
    }

    /** A flat ribbon lying on the ground from a to b, both windings. */
    private static void flat(Matrix4f m, VertexConsumer b, Vec3d a, Vec3d c, float alpha) {
        Vec3d d = c.subtract(a);
        double len = Math.hypot(d.x, d.z);
        if (len < 1e-3) {
            return;
        }
        Vec3d side = new Vec3d(-d.z / len * R * 1.6, 0, d.x / len * R * 1.6);
        quad(m, b, a.add(side), c.add(side), c.subtract(side), a.subtract(side), alpha);
        quad(m, b, a.subtract(side), c.subtract(side), c.add(side), a.add(side), alpha);
    }

    /** A short upright marker at a clicked point. */
    private static void post(Matrix4f m, VertexConsumer b, Vec3d p) {
        Vec3d top = p.add(0, 0.9, 0);
        for (Vec3d side : new Vec3d[] {new Vec3d(R, 0, 0), new Vec3d(0, 0, R)}) {
            quad(m, b, p.add(side), top.add(side), top.subtract(side), p.subtract(side), 1f);
            quad(m, b, p.subtract(side), top.subtract(side), top.add(side), p.add(side), 1f);
        }
    }

    private static void quad(Matrix4f m, VertexConsumer b, Vec3d p1, Vec3d p2, Vec3d p3, Vec3d p4, float alpha) {
        int a = Math.round(alpha * 255);
        for (Vec3d p : new Vec3d[] {p1, p2, p3, p4}) {
            b.vertex(m, (float) p.x, (float) p.y, (float) p.z).color(255, 176, 40, a).next();
        }
    }
}
