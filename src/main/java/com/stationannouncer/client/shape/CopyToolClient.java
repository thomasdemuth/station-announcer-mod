package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.CopyToolItem;
import com.stationannouncer.block.shape.ShapeCopy;
import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.client.render.QuadLines;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.util.List;

/**
 * The Copy Tool on the client: three modes.
 * <ul>
 * <li>Copy — right-click two corner blocks, then Copy in the menu;</li>
 * <li>Paste — an outline shows where the copy would land on the block under the crosshair;
 * right-click pastes it there (turn and mirror in the menu);</li>
 * <li>Curve — right-click points (sneak + right-click takes the last one back); a line through
 * them and the copy's width beside it show where it will run; Build in the menu lays it.</li>
 * </ul>
 * Right-click in the air opens the menu; sneak + right-click in the air steps to the next mode.
 */
@Environment(EnvType.CLIENT)
public final class CopyToolClient {
    static final int MODE_COPY = 0;
    static final int MODE_PASTE = 1;
    static final int MODE_CURVE = 2;
    static final String[] MODES = {"Copy", "Paste", "On a curve"};

    static int mode = MODE_COPY;
    private static BlockPos first;
    private static BlockPos second;
    /** Size of what was copied (x, y, z blocks), null until something is. */
    static int[] copied;

    static int turn;
    static boolean mirror;
    static boolean air;

    static final List<int[]> points = new ArrayList<>();
    static boolean smooth = true;
    static int fit = ShapeCopy.MODE_REPEAT;
    static int curveTurn;
    static boolean curveMirror;
    static int side;
    static int height;
    /** The curve's line for the overlay, rebuilt when the points change. */
    private static double[][] line;

    private CopyToolClient() {
    }

    static void register() {
        CopyToolItem.CLICK = CopyToolClient::click;
        CopyToolItem.USE_AIR = CopyToolClient::air;
        WorldRenderEvents.AFTER_ENTITIES.register(CopyToolClient::render);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            first = null;
            second = null;
            copied = null;
            points.clear();
            line = null;
        }));
    }

    static boolean selected() {
        return first != null && second != null;
    }

    static String describe() {
        switch (mode) {
            case MODE_COPY -> {
                if (!selected()) {
                    return first == null ? "Right-click two corner blocks" : "Right-click the opposite corner block";
                }
                return (Math.abs(first.getX() - second.getX()) + 1) + " × " + (Math.abs(first.getY() - second.getY()) + 1) + " × "
                        + (Math.abs(first.getZ() - second.getZ()) + 1) + " blocks selected (east–west × height × north–south)";
            }
            case MODE_PASTE -> {
                return copied == null ? "Nothing copied yet" : "Right-click a block: the copy (" + copied[0] + " × " + copied[1] + " × "
                        + copied[2] + ") lands on it";
            }
            default -> {
                if (copied == null) {
                    return "Nothing copied yet";
                }
                return points.size() < 2 ? "Right-click points for the curve to pass through (" + points.size() + " so far)"
                        : points.size() + " points, " + Math.round(length() / 16.0) + " blocks long";
            }
        }
    }

    private static double length() {
        if (line == null) {
            return 0;
        }
        double sum = 0;
        for (int i = 1; i < line[0].length; i++) {
            double dx = line[0][i] - line[0][i - 1], dy = line[1][i] - line[1][i - 1], dz = line[2][i] - line[2][i - 1];
            sum += Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        return sum;
    }

    static void setMode(int next) {
        mode = next;
        message(Text.translatable("msg.station_announcer.copy.mode", MODES[mode]));
    }

    private static void message(Text text) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(text, true);
        }
    }

    /** Size of the copy as it will be pasted (after the turn). */
    private static int[] pasteSize() {
        return (turn & 1) != 0 ? new int[]{copied[2], copied[1], copied[0]} : copied;
    }

    /** Low corner the copy lands at when pasted on the block {@code pos}, clicked on {@code face}: centred, resting on it. */
    private static BlockPos origin(BlockPos pos, Direction face) {
        int[] size = pasteSize();
        BlockPos cell = pos.offset(face);
        int y = face == Direction.DOWN ? cell.getY() - size[1] + 1 : cell.getY();
        return new BlockPos(cell.getX() - size[0] / 2, y, cell.getZ() - size[2] / 2);
    }

    private static void click(ItemUsageContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        boolean sneak = context.getPlayer() != null && context.getPlayer().isSneaking();
        switch (mode) {
            case MODE_COPY -> {
                if (first == null || second != null) {
                    first = context.getBlockPos();
                    second = null;
                    message(Text.translatable("msg.station_announcer.shape.corner"));
                } else {
                    second = context.getBlockPos();
                    client.setScreen(new CopyToolScreen());
                }
            }
            case MODE_PASTE -> {
                if (copied == null) {
                    message(Text.translatable("msg.station_announcer.copy.empty"));
                    return;
                }
                BlockPos origin = origin(context.getBlockPos(), context.getSide());
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeInt(origin.getX());
                buf.writeInt(origin.getY());
                buf.writeInt(origin.getZ());
                buf.writeByte(turn);
                buf.writeByte((mirror ? ShapeCopy.FLAG_MIRROR : 0) | (air ? ShapeCopy.FLAG_AIR : 0));
                ClientPlayNetworking.send(ShapeCopy.PASTE_C2S, buf);
            }
            default -> {
                if (sneak) {
                    removeLast();
                    return;
                }
                if (points.size() >= ShapeCopy.MAX_POINTS) {
                    return;
                }
                Vec3d hit = context.getHitPos();
                points.add(new int[]{(int) Math.round(hit.x * 16), (int) Math.round(hit.y * 16), (int) Math.round(hit.z * 16)});
                rebuild();
                message(Text.translatable("msg.station_announcer.shape.point", points.size()));
            }
        }
    }

    static void removeLast() {
        if (!points.isEmpty()) {
            points.remove(points.size() - 1);
            rebuild();
        }
    }

    static void clearPoints() {
        points.clear();
        rebuild();
    }

    private static int[] flat() {
        int[] flat = new int[points.size() * 3];
        for (int i = 0; i < points.size(); i++) {
            System.arraycopy(points.get(i), 0, flat, i * 3, 3);
        }
        return flat;
    }

    private static void rebuild() {
        line = points.size() < 2 ? null : ShapeCopy.line(flat());
    }

    private static void air() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null) {
            return;
        }
        if (client.player.isSneaking()) {
            setMode((mode + 1) % MODES.length);
            return;
        }
        client.setScreen(new CopyToolScreen());
    }

    static void copy() {
        if (!selected()) {
            return;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        for (BlockPos pos : new BlockPos[]{first, second}) {
            buf.writeInt(pos.getX());
            buf.writeInt(pos.getY());
            buf.writeInt(pos.getZ());
        }
        ClientPlayNetworking.send(ShapeCopy.COPY_C2S, buf);
        copied = new int[]{Math.abs(first.getX() - second.getX()) + 1, Math.abs(first.getY() - second.getY()) + 1,
                Math.abs(first.getZ() - second.getZ()) + 1};
        if (copied[0] > ShapeCopy.MAX_SIDE || copied[1] > ShapeCopy.MAX_SIDE || copied[2] > ShapeCopy.MAX_SIDE) {
            copied = null;
        }
    }

    static void deselect() {
        first = null;
        second = null;
    }

    static boolean canBuild() {
        return copied != null && points.size() >= 2 && length() <= ShapeCopy.MAX_CURVE * 16;
    }

    static void build() {
        if (!canBuild()) {
            return;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeByte(points.size());
        for (int value : flat()) {
            buf.writeInt(value);
        }
        buf.writeByte(curveTurn);
        buf.writeByte((curveMirror ? ShapeCopy.FLAG_MIRROR : 0) | (smooth ? ShapeCopy.FLAG_SMOOTH : 0));
        buf.writeByte(fit);
        buf.writeShort(side);
        buf.writeShort(height);
        ClientPlayNetworking.send(ShapeCopy.CURVE_C2S, buf);
    }

    static void undo() {
        ShapeWandClient.undo();
    }

    /**
     * Dev rig: {@code #copy sel x0 y0 z0 x1 y1 z1} (selects and copies) · {@code #copy paste} ·
     * {@code #copy curve x y z x y z …} (points in pixels) — then the menu opens.
     */
    public static void dev(String[] a) {
        int[] n = new int[Math.max(0, a.length - 2)];
        for (int i = 0; i < n.length; i++) {
            n[i] = Integer.parseInt(a[i + 2]);
        }
        switch (a[1]) {
            case "sel" -> {
                mode = MODE_COPY;
                first = new BlockPos(n[0], n[1], n[2]);
                second = new BlockPos(n[3], n[4], n[5]);
                copy();
            }
            case "curve" -> {
                mode = MODE_CURVE;
                points.clear();
                for (int i = 0; i + 2 < n.length; i += 3) {
                    points.add(new int[]{n[i], n[i + 1], n[i + 2]});
                }
                rebuild();
            }
            default -> mode = MODE_PASTE;
        }
        MinecraftClient.getInstance().setScreen(new CopyToolScreen());
    }

    private static void render(WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || !(client.player.getMainHandStack().getItem() instanceof CopyToolItem)) {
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
        HitResult target = client.crosshairTarget;
        BlockHitResult hit = target instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK ? block : null;
        double e = 0.004;
        if (mode == MODE_COPY && first != null) {
            BlockPos other = second != null ? second : hit != null ? hit.getBlockPos() : first;
            boolean done = second != null;
            QuadLines.box(m, b, Math.min(first.getX(), other.getX()) - e, Math.min(first.getY(), other.getY()) - e,
                    Math.min(first.getZ(), other.getZ()) - e, Math.max(first.getX(), other.getX()) + 1 + e,
                    Math.max(first.getY(), other.getY()) + 1 + e, Math.max(first.getZ(), other.getZ()) + 1 + e, 0.008,
                    0.35f, done ? 0.8f : 0.9f, done ? 1f : 0.8f);
        } else if (mode == MODE_PASTE && copied != null && hit != null) {
            BlockPos origin = origin(hit.getBlockPos(), hit.getSide());
            int[] size = pasteSize();
            QuadLines.box(m, b, origin.getX() - e, origin.getY() - e, origin.getZ() - e, origin.getX() + size[0] + e,
                    origin.getY() + size[1] + e, origin.getZ() + size[2] + e, 0.008, 1f, 0.69f, 0.16f);
        } else if (mode == MODE_CURVE) {
            for (int[] p : points) {
                double k = 0.05;
                QuadLines.box(m, b, p[0] / 16.0 - k, p[1] / 16.0 - k, p[2] / 16.0 - k, p[0] / 16.0 + k, p[1] / 16.0 + k,
                        p[2] / 16.0 + k, 0.006, 1f, 1f, 1f);
            }
            if (line != null) {
                int n = line[0].length;
                int[] size = copied == null ? new int[]{1, 1, 1} : ShapeCopy.along(copied[0], copied[1], copied[2], curveTurn);
                double half = size[2] / 2.0, top = size[1], shift = side / 16.0, lift = height / 16.0;
                double[] prev = null;
                int stride = Math.max(1, n / 400);
                for (int i = 0; i < n; i += stride) {
                    int i0 = Math.max(0, i - 2), i1 = Math.min(n - 1, i + 2);
                    double tx = line[0][i1] - line[0][i0], tz = line[2][i1] - line[2][i0];
                    double tl = Math.sqrt(tx * tx + tz * tz);
                    if (tl < 1e-6) {
                        continue;
                    }
                    tx /= tl;
                    tz /= tl;
                    double x = line[0][i] / 16.0, y = line[1][i] / 16.0 + lift, z = line[2][i] / 16.0;
                    // centre, left, right (right of travel = (-tz, tx))
                    double[] now = {x, y - lift, z, x - tz * (shift - half), y, z + tx * (shift - half), x - tz * (shift + half), y,
                            z + tx * (shift + half)};
                    if (prev != null) {
                        QuadLines.segment(m, b, prev[0], prev[1] + 0.02, prev[2], now[0], now[1] + 0.02, now[2], 0.008, 1f, 1f, 1f);
                        if (copied != null) {
                            for (int k = 3; k < 9; k += 3) {
                                QuadLines.segment(m, b, prev[k], prev[k + 1], prev[k + 2], now[k], now[k + 1], now[k + 2], 0.008, 1f, 0.69f, 0.16f);
                                QuadLines.segment(m, b, prev[k], prev[k + 1] + top, prev[k + 2], now[k], now[k + 1] + top, now[k + 2], 0.006,
                                        1f, 0.69f, 0.16f);
                            }
                        }
                    }
                    if (copied != null && (prev == null || i + stride >= n)) {
                        // end frames
                        QuadLines.segment(m, b, now[3], now[4], now[5], now[6], now[7], now[8], 0.008, 1f, 0.69f, 0.16f);
                        QuadLines.segment(m, b, now[3], now[4] + top, now[5], now[6], now[7] + top, now[8], 0.006, 1f, 0.69f, 0.16f);
                        QuadLines.segment(m, b, now[3], now[4], now[5], now[3], now[4] + top, now[5], 0.006, 1f, 0.69f, 0.16f);
                        QuadLines.segment(m, b, now[6], now[7], now[8], now[6], now[7] + top, now[8], 0.006, 1f, 0.69f, 0.16f);
                    }
                    prev = now;
                }
            }
        }
        matrices.pop();
    }
}
