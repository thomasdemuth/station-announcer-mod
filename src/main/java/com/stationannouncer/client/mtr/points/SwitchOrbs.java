package com.stationannouncer.client.mtr.points;

import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.client.render.QuadLines;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.Util;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.tool.Vector;

import java.util.ArrayList;
import java.util.List;

/**
 * A small orb beside every switch, shown while the MTR brush is held: brush-click it to open the switch's settings
 * ({@link SwitchScreen}). Also draws the track a setting means, in its colour, while that screen is open.
 */
@Environment(EnvType.CLIENT)
public final class SwitchOrbs {
    /** Colour of each way through a switch, in the screen and on the track: blue, orange, purple. */
    public static final int[] BRANCH_COLOURS = {0xFF4FC3F7, 0xFFFFB74D, 0xFFCE93D8};
    private static final double ORB_RADIUS = 0.22;
    private static final double HIT_RADIUS = 0.4;
    private static final double REACH = 8;
    private static final double PREVIEW_LENGTH = 30;

    /** What the open screen wants highlighted: the switch and one way through it (-1 = none). */
    static Points previewPoints;
    static int previewBranch = -1;

    private SwitchOrbs() {
    }

    public static void register() {
        WorldRenderEvents.AFTER_ENTITIES.register(SwitchOrbs::render);
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!world.isClient || hand != Hand.MAIN_HAND || !holdsBrush(player)) {
                return ActionResult.PASS;
            }
            double blockDistance = hit.getPos().distanceTo(player.getEyePos());
            return open(player, blockDistance) ? ActionResult.FAIL : ActionResult.PASS;
        });
        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (!world.isClient || hand != Hand.MAIN_HAND || !holdsBrush(player)) {
                return TypedActionResult.pass(stack);
            }
            // Reached when the block click passed: never through the block under the crosshair.
            double reach = REACH;
            if (MinecraftClient.getInstance().crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult block
                    && block.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
                reach = Math.min(reach, block.getPos().distanceTo(player.getEyePos()));
            }
            return open(player, reach) ? TypedActionResult.fail(stack) : TypedActionResult.pass(stack);
        });
    }

    /** Dev rig: opens the settings of the switch nearest a point. */
    public static void devOpen(double x, double y, double z) {
        List<Points> all = new ArrayList<>();
        PointsState.forEach(all::add);
        Points best = null;
        double bestDistance = Double.MAX_VALUE;
        for (Points points : all) {
            double d = Math.pow(points.position.getX() - x, 2) + Math.pow(points.position.getY() - y, 2) + Math.pow(points.position.getZ() - z, 2);
            if (d < bestDistance) {
                bestDistance = d;
                best = points;
            }
        }
        if (best != null) {
            MinecraftClient.getInstance().setScreen(new SwitchScreen(best));
        }
    }

    static boolean holdsBrush(PlayerEntity player) {
        return player != null && player.getMainHandStack().isOf(org.mtr.mod.Items.BRUSH.get().data);
    }

    /** Opens the settings of the orb the player looks at, if it is nearer than {@code limit}. */
    private static boolean open(PlayerEntity player, double limit) {
        Points points = aimed(player, Math.min(limit, REACH));
        if (points == null) {
            return false;
        }
        MinecraftClient.getInstance().setScreen(new SwitchScreen(points));
        return true;
    }

    private static Points aimed(PlayerEntity player, double limit) {
        Vec3d eye = player.getEyePos();
        Vec3d look = player.getRotationVec(1.0f);
        Points best = null;
        double bestDistance = limit;
        List<Points> all = new ArrayList<>();
        PointsState.forEach(all::add);
        for (Points points : all) {
            Vec3d orb = orb(points);
            Vec3d to = orb.subtract(eye);
            double along = to.dotProduct(look);
            if (along <= 0 || along >= bestDistance) {
                continue;
            }
            if (to.subtract(look.multiply(along)).lengthSquared() <= HIT_RADIUS * HIT_RADIUS) {
                best = points;
                bestDistance = along;
            }
        }
        return best;
    }

    /** Where a switch's orb floats: beside the toe, on the side away from the diverging tracks, waist high. */
    static Vec3d orb(Points points) {
        double fx = points.angle.cos;
        double fz = points.angle.sin;
        double rx = -fz;
        double rz = fx;
        double side = 0;
        Position node = points.position;
        for (int i = 0; i < points.exits.size(); i++) {
            Position end = points.getExitEnd(i);
            side += (end.getX() - node.getX()) * rx + (end.getZ() - node.getZ()) * rz;
        }
        double away = side > 0 ? -1 : 1;
        return new Vec3d(node.getX() + 0.5 + fx * 1.5 + rx * away * 2.4, node.getY() + 1.1,
                node.getZ() + 0.5 + fz * 1.5 + rz * away * 2.4);
    }

    /** Index of the straightest way (the "normal" one) and a short name for every way: Straight / Left / Right. */
    public static String[] branchNames(Points points) {
        int count = points.exits.size();
        double[] lateral = new double[count];
        int straightest = 0;
        double best = Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            Vector at = SignalEngine.point(points.exits.get(i), points.position, 0);
            Rail rail = points.exits.get(i);
            Vector out = SignalEngine.point(rail, points.position, Math.min(12, rail.railMath.getLength()));
            double dx = out.x - at.x;
            double dz = out.z - at.z;
            double forward = Math.max(1.0e-3, dx * points.angle.cos + dz * points.angle.sin);
            lateral[i] = (dx * -points.angle.sin + dz * points.angle.cos) / forward;
            if (Math.abs(lateral[i]) < best) {
                best = Math.abs(lateral[i]);
                straightest = i;
            }
        }
        String[] names = new String[count];
        for (int i = 0; i < count; i++) {
            if (i == straightest) {
                names[i] = "Straight";
                continue;
            }
            String name = lateral[i] > lateral[straightest] ? "Right" : "Left";
            // Two ways off the same side: the sharper one says so.
            for (int k = 0; k < count; k++) {
                if (k != i && k != straightest && (lateral[k] > lateral[straightest]) == (lateral[i] > lateral[straightest])
                        && Math.abs(lateral[i] - lateral[straightest]) > Math.abs(lateral[k] - lateral[straightest])) {
                    name += " (sharp)";
                }
            }
            names[i] = name;
        }
        return names;
    }

    private static void render(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        PlayerEntity player = client.player;
        boolean brush = holdsBrush(player);
        Points preview = previewPoints;
        if (client.currentScreen instanceof SwitchScreen == false) {
            previewPoints = null;
            preview = null;
        }
        boolean tools = com.stationannouncer.client.mtr.SignalRenderer.holdsSignalTool(player);
        if (!brush && preview == null && !tools) {
            LABELS.clear();
            return;
        }
        VertexConsumerProvider consumers = OverlayBuffers.get();
        if (consumers == null) {
            LABELS.clear();
            return;
        }
        MatrixStack ms = context.matrixStack();
        Vec3d cam = context.camera().getPos();
        VertexConsumer vc = consumers.getBuffer(RenderLayer.getDebugQuads());
        ms.push();
        ms.translate(-cam.x, -cam.y, -cam.z);
        Matrix4f m = ms.peek().getPositionMatrix();
        float pulse = 0.8f + 0.2f * (float) Math.sin(Util.getMeasuringTimeMs() / 260.0);

        if (brush) {
            Points aimed = aimed(player, REACH);
            List<Points> all = new ArrayList<>();
            PointsState.forEach(all::add);
            for (Points points : all) {
                Vec3d orb = orb(points);
                if (orb.squaredDistanceTo(cam) > 64 * 64) {
                    continue;
                }
                int colour = BRANCH_COLOURS[Math.min(points.target, BRANCH_COLOURS.length - 1)];
                boolean moving = points.current != points.target && points.getThrowProgress(System.currentTimeMillis()) < 1;
                float bright = moving ? 0.6f + 0.4f * (float) Math.abs(Math.sin(Util.getMeasuringTimeMs() / 120.0)) : pulse;
                double radius = points == aimed ? ORB_RADIUS * 1.35 : ORB_RADIUS;
                octahedron(m, vc, orb.x, orb.y, orb.z, radius, colour, bright);
                // A thin stem down to the ballast, so it reads as belonging to the switch.
                QuadLines.segment(m, vc, orb.x, orb.y - radius, orb.z, orb.x, points.position.getY() + 0.1, orb.z, 0.02,
                        0.55f, 0.55f, 0.6f);
            }
        }
        if (preview != null && previewBranch >= 0 && previewBranch < preview.exits.size()) {
            Rail rail = preview.exits.get(previewBranch);
            int colour = BRANCH_COLOURS[Math.min(previewBranch, BRANCH_COLOURS.length - 1)];
            float r = (colour >> 16 & 255) / 255f;
            float g = (colour >> 8 & 255) / 255f;
            float b = (colour & 255) / 255f;
            double length = Math.min(PREVIEW_LENGTH, rail.railMath.getLength());
            Vector last = SignalEngine.point(rail, preview.position, 0);
            for (double s = 1; s <= length + 0.01; s += 1) {
                Vector next = SignalEngine.point(rail, preview.position, Math.min(s, length));
                QuadLines.segment(m, vc, last.x, last.y + 0.3, last.z, next.x, next.y + 0.3, next.z, 0.09,
                        r * pulse, g * pulse, b * pulse);
                last = next;
            }
        }
        ms.pop();
        if (brush || tools) {
            speedLabels(cam);
        }
        drawLabels(context, ms, consumers, cam);
    }

    /** A sign to draw this frame: black letters on a bright plate, always on top, the same size at any distance. */
    private record Label(double x, double y, double z, String text, boolean warning) {
    }

    private static final List<Label> LABELS = new ArrayList<>();

    /** Queues a sign for this frame (render thread; the signal renderer calls it for problems). */
    public static void label(double x, double y, double z, String text, boolean warning) {
        if (LABELS.size() < 256) {
            LABELS.add(new Label(x, y, z, text, warning));
        }
    }

    /**
     * Draws and forgets the queued signs: every plate first (our own quads, flushed with the depth test off so
     * nothing hides them), then the letters with no background of their own. A text background is added to the
     * buffer AFTER its glyphs and, see-through, paints over them - that was the unreadable first version.
     */
    private static void drawLabels(WorldRenderContext context, MatrixStack ms, VertexConsumerProvider consumers, Vec3d cam) {
        if (LABELS.isEmpty()) {
            return;
        }
        net.minecraft.client.font.TextRenderer font = MinecraftClient.getInstance().textRenderer;
        // Furthest first, so a near sign covers a far one; signs at the same spot step upward.
        LABELS.sort((p, q) -> Double.compare(cam.squaredDistanceTo(q.x, q.y, q.z), cam.squaredDistanceTo(p.x, p.y, p.z)));
        double[] lifts = new double[LABELS.size()];
        float[] scales = new float[LABELS.size()];
        for (int i = 0; i < LABELS.size(); i++) {
            Label label = LABELS.get(i);
            double distance = Math.sqrt(cam.squaredDistanceTo(label.x, label.y, label.z));
            // The same size on screen from 5 blocks out: letters about 1/40 of the view height.
            scales[i] = (float) (0.035 * Math.max(1.0, distance / 5.0));
            int stacked = 0;
            for (int k = 0; k < i; k++) {
                Label other = LABELS.get(k);
                if (Math.abs(other.x - label.x) < 3 && Math.abs(other.z - label.z) < 3 && Math.abs(other.y - label.y) < 1) {
                    stacked++;
                }
            }
            lifts[i] = stacked * 13 * scales[i];
        }
        // What the pass drew so far keeps its depth test; only the plates go through everything.
        VertexConsumerProvider.Immediate immediate = consumers instanceof VertexConsumerProvider.Immediate im ? im : null;
        if (immediate != null) {
            immediate.draw(RenderLayer.getDebugQuads());
        }
        VertexConsumer vc = consumers.getBuffer(RenderLayer.getDebugQuads());
        for (int i = 0; i < LABELS.size(); i++) {
            Label label = LABELS.get(i);
            float half = font.getWidth(label.text) / 2.0f + 4;
            ms.push();
            ms.translate(label.x - cam.x, label.y + lifts[i] - cam.y, label.z - cam.z);
            ms.multiply(context.camera().getRotation());
            ms.scale(-scales[i], -scales[i], scales[i]);
            Matrix4f m = ms.peek().getPositionMatrix();
            // A dark rim, then the bright plate.
            plate(m, vc, -half - 1, -4, half + 1, 12, 0.05f, 0.05f, 0.06f);
            if (label.warning) {
                plate(m, vc, -half, -3, half, 11, 1.0f, 0.62f, 0.10f);
            } else {
                plate(m, vc, -half, -3, half, 11, 1.0f, 0.90f, 0.30f);
            }
            ms.pop();
        }
        if (immediate != null) {
            com.mojang.blaze3d.systems.RenderSystem.disableDepthTest();
            immediate.draw(RenderLayer.getDebugQuads());
            com.mojang.blaze3d.systems.RenderSystem.enableDepthTest();
        }
        for (int i = 0; i < LABELS.size(); i++) {
            Label label = LABELS.get(i);
            ms.push();
            ms.translate(label.x - cam.x, label.y + lifts[i] - cam.y, label.z - cam.z);
            ms.multiply(context.camera().getRotation());
            ms.scale(-scales[i], -scales[i], scales[i]);
            font.draw(label.text, -font.getWidth(label.text) / 2.0f, 0.0f, 0xFF000000, false, ms.peek().getPositionMatrix(),
                    consumers, net.minecraft.client.font.TextRenderer.TextLayerType.SEE_THROUGH, 0, 0xF000F0);
            ms.pop();
        }
        LABELS.clear();
    }

    private static void plate(Matrix4f m, VertexConsumer vc, float x0, float y0, float x1, float y1, float r, float g, float b) {
        vertex(m, vc, x0, y0, 0, r, g, b);
        vertex(m, vc, x0, y1, 0, r, g, b);
        vertex(m, vc, x1, y1, 0, r, g, b);
        vertex(m, vc, x1, y0, 0, r, g, b);
    }

    /** One curve / switch speed limit to show: where, and km/h. */
    private record Limit(double x, double y, double z, int kmh) {
    }

    private static List<Limit> limits = List.of();
    private static long limitsAt;
    private static Vec3d limitsFrom = Vec3d.ZERO;

    /**
     * The speed limit of every curve and switch near the camera, as a number over the track (text only, after all
     * quads). The list is rebuilt once a second or after moving 8 blocks: it walks every rail the client knows.
     */
    private static void speedLabels(Vec3d cam) {
        var settings = com.stationannouncer.client.mtr.PointsClient.CURVES;
        if (!settings.enabled()) {
            return;
        }
        long now = Util.getMeasuringTimeMs();
        if (now - limitsAt > 1_000 || limitsFrom.squaredDistanceTo(cam) > 64) {
            limitsAt = now;
            limitsFrom = cam;
            List<Limit> found = new ArrayList<>();
            try {
                org.mtr.mod.client.MinecraftClientData data = org.mtr.mod.client.MinecraftClientData.getInstance();
                Position near = new Position((long) Math.floor(cam.x), (long) Math.floor(cam.y), (long) Math.floor(cam.z));
                java.util.Set<Rail> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                for (var from : data.positionsToRail.entrySet()) {
                    for (var to : from.getValue().entrySet()) {
                        Rail rail = to.getValue();
                        if (!rail.closeTo(near, 56) || !seen.add(rail)) {
                            continue;
                        }
                        int kmh = com.stationannouncer.mtraddon.signal.CurveSpeed.limitKmh(rail, data, settings);
                        if (kmh <= 0) {
                            continue;
                        }
                        Vector middle = SignalEngine.point(rail, from.getKey(), rail.railMath.getLength() / 2);
                        found.add(new Limit(middle.x, middle.y, middle.z, kmh));
                    }
                }
            } catch (RuntimeException ignored) {
                // MTR's client data changed under us: try again next second
            }
            limits = found;
        }
        for (Limit limit : limits) {
            if (cam.squaredDistanceTo(limit.x, limit.y, limit.z) <= 56 * 56) {
                label(limit.x, limit.y + 1.3, limit.z, limit.kmh + " km/h", false);
            }
        }
    }

    /** A small diamond "orb" from debug quads (each face a triangle with a doubled corner). */
    private static void octahedron(Matrix4f m, VertexConsumer vc, double x, double y, double z, double r, int colour, float bright) {
        float cr = (colour >> 16 & 255) / 255f * bright;
        float cg = (colour >> 8 & 255) / 255f * bright;
        float cb = (colour & 255) / 255f * bright;
        double[][] ring = {{r, 0}, {0, r}, {-r, 0}, {0, -r}};
        for (int i = 0; i < 4; i++) {
            double[] a = ring[i];
            double[] b = ring[(i + 1) % 4];
            for (int up = -1; up <= 1; up += 2) {
                float shade = up > 0 ? 1.0f : 0.7f;
                float side = i % 2 == 0 ? 1.0f : 0.85f;
                float k = shade * side;
                vertex(m, vc, x + a[0], y, z + a[1], cr * k, cg * k, cb * k);
                vertex(m, vc, x + b[0], y, z + b[1], cr * k, cg * k, cb * k);
                vertex(m, vc, x, y + up * r * 1.3, z, cr * k, cg * k, cb * k);
                vertex(m, vc, x, y + up * r * 1.3, z, cr * k, cg * k, cb * k);
                // and the back face, so it shows from every side
                vertex(m, vc, x, y + up * r * 1.3, z, cr * k, cg * k, cb * k);
                vertex(m, vc, x, y + up * r * 1.3, z, cr * k, cg * k, cb * k);
                vertex(m, vc, x + b[0], y, z + b[1], cr * k, cg * k, cb * k);
                vertex(m, vc, x + a[0], y, z + a[1], cr * k, cg * k, cb * k);
            }
        }
    }

    private static void vertex(Matrix4f m, VertexConsumer vc, double x, double y, double z, float r, float g, float b) {
        vc.vertex(m, (float) x, (float) y, (float) z).color(r, g, b, 1.0f).next();
    }
}
