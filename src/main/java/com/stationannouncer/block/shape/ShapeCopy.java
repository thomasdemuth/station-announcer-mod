package com.stationannouncer.block.shape;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import com.stationannouncer.mtr.SweepGeometry;
import com.stationannouncer.mtr.SweepMapper;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.item.Item;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.Clearable;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Copy Tool's server side: a box of blocks is copied whole — block states, shapes, block
 * entity data (a chest's contents, a sign's text) and nudges — and then
 * <ul>
 * <li>pasted somewhere, turned by quarter turns and / or mirrored, or</li>
 * <li>laid along a curve drawn through points: repeated, fitted or stretched, following the
 * curve's height. "Smooth" bends the copy pixel by pixel (solid blocks and shapes become
 * shapes where the curve cuts them; things with a model of their own — fences, lamps — are
 * put down whole, turned to the nearest quarter). "Whole blocks" keeps every block a block.</li>
 * </ul>
 * One copy per player, in memory. Every paste is one step on the Shape Wand's undo stack.
 */
public final class ShapeCopy {
    /** C2S: the two corner blocks (6 ints). */
    public static final Identifier COPY_C2S = StationAnnouncer.id("copy_take");
    /** C2S: the low corner block the (turned) copy lands at (3 ints), quarter turns, flags. */
    public static final Identifier PASTE_C2S = StationAnnouncer.id("copy_paste");
    /** C2S: n, n × (x y z in pixels), quarter turns, flags, length mode, sideways and upward shift in pixels (shorts). */
    public static final Identifier CURVE_C2S = StationAnnouncer.id("copy_curve");

    public static final int FLAG_MIRROR = 1;
    /** Paste the copy's empty cells too (clears what is there). */
    public static final int FLAG_AIR = 2;
    public static final int FLAG_SMOOTH = 4;

    public static final int MODE_REPEAT = 0;
    public static final int MODE_FIT = 1;
    public static final int MODE_ONCE = 2;

    /** Most blocks a copy may measure along one side. */
    public static final int MAX_SIDE = 64;
    /** Longest curve, in blocks. */
    public static final int MAX_CURVE = 256;
    public static final int MAX_POINTS = 32;
    /** Most blocks one paste may change. */
    public static final int MAX_CHANGES = 262_144;
    public static final int MAX_SHIFT = 256;

    private static final int FLAGS = Block.NOTIFY_LISTENERS | Block.FORCE_STATE;

    public static CopyToolItem TOOL;

    /** One copied block; {@code nudge} = packed dx dy dz like {@link Nudge#pack} without the block. */
    record Cell(BlockState state, ShapeData shape, NbtCompound nbt, int nudge) {
        /** Can this be bent pixel by pixel? Shapes and plain solid blocks. */
        boolean pixels() {
            return shape != null || (nbt == null && nudge == 0 && state.isOpaqueFullCube(net.minecraft.world.EmptyBlockView.INSTANCE, BlockPos.ORIGIN));
        }
    }

    /** A copied box: x east, y up, z south; null cells are empty. */
    static final class Clip {
        final int sx, sy, sz;
        final Cell[] cells;

        Clip(int sx, int sy, int sz) {
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            cells = new Cell[sx * sy * sz];
        }

        int index(int x, int y, int z) {
            return (y * sz + z) * sx + x;
        }

        Cell get(int x, int y, int z) {
            return cells[index(x, y, z)];
        }

        int count() {
            int n = 0;
            for (Cell cell : cells) {
                if (cell != null) {
                    n++;
                }
            }
            return n;
        }

        /** A quarter turn clockwise seen from above (east becomes south). */
        Clip turned() {
            Clip out = new Clip(sz, sy, sx);
            IdentityHashMap<Cell, Cell> done = new IdentityHashMap<>();
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    for (int x = 0; x < sx; x++) {
                        Cell cell = get(x, y, z);
                        if (cell != null) {
                            out.cells[out.index(sz - 1 - z, y, x)] = done.computeIfAbsent(cell, ShapeCopy::turn);
                        }
                    }
                }
            }
            return out;
        }

        /** Mirrored north–south. */
        Clip mirrored() {
            Clip out = new Clip(sx, sy, sz);
            IdentityHashMap<Cell, Cell> done = new IdentityHashMap<>();
            for (int y = 0; y < sy; y++) {
                for (int z = 0; z < sz; z++) {
                    for (int x = 0; x < sx; x++) {
                        Cell cell = get(x, y, z);
                        if (cell != null) {
                            out.cells[out.index(x, y, sz - 1 - z)] = done.computeIfAbsent(cell, ShapeCopy::mirror);
                        }
                    }
                }
            }
            return out;
        }
    }

    private static final Map<UUID, Clip> CLIPS = new ConcurrentHashMap<>();

    private ShapeCopy() {
    }

    private static int pack(int dx, int dy, int dz) {
        return ((dx & 0xFF) << 16) | ((dy & 0xFF) << 8) | (dz & 0xFF);
    }

    /** Cells tried for a thing that cannot be bent: its own, then the ones beside it. */
    private static final int[][] NEAR = {{0, 0}, {1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
    private static final int[][] NEAR_SELF = {{0, 0}};

    private static int clampNudge(int px) {
        return Math.max(-Nudge.MAX, Math.min(Nudge.MAX, px));
    }

    private static Cell turn(Cell c) {
        return new Cell(SweepMapper.rotateAny(c.state, BlockRotation.CLOCKWISE_90), c.shape == null ? null : c.shape.turned(), c.nbt,
                c.nudge == 0 ? 0 : pack(-Nudge.dz(c.nudge), Nudge.dy(c.nudge), Nudge.dx(c.nudge)));
    }

    private static Cell mirror(Cell c) {
        return new Cell(SweepMapper.mirrorAny(c.state, BlockMirror.LEFT_RIGHT), c.shape == null ? null : mirrorZ(c.shape), c.nbt,
                c.nudge == 0 ? 0 : pack(Nudge.dx(c.nudge), Nudge.dy(c.nudge), -Nudge.dz(c.nudge)));
    }

    private static ShapeData mirrorZ(ShapeData data) {
        ShapeData.Edit edit = ShapeData.blank();
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (data.get(x, y, z)) {
                        edit.set(x, y, 15 - z, data.material(data.materialIndex(x, y, z)));
                    }
                }
            }
        }
        return edit.build();
    }

    // ---------------------------------------------------------------- world

    private static int nudgeAt(ServerWorld world, BlockPos pos, BlockState state) {
        return (int) (Nudge.value(((Nudge.Holder) world).stationAnnouncer$nudges(), pos, state) & 0xFFFFFFL);
    }

    private static ShapeEdits.Saved snapshot(ServerWorld world, BlockPos pos, BlockState state) {
        BlockEntity entity = state.hasBlockEntity() ? world.getBlockEntity(pos) : null;
        ShapeData shape = entity instanceof ShapeBlockEntity s ? s.data() : null;
        return new ShapeEdits.Saved(pos, state, shape, entity != null && shape == null ? entity.createNbt() : null, nudgeAt(world, pos, state));
    }

    /** Writes a block with everything that belongs to it; no neighbour updates (what was copied is already settled). */
    private static void write(ServerWorld world, BlockPos pos, BlockState state, ShapeData shape, NbtCompound nbt, int nudge) {
        Clearable.clear(world.getBlockEntity(pos));
        world.setBlockState(pos, state, FLAGS);
        if (shape != null) {
            if (world.getBlockEntity(pos) instanceof ShapeBlockEntity entity) {
                entity.set(shape);
            }
        } else if (nbt != null) {
            BlockEntity entity = world.getBlockEntity(pos);
            if (entity != null) {
                entity.readNbt(nbt.copy());
                entity.markDirty();
                world.getChunkManager().markForUpdate(pos);
            }
        }
        if (nudgeAt(world, pos, state) != nudge) {
            Nudges.set(world, pos, nudge == 0 ? null : state.getBlock(), Nudge.dx(nudge), Nudge.dy(nudge), Nudge.dz(nudge));
        }
    }

    /** Undo of a paste: puts one position back. */
    static void restore(ServerWorld world, ShapeEdits.Saved saved) {
        write(world, saved.pos(), saved.state(), saved.data(), saved.nbt(), saved.nudge());
    }

    private static boolean allowed(ServerWorld world, ServerPlayerEntity player, BlockPos pos) {
        return !world.isOutOfHeightLimit(pos) && (player == null || world.canPlayerModifyAt(player, pos));
    }

    /** Puts a copied cell (null = empty) at {@code pos}; false when nothing changes. */
    private static boolean place(ServerWorld world, BlockPos pos, Cell cell, List<ShapeEdits.Saved> saved) {
        BlockState old = world.getBlockState(pos);
        if (cell == null && old.isAir()) {
            return false;
        }
        saved.add(snapshot(world, pos, old));
        if (cell == null) {
            write(world, pos, Blocks.AIR.getDefaultState(), null, null, 0);
        } else {
            write(world, pos, cell.state, cell.shape, cell.nbt, cell.nudge);
        }
        return true;
    }

    // ----------------------------------------------------------------- copy

    /** Copies the box between two corner blocks. Returns {x, y, z size, cells that are not empty}, or null when too big. */
    public static int[] copy(ServerWorld world, UUID who, BlockPos a, BlockPos b) {
        int x0 = Math.min(a.getX(), b.getX()), y0 = Math.min(a.getY(), b.getY()), z0 = Math.min(a.getZ(), b.getZ());
        Clip clip = new Clip(Math.abs(a.getX() - b.getX()) + 1, Math.abs(a.getY() - b.getY()) + 1, Math.abs(a.getZ() - b.getZ()) + 1);
        if (clip.sx > MAX_SIDE || clip.sy > MAX_SIDE || clip.sz > MAX_SIDE) {
            return null;
        }
        HashMap<BlockState, Cell> plain = new HashMap<>();
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int y = 0; y < clip.sy; y++) {
            for (int z = 0; z < clip.sz; z++) {
                for (int x = 0; x < clip.sx; x++) {
                    pos.set(x0 + x, y0 + y, z0 + z);
                    BlockState state = world.getBlockState(pos);
                    if (state.isAir()) {
                        continue;
                    }
                    BlockEntity entity = state.hasBlockEntity() ? world.getBlockEntity(pos) : null;
                    ShapeData shape = entity instanceof ShapeBlockEntity s ? s.data() : null;
                    NbtCompound nbt = entity != null && shape == null ? entity.createNbt() : null;
                    int nudge = nudgeAt(world, pos, state);
                    clip.cells[clip.index(x, y, z)] = shape == null && nbt == null && nudge == 0
                            ? plain.computeIfAbsent(state, s -> new Cell(s, null, null, 0)) : new Cell(state, shape, nbt, nudge);
                }
            }
        }
        CLIPS.put(who, clip);
        return new int[]{clip.sx, clip.sy, clip.sz, clip.count()};
    }

    private static Clip turnedCopy(UUID who, int turn, int flags, boolean alongEast) {
        Clip clip = CLIPS.get(who);
        if (clip == null) {
            return null;
        }
        if (alongEast && clip.sz > clip.sx) {
            clip = clip.turned();
        }
        for (int i = 0; i < (turn & 3); i++) {
            clip = clip.turned();
        }
        return (flags & FLAG_MIRROR) != 0 ? clip.mirrored() : clip;
    }

    // ---------------------------------------------------------------- paste

    /** Pastes the copy with its low corner at {@code origin}. Returns {changed, skipped}; {-2, 0} = nothing copied. */
    public static int[] paste(ServerWorld world, ServerPlayerEntity player, UUID who, BlockPos origin, int turn, int flags) {
        Clip clip = turnedCopy(who, turn, flags, false);
        if (clip == null) {
            return new int[]{-2, 0};
        }
        boolean air = (flags & FLAG_AIR) != 0;
        List<ShapeEdits.Saved> saved = new ArrayList<>();
        int skipped = 0;
        for (int y = 0; y < clip.sy; y++) {
            for (int z = 0; z < clip.sz; z++) {
                for (int x = 0; x < clip.sx; x++) {
                    Cell cell = clip.get(x, y, z);
                    if (cell == null && !air) {
                        continue;
                    }
                    BlockPos pos = origin.add(x, y, z);
                    if (!allowed(world, player, pos)) {
                        skipped++;
                        continue;
                    }
                    place(world, pos, cell, saved);
                }
            }
        }
        ShapeEdits.remember(world, who, saved, true);
        return new int[]{saved.size(), skipped};
    }

    // ---------------------------------------------------------------- curve

    /**
     * The smooth line through the given points (x y z triples, pixels): {x[], y[], z[]}, a point every
     * two pixels or so. Two points give a straight line. The client draws the same line.
     */
    public static double[][] line(int[] p) {
        int n = p.length / 3;
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i + 1 < n; i++) {
            int a = Math.max(i - 1, 0) * 3, b = i * 3, c = (i + 1) * 3, d = Math.min(i + 2, n - 1) * 3;
            double chord = Math.sqrt(sq(p[c] - p[b]) + sq(p[c + 1] - p[b + 1]) + sq(p[c + 2] - p[b + 2]));
            int steps = Math.max(1, (int) Math.ceil(chord / 2.0));
            for (int k = i == 0 ? 0 : 1; k <= steps; k++) {
                double t = k / (double) steps;
                double[] q = new double[3];
                for (int j = 0; j < 3; j++) {
                    double p0 = p[a + j], p1 = p[b + j], p2 = p[c + j], p3 = p[d + j];
                    q[j] = 0.5 * (2 * p1 + (-p0 + p2) * t + (2 * p0 - 5 * p1 + 4 * p2 - p3) * t * t + (-p0 + 3 * p1 - 3 * p2 + p3) * t * t * t);
                }
                out.add(q);
            }
        }
        double[][] xyz = new double[3][out.size()];
        for (int i = 0; i < out.size(); i++) {
            xyz[0][i] = out.get(i)[0];
            xyz[1][i] = out.get(i)[1];
            xyz[2][i] = out.get(i)[2];
        }
        return xyz;
    }

    private static double sq(double v) {
        return v * v;
    }

    /** The copy's footprint as it runs along a curve: {length, height, width} in blocks (the longer side runs along, then turned). */
    public static int[] along(int sx, int sy, int sz, int turn) {
        boolean swap = (sz > sx) != ((turn & 1) != 0);
        return swap ? new int[]{sz, sy, sx} : new int[]{sx, sy, sz};
    }

    private static final class Target {
        final BlockPos pos;
        final BlockState before;
        final ShapeData.Edit edit;

        Target(BlockPos pos, BlockState before, ShapeData.Edit edit) {
            this.pos = pos;
            this.before = before;
            this.edit = edit;
        }
    }

    /**
     * Lays the copy along the curve through {@code points} (pixels). Returns {changed, skipped};
     * {-1, 0} = curve too long or too much to change, {-2, 0} = nothing copied, {-3, 0} = no curve.
     */
    public static int[] curve(ServerWorld world, ServerPlayerEntity player, UUID who, int[] points, int turn, int flags, int mode,
                              int side, int height) {
        Clip clip = turnedCopy(who, turn, flags, true);
        if (clip == null) {
            return new int[]{-2, 0};
        }
        if (points.length < 6 || points.length > MAX_POINTS * 3) {
            return new int[]{-3, 0};
        }
        double[][] xyz = line(points);
        SweepGeometry.Polyline pixels = new SweepGeometry.Polyline(xyz[0], xyz[1], xyz[2]);
        double length = pixels.length();
        if (length < 4) {
            return new int[]{-3, 0};
        }
        if (length > MAX_CURVE * 16) {
            return new int[]{-1, 0};
        }
        SweepGeometry.Mode fit = mode == MODE_FIT ? SweepGeometry.Mode.STRETCH : mode == MODE_ONCE ? SweepGeometry.Mode.ONCE
                : SweepGeometry.Mode.REPEAT;
        boolean smooth = (flags & FLAG_SMOOTH) != 0;
        List<ShapeEdits.Saved> saved = new ArrayList<>();
        int[] skipped = {0};

        if (smooth) {
            Long2ObjectOpenHashMap<Target> targets = bend(world, player, clip, pixels, length, fit, side, height, skipped);
            if (targets == null) {
                return new int[]{-1, 0};
            }
            for (Target target : targets.values()) {
                if (target.edit == null || !target.edit.changed()) {
                    continue;
                }
                saved.add(snapshot(world, target.pos, target.before));
                ShapeEdits.put(world, target.pos, target.before, target.edit.build());
            }
        }

        // whole blocks: everything in "Whole blocks", and in "Smooth" what cannot be bent
        int n = xyz[0].length;
        double[] bx = new double[n], by = new double[n], bz = new double[n];
        for (int i = 0; i < n; i++) {
            bx[i] = xyz[0][i] / 16.0;
            by[i] = xyz[1][i] / 16.0;
            bz[i] = xyz[2][i] / 16.0;
        }
        SweepGeometry.Polyline blocks = new SweepGeometry.Polyline(bx, by, bz);
        double blockLength = blocks.length();
        double shift = side / 16.0;
        @SuppressWarnings("unchecked")
        IdentityHashMap<Cell, Cell>[] turnedCells = new IdentityHashMap[4];
        for (int i = 0; i < 4; i++) {
            turnedCells[i] = new IdentityHashMap<>();
        }
        BlockPos.Mutable pos = new BlockPos.Mutable();
        if (smooth) {
            // what cannot be bent (a lamp, a fence, a chest) is put down once per copy, where its middle lands on
            // the curve, turned to the nearest quarter and nudged the last pixels so it sits exactly there
            int copies = fit == SweepGeometry.Mode.REPEAT ? (int) Math.ceil(blockLength / clip.sx)
                    : fit == SweepGeometry.Mode.ONCE ? 1 : Math.max(1, (int) Math.round(blockLength / clip.sx));
            double scale = fit == SweepGeometry.Mode.REPEAT ? 1 : blockLength / (copies * (double) clip.sx);
            for (int k = 0; k < copies && saved.size() <= MAX_CHANGES; k++) {
                for (int ts = 0; ts < clip.sx; ts++) {
                    double at = (k * clip.sx + ts + 0.5) * scale;
                    if (at > blockLength) {
                        break;
                    }
                    double[] c = blocks.at(at);
                    double[] a = blocks.at(Math.max(0, at - 0.5));
                    double[] b = blocks.at(Math.min(blockLength, at + 0.5));
                    double tx = b[0] - a[0], tz = b[2] - a[2];
                    double tl = Math.sqrt(tx * tx + tz * tz);
                    if (tl < 1e-6) {
                        continue;
                    }
                    tx /= tl;
                    tz /= tl;
                    int quarter = SweepGeometry.quarter(tx, tz);
                    int basePx = (int) Math.floor(c[1] * 16 + 0.5) + height;
                    for (int iu = 0; iu < clip.sz; iu++) {
                        double u = iu + 0.5 - clip.sz / 2.0 + shift;
                        double ex = c[0] - tz * u, ez = c[2] + tx * u;
                        int x = (int) Math.floor(ex), z = (int) Math.floor(ez);
                        for (int iv = 0; iv < clip.sy; iv++) {
                            Cell cell = clip.get(ts, iv, iu);
                            if (cell == null || cell.pixels()) {
                                continue;
                            }
                            int yPx = basePx + iv * 16;
                            int y = Math.floorDiv(yPx + 8, 16);
                            Cell oriented = cell;
                            for (int q = 0; q < quarter; q++) {
                                oriented = turnedCells[q].computeIfAbsent(oriented, ShapeCopy::turn);
                            }
                            // its own cell, or — when the bent wall beside it already fills that — the free cell next
                            // to it, nudged back (a nudge reaches a whole block) so it still sits exactly on its spot
                            boolean movable = Nudge.eligible(oriented.state.getBlock());
                            boolean put = false;
                            for (int[] step : movable ? NEAR : NEAR_SELF) {
                                int cx = x + step[0], cz = z + step[1];
                                int dx = Nudge.dx(oriented.nudge) + (int) Math.round((ex - cx - 0.5) * 16);
                                int dy = Nudge.dy(oriented.nudge) + yPx - y * 16;
                                int dz = Nudge.dz(oriented.nudge) + (int) Math.round((ez - cz - 0.5) * 16);
                                if (movable && (Math.abs(dx) > Nudge.MAX || Math.abs(dy) > Nudge.MAX || Math.abs(dz) > Nudge.MAX)) {
                                    continue;
                                }
                                pos.set(cx, y, cz);
                                if (!allowed(world, player, pos)) {
                                    continue;
                                }
                                BlockState there = world.getBlockState(pos);
                                if (!there.isAir() && !there.isReplaceable()) {
                                    continue;
                                }
                                place(world, pos.toImmutable(), movable ? new Cell(oriented.state, oriented.shape, oriented.nbt, pack(dx, dy, dz))
                                        : oriented, saved);
                                put = true;
                                break;
                            }
                            if (!put) {
                                skipped[0]++;
                            }
                        }
                    }
                }
            }
        } else {
            for (SweepGeometry.Column column : SweepGeometry.columns(blocks, shift - clip.sz / 2.0, shift + clip.sz / 2.0).values()) {
                int iu = (int) Math.floor(column.u - shift + clip.sz / 2.0);
                if (iu < 0 || iu >= clip.sz) {
                    continue;
                }
                int ts = SweepGeometry.templateS(column.s, blockLength, clip.sx, fit, 0);
                int y0 = Math.floorDiv((int) Math.floor(blocks.at(column.s)[1] * 16 + 0.5) + height + 8, 16);
                int quarter = SweepGeometry.quarter(column.tx, column.tz);
                for (int iv = 0; iv < clip.sy; iv++) {
                    Cell cell = clip.get(ts, iv, iu);
                    if (cell == null) {
                        continue;
                    }
                    pos.set(column.x, y0 + iv, column.z);
                    if (!allowed(world, player, pos)) {
                        skipped[0]++;
                        continue;
                    }
                    Cell oriented = cell;
                    for (int q = 0; q < quarter; q++) {
                        oriented = turnedCells[q].computeIfAbsent(oriented, ShapeCopy::turn);
                    }
                    place(world, pos.toImmutable(), oriented, saved);
                }
                if (saved.size() > MAX_CHANGES) {
                    break;
                }
            }
        }
        ShapeEdits.remember(world, who, saved, true);
        return new int[]{saved.size(), skipped[0]};
    }

    /**
     * Bends the copy's solid blocks and shapes along the curve, pixel by pixel: every pixel column
     * near the curve takes the place along it whose normal passes closest (so the outside of a bend
     * stretches, the inside squeezes, and nothing gaps or doubles), and reads the copy there.
     * Nothing is written to the world yet. Null when too much would change.
     */
    private static Long2ObjectOpenHashMap<Target> bend(ServerWorld world, ServerPlayerEntity player, Clip clip, SweepGeometry.Polyline path,
                                                      double length, SweepGeometry.Mode fit, int side, int height, int[] skipped) {
        int lengthPx = clip.sx * 16, widthPx = clip.sz * 16, heightPx = clip.sy * 16;
        Object[] source = new Object[clip.cells.length];
        boolean any = false;
        for (int i = 0; i < source.length; i++) {
            Cell cell = clip.cells[i];
            if (cell != null && cell.pixels()) {
                source[i] = cell.shape != null ? cell.shape : cell.state.getBlock();
                any = true;
            }
        }
        Long2ObjectOpenHashMap<Target> targets = new Long2ObjectOpenHashMap<>();
        if (!any) {
            return targets;
        }
        // pixel columns: {how far off the chosen normal, distance along, offset sideways, curve height}
        Long2ObjectOpenHashMap<float[]> columns = new Long2ObjectOpenHashMap<>();
        double lo = side - widthPx / 2.0 - 1, hi = side + widthPx / 2.0 + 1;
        double tx = 1, tz = 0;
        for (double d = 0; d <= length; d += 0.25) {
            double[] c = path.at(d);
            double[] a = path.at(Math.max(0, d - 3));
            double[] b = path.at(Math.min(length, d + 3));
            double ex = b[0] - a[0], ez = b[2] - a[2];
            double el = Math.sqrt(ex * ex + ez * ez);
            if (el > 1e-6) {
                tx = ex / el;
                tz = ez / el;
            }
            for (double l = lo; l <= hi; l += 0.5) {
                int x = (int) Math.floor(c[0] - tz * l);
                int z = (int) Math.floor(c[2] + tx * l);
                double dx = x + 0.5 - c[0], dz = z + 0.5 - c[2];
                double lon = dx * tx + dz * tz;
                float score = (float) Math.abs(lon);
                if (score > 1.5f) {
                    continue;
                }
                long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
                float[] column = columns.get(key);
                if (column == null) {
                    columns.put(key, new float[]{score, (float) (d + lon), (float) (dz * tx - dx * tz), (float) c[1]});
                } else if (score < column[0]) {
                    column[0] = score;
                    column[1] = (float) (d + lon);
                    column[2] = (float) (dz * tx - dx * tz);
                    column[3] = (float) c[1];
                }
            }
        }
        BlockPos.Mutable pos = new BlockPos.Mutable();
        long lastKey = Long.MIN_VALUE;
        Target last = null;
        for (Long2ObjectMap.Entry<float[]> entry : columns.long2ObjectEntrySet()) {
            float[] column = entry.getValue();
            double s = column[1];
            if (s < 0 || s > length) {
                continue;
            }
            int iu = (int) Math.floor(column[2] - side + widthPx / 2.0);
            if (iu < 0 || iu >= widthPx) {
                continue;
            }
            int ts = SweepGeometry.templateS(s, length, lengthPx, fit, 0);
            int x = (int) (entry.getLongKey() >> 32), z = (int) entry.getLongKey();
            int y0 = (int) Math.floor(column[3] + 0.5) + height;
            for (int v = 0; v < heightPx; v++) {
                Object from = source[clip.index(ts >> 4, v >> 4, iu >> 4)];
                if (from == null) {
                    v |= 15;
                    continue;
                }
                Block texture;
                if (from instanceof ShapeData shape) {
                    if (!shape.get(ts & 15, v & 15, iu & 15)) {
                        continue;
                    }
                    texture = shape.material(shape.materialIndex(ts & 15, v & 15, iu & 15));
                } else {
                    texture = (Block) from;
                }
                int y = y0 + v;
                pos.set(x >> 4, y >> 4, z >> 4);
                long key = pos.asLong();
                if (key != lastKey) {
                    lastKey = key;
                    last = targets.get(key);
                    if (last == null) {
                        if (targets.size() >= MAX_CHANGES) {
                            return null;
                        }
                        last = target(world, player, pos.toImmutable(), skipped);
                        targets.put(key, last);
                    }
                }
                if (last.edit != null) {
                    last.edit.set(x & 15, y & 15, z & 15, texture);
                }
            }
        }
        return targets;
    }

    private static Target target(ServerWorld world, ServerPlayerEntity player, BlockPos pos, int[] skipped) {
        BlockState state = world.getBlockState(pos);
        ShapeData.Edit edit = null;
        if (!allowed(world, player, pos)) {
            skipped[0]++;
        } else if (state.getBlock() instanceof ShapeBlock) {
            edit = ShapeBlock.data(world, pos).edit();
        } else if (state.isAir() || state.isReplaceable()) {
            edit = ShapeData.blank();
        } else if (state.isOpaqueFullCube(world, pos) && !state.hasBlockEntity()) {
            edit = ShapeData.solid(state.getBlock());
        } else {
            skipped[0]++;
        }
        return new Target(pos, state, edit);
    }

    // ------------------------------------------------------------- plumbing

    static int[] numbers(String text) {
        String[] parts = text.trim().split("[ ,]+");
        int[] out = new int[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                out[i] = Integer.parseInt(parts[i]);
            }
        } catch (NumberFormatException e) {
            return null;
        }
        return out;
    }

    static Text message(int[] result) {
        return switch (result[0]) {
            case -1 -> Text.translatable("msg.station_announcer.copy.too_big", MAX_SIDE, MAX_CURVE);
            case -2 -> Text.translatable("msg.station_announcer.copy.empty");
            case -3 -> Text.translatable("msg.station_announcer.copy.no_curve");
            default -> ShapeEdits.message(result);
        };
    }

    static void register() {
        TOOL = Registry.register(Registries.ITEM, StationAnnouncer.id("copy_tool"), new CopyToolItem(new Item.Settings().maxCount(1)));
        ModContent.OPERATIONS_ENTRIES.add(TOOL);

        ServerPlayNetworking.registerGlobalReceiver(COPY_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos a = new BlockPos(buf.readInt(), buf.readInt(), buf.readInt());
            BlockPos b = new BlockPos(buf.readInt(), buf.readInt(), buf.readInt());
            server.execute(() -> {
                if (!usable(player, a)) {
                    return;
                }
                int[] size = copy(player.getServerWorld(), player.getUuid(), a, b);
                player.sendMessage(size == null ? Text.translatable("msg.station_announcer.copy.too_big", MAX_SIDE, MAX_CURVE)
                        : Text.translatable("msg.station_announcer.copy.copied", size[0], size[1], size[2], size[3]), true);
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(PASTE_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos origin = new BlockPos(buf.readInt(), buf.readInt(), buf.readInt());
            int turn = buf.readByte();
            int flags = buf.readByte();
            server.execute(() -> {
                if (usable(player, origin)) {
                    player.sendMessage(message(paste(player.getServerWorld(), player, player.getUuid(), origin, turn, flags)), true);
                }
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(CURVE_C2S, (server, player, handler, buf, responseSender) -> {
            int n = Math.min(MAX_POINTS, buf.readUnsignedByte());
            int[] points = new int[n * 3];
            for (int i = 0; i < points.length; i++) {
                points[i] = buf.readInt();
            }
            int turn = buf.readByte();
            int flags = buf.readByte();
            int mode = buf.readByte();
            int side = Math.max(-MAX_SHIFT, Math.min(MAX_SHIFT, buf.readShort()));
            int height = Math.max(-MAX_SHIFT, Math.min(MAX_SHIFT, buf.readShort()));
            server.execute(() -> {
                if (n >= 2 && usable(player, new BlockPos(points[0] >> 4, points[1] >> 4, points[2] >> 4))) {
                    player.sendMessage(message(curve(player.getServerWorld(), player, player.getUuid(), points, turn, flags, mode, side, height)),
                            true);
                }
            });
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> CLIPS.remove(handler.player.getUuid()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> CLIPS.clear());
    }

    private static boolean usable(ServerPlayerEntity player, BlockPos near) {
        if (!Nudges.allowed(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.shape.not_allowed"), true);
            return false;
        }
        return player.squaredDistanceTo(near.getX(), near.getY(), near.getZ()) <= 256.0 * 256.0;
    }

    private static UUID who(CommandContext<ServerCommandSource> c) {
        ServerPlayerEntity player = c.getSource().getPlayer();
        return player == null ? ShapeEdits.CONSOLE : player.getUuid();
    }

    private static int feedback(CommandContext<ServerCommandSource> c, long start, int[] result) {
        long ms = (System.nanoTime() - start) / 1_000_000;
        c.getSource().sendFeedback(() -> message(result).copy().append(" (" + ms + " ms)"), false);
        return Math.max(0, result[0]);
    }

    /**
     * {@code /shape copy <x0 y0 z0 x1 y1 z1>} · {@code /shape paste <x y z turn flags>} ·
     * {@code /shape curve <flags> <mode> <turn> <side> <height> <x y z x y z …>} (points in pixels).
     */
    static void commands(LiteralArgumentBuilder<ServerCommandSource> root) {
        root.then(CommandManager.literal("copy").then(CommandManager.argument("numbers", StringArgumentType.greedyString()).executes(c -> {
            int[] a = numbers(StringArgumentType.getString(c, "numbers"));
            if (a == null || a.length < 6) {
                return 0;
            }
            int[] size = copy(c.getSource().getWorld(), who(c), new BlockPos(a[0], a[1], a[2]), new BlockPos(a[3], a[4], a[5]));
            c.getSource().sendFeedback(() -> size == null ? Text.translatable("msg.station_announcer.copy.too_big", MAX_SIDE, MAX_CURVE)
                    : Text.translatable("msg.station_announcer.copy.copied", size[0], size[1], size[2], size[3]), false);
            return size == null ? 0 : size[3];
        })));
        root.then(CommandManager.literal("paste").then(CommandManager.argument("numbers", StringArgumentType.greedyString()).executes(c -> {
            int[] a = numbers(StringArgumentType.getString(c, "numbers"));
            if (a == null || a.length < 3) {
                return 0;
            }
            long start = System.nanoTime();
            return feedback(c, start, paste(c.getSource().getWorld(), c.getSource().getPlayer(), who(c), new BlockPos(a[0], a[1], a[2]),
                    a.length > 3 ? a[3] : 0, a.length > 4 ? a[4] : 0));
        })));
        root.then(CommandManager.literal("curve")
                .then(CommandManager.argument("flags", IntegerArgumentType.integer(0, 7))
                        .then(CommandManager.argument("mode", IntegerArgumentType.integer(0, 2))
                                .then(CommandManager.argument("turn", IntegerArgumentType.integer(0, 3))
                                        .then(CommandManager.argument("side", IntegerArgumentType.integer(-MAX_SHIFT, MAX_SHIFT))
                                                .then(CommandManager.argument("height", IntegerArgumentType.integer(-MAX_SHIFT, MAX_SHIFT))
                                                        .then(CommandManager.argument("points", StringArgumentType.greedyString()).executes(c -> {
                                                            int[] points = numbers(StringArgumentType.getString(c, "points"));
                                                            if (points == null) {
                                                                return 0;
                                                            }
                                                            long start = System.nanoTime();
                                                            return feedback(c, start, curve(c.getSource().getWorld(), c.getSource().getPlayer(), who(c),
                                                                    points, IntegerArgumentType.getInteger(c, "turn"),
                                                                    IntegerArgumentType.getInteger(c, "flags"), IntegerArgumentType.getInteger(c, "mode"),
                                                                    IntegerArgumentType.getInteger(c, "side"),
                                                                    IntegerArgumentType.getInteger(c, "height")));
                                                        }))))))));
    }
}
