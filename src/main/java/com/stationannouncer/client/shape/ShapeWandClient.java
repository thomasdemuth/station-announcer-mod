package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.ShapeBlock;
import com.stationannouncer.block.shape.ShapeEdits;
import com.stationannouncer.block.shape.ShapeWandItem;
import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.client.render.QuadLines;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

/**
 * The Shape Wand's selection and modes, all in world pixels (blocks × 16):
 * <ul>
 * <li>Box — two corners; a selection drawn flat on a surface is pulled out or pushed in by a depth;</li>
 * <li>Push / pull — one click takes the whole flat face under the crosshair;</li>
 * <li>Outline — corner points clicked on one plane (in the air too, once the plane is set), closed by
 * clicking the first point again, then given a depth;</li>
 * <li>Paint — one click takes a flat face to repaint.</li>
 * </ul>
 * Right-click in the air opens the menu; sneak + right-click in the air steps to the next mode.
 */
@Environment(EnvType.CLIENT)
public final class ShapeWandClient {
    static final int MODE_BOX = 0;
    static final int MODE_FACE = 1;
    static final int MODE_OUTLINE = 2;
    static final int MODE_PAINT = 3;
    static final int MODE_BEAM = 4;
    static final int MODE_BRUSH = 5;
    static final String[] MODES = {"Box", "Push / pull", "Outline", "Paint", "Beam", "Brush"};

    static int mode = MODE_BOX;
    private static Block texture = Blocks.SMOOTH_STONE;
    private static boolean texturePicked;
    static int depth = 2;
    static int kind = ShapeEdits.BOX;
    static int slope;
    static int round = ShapeEdits.ROUND_AUTO;
    /** Beam: how wide it is across, in pixels (its height out of the surface is {@link #depth}). */
    static int width = 4;
    /** Brush: radius in pixels, ball or cube, and what a click does (fill, carve, paint). */
    static int radius = 4;
    static boolean square;
    static int brushOp = ShapeEdits.FILL;

    // box
    private static int[] first;
    private static int[] second;
    /** The face the selection was started on: which way "out" is. */
    private static Direction side = Direction.UP;

    // push / pull and paint: the surface pixel clicked, the face found from it, its outline for the overlay
    private static int[] seed;
    private static ShapeEdits.Face face;
    private static float[] faceLines;

    // outline: plane across lineAxis at linePlane, corner points (u, v)
    private static int lineAxis;
    private static int linePlane;
    private static final List<int[]> points = new ArrayList<>();
    private static boolean closed;

    private ShapeWandClient() {
    }

    static void register() {
        ShapeWandItem.CLICK = ShapeWandClient::click;
        ShapeWandItem.USE_AIR = ShapeWandClient::air;
        WorldRenderEvents.AFTER_ENTITIES.register(ShapeWandClient::render);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(ShapeWandClient::clear));
    }

    static void clear() {
        first = null;
        second = null;
        seed = null;
        face = null;
        faceLines = null;
        points.clear();
        closed = false;
    }

    /** Is there something for the menu's actions to act on in the current mode? */
    static boolean complete() {
        return switch (mode) {
            case MODE_BOX, MODE_BEAM -> first != null && second != null;
            case MODE_BRUSH -> false;
            case MODE_OUTLINE -> closed && points.size() >= 3;
            default -> face != null;
        };
    }

    static Block texture() {
        return texture;
    }

    /** One line saying what is selected (or what to do next), for the menu. */
    static String describe() {
        switch (mode) {
            case MODE_BOX -> {
                if (!complete()) {
                    return first == null ? "Right-click two corners" : "Right-click the opposite corner";
                }
                int[] size = size();
                return size[0] + " × " + size[1] + " × " + size[2] + " pixels (east–west × height × north–south)";
            }
            case MODE_BEAM -> {
                if (!complete()) {
                    return first == null ? "Right-click the two ends of the beam" : "Right-click the other end";
                }
                int[] size = size();
                double length = Math.sqrt(size[0] * (double) size[0] + size[1] * (double) size[1] + size[2] * (double) size[2]);
                return "Beam " + Math.round(length) + " pixels long, at any angle";
            }
            case MODE_BRUSH -> {
                return "Every right-click on a block " + (brushOp == ShapeEdits.FILL ? "adds" : brushOp == ShapeEdits.CARVE ? "removes"
                        : "repaints") + " a " + (square ? "cube" : "ball") + " there";
            }
            case MODE_OUTLINE -> {
                if (!complete()) {
                    return points.isEmpty() ? "Right-click corner points on a surface" : points.size()
                            + " points · click the first point again to close";
                }
                return "Outline of " + points.size() + " points";
            }
            default -> {
                return face == null ? "Right-click a flat face" : "Face " + face.w + " × " + face.h + " pixels, "
                        + face.bits.cardinality() + " in all";
            }
        }
    }

    /** True when the Depth slider applies (always, except a box that already has three sizes). */
    static boolean usesDepth() {
        if (mode == MODE_BRUSH) {
            return false;
        }
        if (mode != MODE_BOX) {
            return true;
        }
        if (!complete()) {
            return false;
        }
        int[] size = size();
        return size[0] == 0 || size[1] == 0 || size[2] == 0;
    }

    static void setMode(int next) {
        mode = next;
        MinecraftClient client = MinecraftClient.getInstance();
        message(client, Text.translatable("msg.station_announcer.shape.mode", MODES[mode]));
    }

    /** The nearest pixel-grid point to where the crosshair hit. */
    private static int[] vertex(Vec3d hit) {
        return new int[]{(int) Math.round(hit.x * 16), (int) Math.round(hit.y * 16), (int) Math.round(hit.z * 16)};
    }

    private static Block textureOf(World world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (state.getBlock() instanceof ShapeBlock) {
            return ShapeBlock.data(world, pos).material();
        }
        return ShapeEdits.wholeBlock(state, world, pos) ? state.getBlock() : null;
    }

    private static void click(ItemUsageContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        World world = context.getWorld();
        if (context.getPlayer() != null && context.getPlayer().isSneaking()) {
            BlockState state = world.getBlockState(context.getBlockPos());
            Block picked = state.getBlock() instanceof ShapeBlock ? ShapeBlock.data(world, context.getBlockPos()).material()
                    : state.getBlock();
            if (!picked.getDefaultState().isAir()) {
                texture = picked;
                texturePicked = true;
                message(client, Text.translatable("msg.station_announcer.shape.material", picked.getName()));
            }
            return;
        }
        Vec3d hit = context.getHitPos();
        int[] v = vertex(hit);
        int axis = context.getSide().getAxis().ordinal();
        switch (mode) {
            case MODE_BOX -> {
                if (first == null || second != null) {
                    first = v;
                    second = null;
                    side = context.getSide();
                    autoTexture(world, context.getBlockPos());
                    message(client, Text.translatable("msg.station_announcer.shape.corner"));
                } else {
                    second = v;
                    client.setScreen(new ShapeWandScreen());
                }
            }
            case MODE_BEAM -> {
                if (first == null || second != null) {
                    first = v;
                    second = null;
                    side = context.getSide();
                    autoTexture(world, context.getBlockPos());
                    message(client, Text.translatable("msg.station_announcer.shape.corner"));
                } else if (v[0] != first[0] || v[1] != first[1] || v[2] != first[2]) {
                    second = v;
                    client.setScreen(new ShapeWandScreen());
                }
            }
            case MODE_BRUSH -> {
                if (brushOp == ShapeEdits.FILL) {
                    autoTexture(world, context.getBlockPos());
                }
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeByte(brushOp);
                buf.writeByte(ShapeEdits.REGION_BALL);
                buf.writeInt(v[0]);
                buf.writeInt(v[1]);
                buf.writeInt(v[2]);
                buf.writeByte(radius);
                buf.writeBoolean(square);
                buf.writeIdentifier(Registries.BLOCK.getId(texture));
                ClientPlayNetworking.send(ShapeEdits.EDIT_C2S, buf);
            }
            case MODE_OUTLINE -> {
                if (points.isEmpty() || closed) {
                    points.clear();
                    closed = false;
                    side = context.getSide();
                    lineAxis = axis;
                    linePlane = v[axis];
                    autoTexture(world, context.getBlockPos());
                }
                point(client, v[ShapeEdits.U[lineAxis]], v[ShapeEdits.V[lineAxis]]);
            }
            default -> {
                int[] p = {(int) Math.floor(hit.x * 16), (int) Math.floor(hit.y * 16), (int) Math.floor(hit.z * 16)};
                p[axis] = context.getSide().getDirection() == Direction.AxisDirection.POSITIVE ? v[axis] - 1 : v[axis];
                if (pick(world, p, context.getSide())) {
                    client.setScreen(new ShapeWandScreen());
                } else {
                    message(client, Text.translatable("msg.station_announcer.shape.no_face"));
                }
            }
        }
    }

    private static void autoTexture(World world, BlockPos pos) {
        if (!texturePicked) {
            Block auto = textureOf(world, pos);
            if (auto != null) {
                texture = auto;
            }
        }
    }

    /** Adds an outline corner, or closes the outline when it lands on the first one. */
    private static void point(MinecraftClient client, int u, int v) {
        if (points.size() >= 3 && Math.abs(points.get(0)[0] - u) <= 2 && Math.abs(points.get(0)[1] - v) <= 2) {
            closed = true;
            client.setScreen(new ShapeWandScreen());
            return;
        }
        if (points.size() >= ShapeEdits.MAX_POINTS) {
            return;
        }
        if (!points.isEmpty()) {
            int[] last = points.get(points.size() - 1);
            if (last[0] == u && last[1] == v) {
                return;
            }
        }
        points.add(new int[]{u, v});
        message(client, Text.translatable("msg.station_announcer.shape.point", points.size()));
    }

    private static boolean pick(World world, int[] pixel, Direction dir) {
        ShapeEdits.Face found = ShapeEdits.face(world, pixel[0], pixel[1], pixel[2], dir);
        if (found == null) {
            return false;
        }
        seed = pixel;
        face = found;
        side = dir;
        faceLines = edges(found);
        return true;
    }

    /** Right-click in the air: an outline corner on the outline's plane, else the menu; with sneak, the next mode. */
    private static void air() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) {
            return;
        }
        if (client.player.isSneaking()) {
            setMode((mode + 1) % MODES.length);
            return;
        }
        if (mode == MODE_OUTLINE && !points.isEmpty() && !closed) {
            int[] at = onPlane(client);
            if (at != null) {
                point(client, at[0], at[1]);
            }
            return;
        }
        client.setScreen(new ShapeWandScreen());
    }

    /** Where the crosshair's line meets the outline's plane (u, v in pixels), or null. */
    private static int[] onPlane(MinecraftClient client) {
        Vec3d eye = client.player.getCameraPosVec(1f);
        Vec3d look = client.player.getRotationVec(1f);
        double[] e = {eye.x, eye.y, eye.z};
        double[] l = {look.x, look.y, look.z};
        if (Math.abs(l[lineAxis]) < 1e-4) {
            return null;
        }
        double t = (linePlane / 16.0 - e[lineAxis]) / l[lineAxis];
        if (t <= 0 || t > 64) {
            return null;
        }
        int ua = ShapeEdits.U[lineAxis];
        int va = ShapeEdits.V[lineAxis];
        return new int[]{(int) Math.round((e[ua] + l[ua] * t) * 16), (int) Math.round((e[va] + l[va] * t) * 16)};
    }

    private static void message(MinecraftClient client, Text text) {
        if (client.player != null) {
            client.player.sendMessage(text, true);
        }
    }

    /** Size of the box selection in pixels per axis (0 = flat on that axis). */
    static int[] size() {
        return new int[]{Math.abs(first[0] - second[0]), Math.abs(first[1] - second[1]), Math.abs(first[2] - second[2])};
    }

    private static boolean outward() {
        return side.getDirection() == Direction.AxisDirection.POSITIVE;
    }

    /**
     * The box an edit covers, {lo x,y,z, hi x,y,z} in pixels: the selection, with every flat axis
     * given {@link #depth} — outward from the clicked face when filling, into it otherwise.
     */
    static int[] box(boolean out) {
        int[] box = new int[6];
        for (int i = 0; i < 3; i++) {
            int lo = Math.min(first[i], second[i]);
            int hi = Math.max(first[i], second[i]);
            if (lo == hi) {
                boolean up = side.getAxis().ordinal() != i || outward();
                if (out == up) {
                    hi = lo + depth;
                } else {
                    lo = hi - depth;
                }
            }
            box[i] = lo;
            box[i + 3] = hi;
        }
        return box;
    }

    static void send(int op) {
        if (!complete()) {
            return;
        }
        boolean out = op == ShapeEdits.FILL;
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeByte(op);
        switch (mode) {
            case MODE_BOX -> {
                buf.writeByte(ShapeEdits.REGION_BOX);
                for (int value : box(out)) {
                    buf.writeInt(value);
                }
                buf.writeByte(kind);
                buf.writeByte(kind == ShapeEdits.ROUND ? round : slope);
            }
            case MODE_BEAM -> {
                buf.writeByte(ShapeEdits.REGION_BEAM);
                for (int value : first) {
                    buf.writeInt(value);
                }
                for (int value : second) {
                    buf.writeInt(value);
                }
                buf.writeByte(width);
                buf.writeByte(depth);
                buf.writeByte((out ? side : side.getOpposite()).getId());
            }
            case MODE_OUTLINE -> {
                buf.writeByte(ShapeEdits.REGION_OUTLINE);
                buf.writeByte(lineAxis);
                boolean up = out == outward();
                buf.writeInt(up ? linePlane : linePlane - depth);
                buf.writeInt(up ? linePlane + depth : linePlane);
                buf.writeByte(points.size());
                for (int[] p : points) {
                    buf.writeInt(p[0]);
                    buf.writeInt(p[1]);
                }
            }
            default -> {
                buf.writeByte(ShapeEdits.REGION_FACE);
                buf.writeInt(seed[0]);
                buf.writeInt(seed[1]);
                buf.writeInt(seed[2]);
                buf.writeByte(side.getId());
                buf.writeByte(depth);
                buf.writeBoolean(out);
            }
        }
        buf.writeIdentifier(Registries.BLOCK.getId(texture));
        ClientPlayNetworking.send(ShapeEdits.EDIT_C2S, buf);
        // the face has moved or changed: what was found is stale
        if (mode == MODE_FACE || mode == MODE_PAINT) {
            seed = null;
            face = null;
            faceLines = null;
        }
    }

    static void undo() {
        ClientPlayNetworking.send(ShapeEdits.UNDO_C2S, PacketByteBufs.create());
    }

    /**
     * Dev rig: {@code #wand box ax ay az bx by bz} · {@code #wand face x y z direction} (the surface
     * pixel) · {@code #wand paint x y z direction} · {@code #wand outline axis plane direction u v u v …}
     * set a selection in pixels and open the menu.
     */
    public static void dev(String[] a) {
        MinecraftClient client = MinecraftClient.getInstance();
        int[] n = new int[a.length - 2];
        for (int i = 0; i < n.length; i++) {
            n[i] = Integer.parseInt(a[i + 2]);
        }
        clear();
        switch (a[1]) {
            case "face", "paint" -> {
                mode = a[1].equals("face") ? MODE_FACE : MODE_PAINT;
                if (client.world != null) {
                    pick(client.world, new int[]{n[0], n[1], n[2]}, Direction.byId(n[3]));
                }
            }
            case "beam" -> {
                mode = MODE_BEAM;
                first = new int[]{n[0], n[1], n[2]};
                second = new int[]{n[3], n[4], n[5]};
                side = Direction.byId(n[6]);
            }
            case "brush" -> mode = MODE_BRUSH;
            case "outline" -> {
                mode = MODE_OUTLINE;
                lineAxis = n[0];
                linePlane = n[1];
                side = Direction.byId(n[2]);
                for (int i = 3; i + 1 < n.length; i += 2) {
                    points.add(new int[]{n[i], n[i + 1]});
                }
                closed = true;
            }
            default -> {
                mode = MODE_BOX;
                first = new int[]{n[0], n[1], n[2]};
                second = new int[]{n[3], n[4], n[5]};
                side = Direction.UP;
            }
        }
        client.setScreen(new ShapeWandScreen());
    }

    /** The outline of a face as line pieces {u0, v0, u1, v1, …} in pixels: where a pixel of it meets one that is not. */
    private static float[] edges(ShapeEdits.Face f) {
        List<Float> out = new ArrayList<>();
        for (int j = 0; j <= f.h; j++) {
            int start = -1;
            for (int i = 0; i <= f.w; i++) {
                boolean edge = i < f.w && bit(f, i, j) != bit(f, i, j - 1);
                if (edge && start < 0) {
                    start = i;
                } else if (!edge && start >= 0) {
                    out.add((float) (f.u0 + start));
                    out.add((float) (f.v0 + j));
                    out.add((float) (f.u0 + i));
                    out.add((float) (f.v0 + j));
                    start = -1;
                }
            }
        }
        for (int i = 0; i <= f.w; i++) {
            int start = -1;
            for (int j = 0; j <= f.h; j++) {
                boolean edge = j < f.h && bit(f, i, j) != bit(f, i - 1, j);
                if (edge && start < 0) {
                    start = j;
                } else if (!edge && start >= 0) {
                    out.add((float) (f.u0 + i));
                    out.add((float) (f.v0 + start));
                    out.add((float) (f.u0 + i));
                    out.add((float) (f.v0 + j));
                    start = -1;
                }
            }
        }
        if (out.size() > 4 * 3000) {
            // a very ragged face: its bounds are enough
            return new float[]{f.u0, f.v0, f.u0 + f.w, f.v0, f.u0 + f.w, f.v0, f.u0 + f.w, f.v0 + f.h,
                    f.u0 + f.w, f.v0 + f.h, f.u0, f.v0 + f.h, f.u0, f.v0 + f.h, f.u0, f.v0};
        }
        float[] lines = new float[out.size()];
        for (int i = 0; i < lines.length; i++) {
            lines[i] = out.get(i);
        }
        return lines;
    }

    private static boolean bit(ShapeEdits.Face f, int i, int j) {
        return i >= 0 && j >= 0 && i < f.w && j < f.h && f.bits.get(j * f.w + i);
    }

    /** A line on the plane across {@code axis} at {@code plane} (blocks), between (u, v) points in pixels. */
    private static void planeLine(Matrix4f m, VertexConsumer b, int axis, double plane, double u0, double v0, double u1, double v1,
                                  float r, float g, float bl) {
        double[] p = new double[3];
        double[] q = new double[3];
        p[axis] = plane;
        q[axis] = plane;
        p[ShapeEdits.U[axis]] = u0 / 16.0;
        p[ShapeEdits.V[axis]] = v0 / 16.0;
        q[ShapeEdits.U[axis]] = u1 / 16.0;
        q[ShapeEdits.V[axis]] = v1 / 16.0;
        QuadLines.segment(m, b, p[0], p[1], p[2], q[0], q[1], q[2], 0.006, r, g, bl);
    }

    private static void render(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || !(client.player.getMainHandStack().getItem() instanceof ShapeWandItem
                || com.stationannouncer.client.axiom.VirtualTools.shapeWand())) {
            return;
        }
        MatrixStack matrices = context.matrixStack();
        VertexConsumerProvider consumers = OverlayBuffers.get();
        if (matrices == null || consumers == null) {
            return;
        }
        Vec3d camera = context.camera().getPos();
        matrices.push();
        matrices.translate(-camera.x, -camera.y, -camera.z);
        Matrix4f m = matrices.peek().getPositionMatrix();
        VertexConsumer b = consumers.getBuffer(RenderLayer.getDebugQuads());
        double lift = 0.012 * (outward() ? 1 : -1);
        if (mode == MODE_BOX && first != null) {
            int[] other = second;
            if (other == null) {
                HitResult target = client.crosshairTarget;
                other = target instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? vertex(hit.getPos()) : first;
            }
            double e = 0.004;
            boolean done = second != null;
            QuadLines.box(m, b, Math.min(first[0], other[0]) / 16.0 - e, Math.min(first[1], other[1]) / 16.0 - e,
                    Math.min(first[2], other[2]) / 16.0 - e, Math.max(first[0], other[0]) / 16.0 + e,
                    Math.max(first[1], other[1]) / 16.0 + e, Math.max(first[2], other[2]) / 16.0 + e, 0.006,
                    1f, done ? 0.69f : 0.85f, done ? 0.16f : 0.4f);
            double k = 0.03;
            QuadLines.box(m, b, first[0] / 16.0 - k, first[1] / 16.0 - k, first[2] / 16.0 - k, first[0] / 16.0 + k,
                    first[1] / 16.0 + k, first[2] / 16.0 + k, 0.005, 1f, 1f, 1f);
        } else if (mode == MODE_BEAM && first != null) {
            int[] other = second;
            if (other == null) {
                HitResult target = client.crosshairTarget;
                other = target instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK ? vertex(hit.getPos()) : first;
            }
            double[] f = ShapeEdits.beamFrame(first, other, side);
            if (f != null) {
                boolean done = second != null;
                boolean centred = f[10] != 0;
                double w = width / 2.0, h0 = centred ? -depth / 2.0 : 0, h1 = centred ? depth / 2.0 : depth;
                // the four long edges and the two end frames
                double[][] corner = new double[4][];
                for (int i = 0; i < 4; i++) {
                    double a = (i == 0 || i == 3) ? -w : w, o = i < 2 ? h0 : h1;
                    corner[i] = new double[]{(first[0] + f[3] * a + f[6] * o) / 16.0, (first[1] + f[4] * a + f[7] * o) / 16.0,
                            (first[2] + f[5] * a + f[8] * o) / 16.0};
                }
                double lx = f[0] * f[9] / 16.0, ly = f[1] * f[9] / 16.0, lz = f[2] * f[9] / 16.0;
                float g = done ? 0.69f : 0.85f, bl = done ? 0.16f : 0.4f;
                for (int i = 0; i < 4; i++) {
                    double[] p = corner[i], q = corner[(i + 1) % 4];
                    QuadLines.segment(m, b, p[0], p[1], p[2], p[0] + lx, p[1] + ly, p[2] + lz, 0.006, 1f, g, bl);
                    QuadLines.segment(m, b, p[0], p[1], p[2], q[0], q[1], q[2], 0.006, 1f, g, bl);
                    QuadLines.segment(m, b, p[0] + lx, p[1] + ly, p[2] + lz, q[0] + lx, q[1] + ly, q[2] + lz, 0.006, 1f, g, bl);
                }
            }
            double k = 0.03;
            QuadLines.box(m, b, first[0] / 16.0 - k, first[1] / 16.0 - k, first[2] / 16.0 - k, first[0] / 16.0 + k,
                    first[1] / 16.0 + k, first[2] / 16.0 + k, 0.005, 1f, 1f, 1f);
        } else if (mode == MODE_BRUSH) {
            HitResult target = client.crosshairTarget;
            if (target instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK) {
                int[] at = vertex(hit.getPos());
                double r = radius / 16.0;
                QuadLines.box(m, b, at[0] / 16.0 - r, at[1] / 16.0 - r, at[2] / 16.0 - r, at[0] / 16.0 + r, at[1] / 16.0 + r,
                        at[2] / 16.0 + r, 0.005, brushOp == ShapeEdits.CARVE ? 1f : 0.35f, brushOp == ShapeEdits.CARVE ? 0.35f : 0.8f,
                        brushOp == ShapeEdits.PAINT ? 1f : 0.3f);
            }
        } else if ((mode == MODE_FACE || mode == MODE_PAINT) && face != null && faceLines != null) {
            double plane = face.plane / 16.0 + lift;
            boolean paint = mode == MODE_PAINT;
            for (int i = 0; i + 3 < faceLines.length; i += 4) {
                planeLine(m, b, face.axis(), plane, faceLines[i], faceLines[i + 1], faceLines[i + 2], faceLines[i + 3],
                        paint ? 0.35f : 1f, paint ? 0.8f : 0.69f, paint ? 1f : 0.16f);
            }
        } else if (mode == MODE_OUTLINE && !points.isEmpty()) {
            double plane = linePlane / 16.0 + lift;
            for (int i = 0; i < points.size(); i++) {
                int[] p = points.get(i);
                if (i + 1 < points.size() || closed) {
                    int[] q = points.get((i + 1) % points.size());
                    planeLine(m, b, lineAxis, plane, p[0], p[1], q[0], q[1], 1f, 0.69f, 0.16f);
                }
                double k = i == 0 ? 2.0 : 1.0;
                planeLine(m, b, lineAxis, plane, p[0] - k, p[1] - k, p[0] + k, p[1] + k, 1f, 1f, 1f);
                planeLine(m, b, lineAxis, plane, p[0] - k, p[1] + k, p[0] + k, p[1] - k, 1f, 1f, 1f);
            }
            if (!closed) {
                int[] at = onPlane(client);
                if (at != null) {
                    int[] last = points.get(points.size() - 1);
                    planeLine(m, b, lineAxis, plane, last[0], last[1], at[0], at[1], 1f, 0.85f, 0.4f);
                }
            }
        }
        matrices.pop();
    }
}
