package com.stationannouncer.client.mtr;

import com.stationannouncer.mtr.SignalBlock;
import com.stationannouncer.mtr.SignalBlockEntity;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.RotationAxis;
import com.stationannouncer.client.render.QuadLines;
import org.joml.Matrix4f;

/**
 * Draws a signal: mounting hardware, housing, lamps and the timer plate.
 *
 * <p>Frame: after the turn the viewer stands on local -Z and the viewer's left
 * is local +X; lengths are model pixels (1/16 block), origin at the block's
 * bottom centre. The head is laid out along a lamp axis {@code u} (up when
 * vertical, toward the viewer's left when horizontal) and across it {@code v}.
 * All boxes are drawn first, then the lamps and the plate text on a canvas:
 * a text draw switches render layer and would cut a held quad buffer short.</p>
 *
 * <p>Lamps are square, like the LED "pixel" units: a dark square when out; lit,
 * a bright square with a paler core. On a pole (mount POLE) the head stands in
 * front of the pole, which the block model draws, on two clamp straps. A post
 * or drop rod that meets a pole (or a pole-carrying marker or signal) above or
 * below runs straight into it, at the pole's 2 px gauge, without a foot plate;
 * one on the far side of the head (a marker above a floor signal) is carried
 * on to the head too. A vertical head's timer plate hangs under it on a strap.</p>
 */
@Environment(EnvType.CLIENT)
public class SignalRenderer implements BlockEntityRenderer<SignalBlockEntity> {
    private static final float PX = 1.0f / 16.0f;
    /** Canvas units per model pixel (64 per block, like the other painted blocks). */
    private static final float CANVAS = 4.0f;

    private static final int HOUSING = 0x1C1D20;
    private static final int HOOD = 0x0C0C0E;
    private static final int STEEL = 0x55595F;
    /** The pole finish (pids_pole texture), so posts and clamps match a pole beside them. */
    private static final int POLE = 0x252528;
    /** Half the pole gauge in pixels. */
    private static final float POLE_R = 1.0f;
    private static final int PLATE = 0xE8E4D4;
    private static final int INK = 0xFF141414;

    private static final int[] LIT = {0xFFFF2A1E, 0xFFFFC21A, 0xFF27F06A};
    private static final int[] CORE = {0xFFFFB0A0, 0xFFFFF0B0, 0xFFC8FFD8};
    private static final int[] DARK = {0xFF3A0D0B, 0xFF3A2C08, 0xFF0A3016};
    private static final int LUNAR_LIT = 0xFFF2F6FF;
    private static final int LUNAR_DARK = 0xFF2A2C30;

    /** One lamp: place on the lamp axis, radius, which head colour it is, and which head (0 top, 1 bottom, 2 lunar). */
    private record Lamp(float u, float radius, int color, int head) {
    }

    @Override
    public void render(SignalBlockEntity entity, float tickDelta, MatrixStack matrices,
                       VertexConsumerProvider vertexConsumers, int light, int overlay) {
        BlockState state = entity.getCachedState();
        if (!(state.getBlock() instanceof SignalBlock block)) {
            return;
        }
        drawRoute(entity, matrices, vertexConsumers);
        Direction facing = state.get(SignalBlock.FACING);
        SignalBlock.Mount mount = state.get(SignalBlock.MOUNT);
        boolean horizontal = state.get(SignalBlock.HORIZONTAL);
        int result = entity.getResult();
        boolean bound = SignalEngine.bound(result);
        int top = SignalEngine.top(result);
        int bottom = SignalEngine.bottom(result);
        boolean lunar = SignalEngine.lunar(result);
        boolean timer = entity.getMode() != SignalEngine.MODE_NONE;

        // ---- layout ----
        boolean dwarf = block.kind == SignalEngine.KIND_DWARF;
        boolean home = block.kind == SignalEngine.KIND_HOME;
        float radius = dwarf ? 0.9f : 1.35f; // half the lamp square
        float pitch = dwarf ? 2.3f : 3.5f;
        java.util.List<Lamp> lamps = new java.util.ArrayList<>(8);
        // Lamp axis runs from +u (green) to -u; built from 0 downward, centred afterwards.
        float u = 0;
        for (int color = SignalEngine.GREEN; color >= SignalEngine.RED; color--) {
            lamps.add(new Lamp(u, radius, color, 0));
            u -= pitch;
        }
        if (home) {
            u -= 1.2f;
            for (int color = SignalEngine.GREEN; color >= SignalEngine.RED; color--) {
                lamps.add(new Lamp(u, radius, color, 1));
                u -= pitch;
            }
        }
        if (timer) {
            lamps.add(new Lamp(u + pitch - radius - 1.5f, 0.8f, 0, 2));
        }
        float pad = 1.1f;
        float uMax = lamps.get(0).u() + radius + pad;
        Lamp last = lamps.get(lamps.size() - 1);
        float uMin = last.u() - last.radius() - pad;
        float shift = -(uMax + uMin) / 2.0f;
        float half = (uMax - uMin) / 2.0f;
        float across = radius + pad;
        float depth = dwarf ? 1.5f : 2.0f;

        // Head centre, in pixels from the block's bottom centre; on a pole the head stands in front of it.
        float halfHeight = horizontal ? across : half;
        float hz = mount == SignalBlock.Mount.POLE ? -(POLE_R + 0.9f + depth) : 0.0f;
        net.minecraft.world.World world = entity.getWorld();
        boolean poleBelow = world != null && carriesPole(world.getBlockState(entity.getPos().down()));
        boolean poleAbove = world != null && carriesPole(world.getBlockState(entity.getPos().up()));
        // A vertical head's timer plate hangs under it (on a floor signal the head stands higher to make room).
        boolean plateUnder = timer && !horizontal;
        float cy = switch (mount) {
            case FLOOR -> dwarf ? halfHeight + 0.5f + (plateUnder ? 3.8f : 0.0f)
                    : Math.max(halfHeight + (plateUnder ? 4.4f : 3.0f), horizontal ? 11.0f : 0.0f);
            case CEILING -> 16.0f - halfHeight - (dwarf ? 0.5f : 2.5f);
            default -> 8.0f;
        };

        float shade = shade(light, tickDelta);
        int housing = 0xFF000000 | tint(HOUSING, shade);
        int hood = 0xFF000000 | tint(HOOD, shade);
        int steel = 0xFF000000 | tint(STEEL, shade);
        int pole = 0xFF000000 | tint(POLE, shade);
        int plate = 0xFF000000 | tint(PLATE, shade);

        matrices.push();
        matrices.translate(0.5, 0.0, 0.5);
        matrices.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180.0f - SignalBlock.lensYaw(state)));

        // ---- boxes ----
        VertexConsumer buffer = vertexConsumers.getBuffer(CanvasPainter.layer());
        matrices.push();
        matrices.translate(0.0, 0.0, hz * PX);
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        float hx = horizontal ? half : across;
        float hy = horizontal ? across : half;
        box(buffer, matrix, -hx, cy - hy, -depth, hx, cy + hy, depth, housing);
        // A shallow visor over each lamp, proud of the face.
        for (Lamp lamp : lamps) {
            float lu = lamp.u() + shift;
            float lx = horizontal ? lu : 0;
            float ly = cy + (horizontal ? 0 : lu);
            float r = lamp.radius();
            box(buffer, matrix, lx - r - 0.25f, ly + r, -depth - 1.3f, lx + r + 0.25f, ly + r + 0.3f, -depth, hood);
        }
        float plateBottom = 0;
        float plateX = 0;
        float plateBack = -depth + 0.7f;
        if (timer) {
            // Timer plate: below a vertical head, beside the red end of a horizontal one, hung from the housing
            // on a short strap behind it so it never floats.
            if (horizontal) {
                plateX = -half - 3.3f;
                plateBottom = cy - 1.6f;
                box(buffer, matrix, -half - 0.35f, cy - 0.6f, plateBack, -half, cy + 0.6f, plateBack + 0.6f, steel);
            } else {
                plateBottom = cy - half - 3.6f;
                box(buffer, matrix, -0.6f, plateBottom + 3.2f, plateBack, 0.6f, cy - half, plateBack + 0.6f, steel);
            }
            box(buffer, matrix, plateX - 3.0f, plateBottom, -depth + 0.2f, plateX + 3.0f, plateBottom + 3.2f, plateBack, plate);
        }
        matrices.pop();
        matrix = matrices.peek().getPositionMatrix();
        switch (mount) {
            case FLOOR -> {
                if (cy - hy > 0.01f) {
                    if (poleBelow) {
                        // Standing on a pole: the post is the pole carried on up to the head.
                        box(buffer, matrix, -POLE_R, 0, -POLE_R, POLE_R, cy - hy, POLE_R, pole);
                    } else {
                        box(buffer, matrix, -0.9f, 0, -0.9f, 0.9f, cy - hy, 0.9f, steel);
                        box(buffer, matrix, -2.0f, 0, -2.0f, 2.0f, 0.5f, 2.0f, steel);
                    }
                }
                if (poleAbove && cy + hy < 16.0f) {
                    // A pole, marker or pole signal above: its pole comes down to the top of the head.
                    box(buffer, matrix, -POLE_R, cy + hy, -POLE_R, POLE_R, 16, POLE_R, pole);
                }
                float postFront = poleBelow ? -POLE_R : -0.9f;
                if (plateUnder && plateBack < postFront) {
                    // The plate is also bolted back to the post it hangs in front of.
                    float y = plateBottom + 1.6f;
                    box(buffer, matrix, -0.6f, y - 0.4f, plateBack, 0.6f, y + 0.4f, postFront, steel);
                }
            }
            case CEILING -> {
                if (poleAbove) {
                    box(buffer, matrix, -POLE_R, cy + hy, -POLE_R, POLE_R, 16, POLE_R, pole);
                } else {
                    box(buffer, matrix, -0.9f, cy + hy, -0.9f, 0.9f, 16, 0.9f, steel);
                    box(buffer, matrix, -2.0f, 15.5f, -2.0f, 2.0f, 16, 2.0f, steel);
                }
                if (poleBelow && cy - hy > 0.0f) {
                    // A pole, marker or pole signal below: its pole runs up to the bottom of the head.
                    box(buffer, matrix, -POLE_R, 0, -POLE_R, POLE_R, cy - hy, POLE_R, pole);
                }
            }
            case POLE -> {
                // Two straps from the back of the head round the pole (the pole itself is the block model).
                float back = hz + depth;
                float strap = Math.max(0.6f, Math.min(hy - 1.0f, 3.0f));
                for (float y : new float[]{cy + strap, cy - strap}) {
                    box(buffer, matrix, -0.7f, y - 0.5f, back, 0.7f, y + 0.5f, -POLE_R, steel);
                    box(buffer, matrix, -POLE_R - 0.35f, y - 0.65f, -POLE_R - 0.35f, POLE_R + 0.35f, y + 0.65f, POLE_R + 0.35f, steel);
                }
                if (plateUnder) {
                    // The timer plate under the head gets its own strap and clamp on the pole.
                    float y = plateBottom + 1.6f;
                    box(buffer, matrix, -0.6f, y - 0.4f, hz + plateBack, 0.6f, y + 0.4f, -POLE_R, steel);
                    box(buffer, matrix, -POLE_R - 0.35f, y - 0.55f, -POLE_R - 0.35f, POLE_R + 0.35f, y + 0.55f, POLE_R + 0.35f, steel);
                }
            }
            case WALL_LEFT -> {
                box(buffer, matrix, hx, cy - 0.8f, -0.8f, 8, cy + 0.8f, 0.8f, steel);
                box(buffer, matrix, 7.5f, cy - 2.2f, -2.2f, 8, cy + 2.2f, 2.2f, steel);
            }
            case WALL_RIGHT -> {
                box(buffer, matrix, -8, cy - 0.8f, -0.8f, -hx, cy + 0.8f, 0.8f, steel);
                box(buffer, matrix, -8, cy - 2.2f, -2.2f, -7.5f, cy + 2.2f, 2.2f, steel);
            }
            case WALL_BACK -> {
                box(buffer, matrix, -0.8f, cy - 0.8f, depth, 0.8f, cy + 0.8f, 8, steel);
                box(buffer, matrix, -2.2f, cy - 2.2f, 7.5f, 2.2f, cy + 2.2f, 8, steel);
            }
        }

        // ---- lamps and plate text, on a canvas over the face ----
        matrices.push();
        matrices.translate(0.0, 0.0, (hz - depth - 0.15f) * PX); // 0.009 block clear of the face
        matrices.scale(-PX / CANVAS, -PX / CANVAS, PX / CANVAS);
        CanvasPainter painter = new CanvasPainter(matrices, vertexConsumers).withFont(SignLayout.FONT);
        for (Lamp lamp : lamps) {
            float lu = lamp.u() + shift;
            float cxCanvas = -(horizontal ? lu : 0) * CANVAS;
            float cyCanvas = -(cy + (horizontal ? 0 : lu)) * CANVAS;
            float r = lamp.radius() * CANVAS;
            boolean on;
            int lit;
            int core;
            int dark;
            if (lamp.head() == 2) {
                on = bound && lunar;
                lit = LUNAR_LIT;
                core = 0xFFFFFFFF;
                dark = LUNAR_DARK;
            } else {
                int aspect = lamp.head() == 0 ? top : bottom;
                on = bound && aspect == lamp.color();
                lit = LIT[lamp.color()];
                core = CORE[lamp.color()];
                dark = DARK[lamp.color()];
            }
            // Square lamp: a black bezel, the lens, and when lit a pale core (canvas z: more negative = nearer).
            float bezel = Math.max(1.0f, r * 0.18f);
            painter.quad(cxCanvas - r - bezel, cyCanvas - r - bezel, cxCanvas + r + bezel, cyCanvas + r + bezel, 0.0f, 0xFF050506);
            painter.quad(cxCanvas - r, cyCanvas - r, cxCanvas + r, cyCanvas + r, -0.6f, on ? lit : dark);
            if (on) {
                float c = r * 0.5f;
                painter.quad(cxCanvas - c, cyCanvas - c, cxCanvas + c, cyCanvas + c, -1.2f, core);
            }
        }
        if (timer) {
            String letters = entity.getMode() == SignalEngine.MODE_ST ? "S" : "GT";
            int speed = SignalEngine.speedKmh(result);
            String text = speed > 0 ? letters + " " + speed : letters;
            float size = 9.0f;
            float width = painter.width(text, size);
            float fit = Math.min(1.0f, 22.0f / Math.max(1.0f, width));
            matrices.push();
            matrices.translate(-plateX * CANVAS - width * fit / 2.0f, -(plateBottom + 3.2f) * CANVAS + 2.6f, 0.8f);
            matrices.scale(fit, 1.0f, 1.0f);
            painter.text(text, 0.0f, 0.0f, size, INK);
            matrices.pop();
        }
        matrices.pop();
        matrices.pop();
    }

    /**
     * Holding the MTR brush or a signal item: the block this signal guards, as a line along its rails in the aspect's colour, and a
     * leader from the signal to where it is bound - a signal bound to the wrong track shows at a glance.
     */
    private static void drawRoute(SignalBlockEntity entity, MatrixStack matrices, VertexConsumerProvider consumers) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || !showsBlocks(client.player.getMainHandStack())
                && !showsBlocks(client.player.getOffHandStack())) {
            return;
        }
        // What is wrong with it, in words above the signal (text first: no vertex consumer is held across it).
        String problem = switch (entity.getProblem()) {
            case SignalEngine.PROBLEM_NO_TRACK -> "No track within 5 blocks: not working";
            case SignalEngine.PROBLEM_LINK_GONE -> "Its linked track is gone: not working";
            case SignalEngine.PROBLEM_SAME_SPOT -> "Same spot as another signal";
            case SignalEngine.PROBLEM_NO_SIGNAL_AHEAD -> "No signal ahead: guards a short block only";
            default -> null;
        };
        if (problem != null) {
            // Drawn by the overlay pass (SwitchOrbs), through everything: a label inside a block entity pass is
            // dimmed by the world's light and hidden by trains.
            net.minecraft.util.math.BlockPos at = entity.getPos();
            com.stationannouncer.client.mtr.points.SwitchOrbs.label(at.getX() + 0.5, at.getY() + 1.9, at.getZ() + 0.5,
                    problem, true);
        }
        long[] route = entity.getRoute();
        if (route.length < 2) {
            return;
        }
        int top = SignalEngine.top(entity.getResult());
        int argb = top == SignalEngine.RED ? 0xFFFF3B30 : top == SignalEngine.YELLOW ? 0xFFFFC21A : 0xFF27F06A;
        float r = (argb >> 16 & 0xFF) / 255.0f;
        float g = (argb >> 8 & 0xFF) / 255.0f;
        float b = (argb & 0xFF) / 255.0f;
        org.mtr.mod.client.MinecraftClientData data = org.mtr.mod.client.MinecraftClientData.getInstance();
        net.minecraft.util.math.BlockPos pos = entity.getPos();
        VertexConsumer buffer = consumers.getBuffer(net.minecraft.client.render.RenderLayer.getDebugQuads());
        Matrix4f matrix = matrices.peek().getPositionMatrix();
        double lift = 0.25;
        boolean first = true;
        for (int i = 0; i + 1 < route.length; i++) {
            org.mtr.core.data.Position a = position(route[i]);
            org.mtr.core.data.Position c = position(route[i + 1]);
            var exits = data.positionsToRail.get(a);
            org.mtr.core.data.Rail rail = exits == null ? null : exits.get(c);
            if (rail == null) {
                return;
            }
            double length = rail.railMath.getLength();
            double s0 = i == 0 ? Math.min(length, entity.getRouteFrom()) : 0;
            double s1 = i + 2 == route.length ? Math.min(length, entity.getRouteTo()) : length;
            int steps = Math.max(1, (int) Math.ceil((s1 - s0) / 1.5));
            org.mtr.core.tool.Vector previous = null;
            for (int k = 0; k <= steps; k++) {
                org.mtr.core.tool.Vector point = SignalEngine.point(rail, a, s0 + (s1 - s0) * k / steps);
                double x = point.x - pos.getX();
                double y = point.y - pos.getY() + lift;
                double z = point.z - pos.getZ();
                if (first) {
                    QuadLines.segment(matrix, buffer, 0.5, 0.5, 0.5, x, y, z, 0.03, r, g, b);
                    QuadLines.box(matrix, buffer, x - 0.25, y - 0.25, z - 0.25, x + 0.25, y + 0.25, z + 0.25, 0.03, r, g, b);
                    first = false;
                }
                if (previous != null) {
                    QuadLines.segment(matrix, buffer, previous.x - pos.getX(), previous.y - pos.getY() + lift,
                            previous.z - pos.getZ(), x, y, z, 0.06, r, g, b);
                }
                previous = point;
            }
            if (i + 2 == route.length && previous != null) {
                double x = previous.x - pos.getX();
                double y = previous.y - pos.getY() + lift;
                double z = previous.z - pos.getZ();
                QuadLines.segment(matrix, buffer, x, y - 0.3, z, x, y + 1.2, z, 0.06, r, g, b);
            }
        }
    }

    /** The MTR brush, or any signal item (a signal, the signal pole, the point machine): the blocks show while it is held. */
    public static boolean holdsSignalTool(net.minecraft.entity.player.PlayerEntity player) {
        return player != null && (showsBlocks(player.getMainHandStack()) || showsBlocks(player.getOffHandStack()));
    }

    private static boolean showsBlocks(net.minecraft.item.ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        if (stack.isOf(org.mtr.mod.Items.BRUSH.get().data)) {
            return true;
        }
        if (stack.getItem() instanceof net.minecraft.item.BlockItem item) {
            net.minecraft.block.Block block = item.getBlock();
            return block instanceof com.stationannouncer.mtr.SignalBlock || block == com.stationannouncer.mtr.Signals.POLE
                    || block instanceof com.stationannouncer.mtr.PointMachineBlock;
        }
        return false;
    }

    private static org.mtr.core.data.Position position(long packed) {
        return new org.mtr.core.data.Position(net.minecraft.util.math.BlockPos.unpackLongX(packed),
                net.minecraft.util.math.BlockPos.unpackLongY(packed), net.minecraft.util.math.BlockPos.unpackLongZ(packed));
    }

    /** Something whose 2 px pole a post can run into: an upright pole, a pole-mounted signal, a pole marker. */
    private static boolean carriesPole(BlockState state) {
        if (com.stationannouncer.block.PoleBlock.isUprightPole(state)) {
            return true;
        }
        if (state.getBlock() instanceof SignalBlock) {
            return state.get(SignalBlock.MOUNT) == SignalBlock.Mount.POLE;
        }
        if (state.getBlock() instanceof com.stationannouncer.mtr.StopMarkerBlock) {
            return state.get(com.stationannouncer.mtr.StopMarkerBlock.MOUNT) != com.stationannouncer.mtr.StopMarkerBlock.Mount.WALL;
        }
        return state.isOf(com.stationannouncer.mtr.MtrStationDecor.PIDS_POLE);
    }

    private static void box(VertexConsumer buffer, Matrix4f matrix, float x1, float y1, float z1,
                            float x2, float y2, float z2, int argb) {
        CanvasPainter.box(buffer, matrix, x1 * PX, y1 * PX, z1 * PX, x2 * PX, y2 * PX, z2 * PX, argb);
    }

    private static float shade(int light, float tickDelta) {
        float block = LightmapTextureManager.getBlockLightCoordinates(light) / 15.0f;
        float sky = LightmapTextureManager.getSkyLightCoordinates(light) / 15.0f;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.world != null) {
            sky *= client.world.getSkyBrightness(tickDelta);
        }
        return 0.35f + 0.65f * Math.max(block, sky);
    }

    private static int tint(int rgb, float shade) {
        int r = Math.round((rgb >> 16 & 0xFF) * shade);
        int g = Math.round((rgb >> 8 & 0xFF) * shade);
        int b = Math.round((rgb & 0xFF) * shade);
        return r << 16 | g << 8 | b;
    }

    @Override
    public boolean rendersOutsideBoundingBox(SignalBlockEntity blockEntity) {
        return true; // a home signal's two heads are taller than one block
    }

    @Override
    public int getRenderDistance() {
        return 160;
    }
}
