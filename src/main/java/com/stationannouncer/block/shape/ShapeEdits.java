package com.stationannouncer.block.shape;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.Nudges;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import net.minecraft.command.argument.IdentifierArgumentType;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;

import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Editing by 3D selection (the Shape Wand): a region given in PIXELS (1/16 block, world
 * coordinates) is filled with a texture, carved away or repainted, across however many
 * blocks it spans. A region is a box (whole, a slope or a round), an outline drawn on a
 * plane and given a depth, or a flat face found by flood fill and pushed or pulled.
 * Blocks change kind as needed and only then: a solid full block that gets carved becomes
 * a Shape Block, a Shape Block that ends up full in one texture becomes that ordinary
 * block again, an emptied one becomes air — so the world holds a Shape Block only where
 * there is a shape. Blocks lying wholly inside a region are swapped without pixel work.
 * Every edit can be undone ({@link #UNDO_DEPTH} steps per player, kept until they leave).
 */
public final class ShapeEdits {
    public static final int BOX = 0;
    public static final int SLOPE = 1;
    public static final int ROUND = 2;
    /**
     * Slope parameter: bits 0–1 = the side it rises toward (0 north, 1 east, 2 south, 3 west), bit 2 = hangs from the top.
     * Round parameter: the way it runs (0 east–west, 1 up, 2 north–south, {@link #ROUND_AUTO} = its longest side).
     */
    public static final int ROUND_AUTO = 3;
    public static final int SLOPE_CEILING = 4;

    public static final int CARVE = 0;
    public static final int FILL = 1;
    /** Changes the texture of what is there; never adds or removes a pixel. */
    public static final int PAINT = 2;

    public static final int REGION_BOX = 0;
    public static final int REGION_OUTLINE = 1;
    public static final int REGION_FACE = 2;
    /** A bar between two points: {ax ay az bx by bz, width, height, direction it stands out of the surface}. */
    public static final int REGION_BEAM = 3;
    /** A blob: {x y z, radius, 1 = square}. */
    public static final int REGION_BALL = 4;
    public static final int MAX_WIDTH = 64;
    public static final int MAX_RADIUS = 32;

    /** Most blocks a region may span along one axis and in all. */
    public static final int MAX_BLOCKS = 64;
    public static final int MAX_TOTAL = MAX_BLOCKS * MAX_BLOCKS * MAX_BLOCKS;
    /** Most blocks one edit may work pixel by pixel (blocks wholly inside a plain box are not counted: they are swapped). */
    public static final int MAX_WORKED = 32768;
    public static final int UNDO_DEPTH = 50;
    /** Most blocks kept over a player's whole undo stack. */
    public static final int UNDO_BLOCKS = 1_000_000;
    public static final int MAX_POINTS = 32;
    public static final int MAX_DEPTH = 64;
    /** How far (pixels) a face is followed each way from where it was clicked. */
    public static final int FACE_REACH = 256;

    /** The in-plane axes (u, v) of a plane across each axis: X → (z, y), Y → (x, z), Z → (x, y). */
    public static final int[] U = {2, 0, 0};
    public static final int[] V = {1, 2, 1};

    /** C2S: op, region type, the region (see the receiver), texture block id. */
    public static final Identifier EDIT_C2S = StationAnnouncer.id("shape_edit");
    /** C2S: undo my last shape edit. */
    public static final Identifier UNDO_C2S = StationAnnouncer.id("shape_undo");

    public static ShapeWandItem WAND;

    static final UUID CONSOLE = new UUID(0, 0);

    /** What a position held before an edit: its block, and its shape / block entity data / nudge (packed dx dy dz) if any. */
    record Saved(BlockPos pos, BlockState state, ShapeData data, net.minecraft.nbt.NbtCompound nbt, int nudge) {
        Saved(BlockPos pos, BlockState state, ShapeData data) {
            this(pos, state, data, null, 0);
        }
    }

    /** {@code full}: a paste — block entities and nudges are put back too, without neighbour updates. */
    private record Step(RegistryKey<World> world, List<Saved> blocks, boolean full) {
    }

    private static final Map<UUID, ArrayDeque<Step>> UNDO = new ConcurrentHashMap<>();

    private ShapeEdits() {
    }

    // ------------------------------------------------------------- regions

    /** What an edit covers: bounds in pixels (end exclusive) and a test per pixel. */
    public abstract static class Region {
        public final int[] lo = new int[3];
        public final int[] hi = new int[3];

        abstract boolean inside(int x, int y, int z);

        /** True when the block whose low corner is pixel (ox, oy, oz) lies wholly inside. */
        boolean whole(int ox, int oy, int oz) {
            return false;
        }

        /** True when every block not on the bounds' edge is {@link #whole}. */
        boolean plain() {
            return false;
        }

        Block texture(int x, int y, int z, Block chosen) {
            return chosen;
        }
    }

    public static Region box(int[] lo, int[] hi, int kind, int param) {
        Region region = new Region() {
            @Override
            boolean inside(int x, int y, int z) {
                return kind == BOX || ShapeEdits.inside(kind, param, lo, hi, x, y, z);
            }

            @Override
            boolean whole(int ox, int oy, int oz) {
                if (ox < lo[0] || oy < lo[1] || oz < lo[2] || ox + 16 > hi[0] || oy + 16 > hi[1] || oz + 16 > hi[2]) {
                    return false;
                }
                if (kind == BOX) {
                    return true;
                }
                // slopes and rounds are convex: a block with its eight corner pixels inside is inside
                for (int c = 0; c < 8; c++) {
                    if (!ShapeEdits.inside(kind, param, lo, hi, ox + ((c & 1) != 0 ? 15 : 0), oy + ((c & 2) != 0 ? 15 : 0),
                            oz + ((c & 4) != 0 ? 15 : 0))) {
                        return false;
                    }
                }
                return true;
            }

            @Override
            boolean plain() {
                return kind == BOX;
            }
        };
        System.arraycopy(lo, 0, region.lo, 0, 3);
        System.arraycopy(hi, 0, region.hi, 0, 3);
        return region;
    }

    /** A flat set of pixels (w × h from (u0, v0) on the plane across {@code axis}) given the depth a0..a1. */
    private static Region mask(int axis, int a0, int a1, int u0, int v0, int w, int h, BitSet bits, Block[] own) {
        int ua = U[axis];
        int va = V[axis];
        Region region = new Region() {
            private int index(int x, int y, int z) {
                int i = (ua == 0 ? x : ua == 1 ? y : z) - u0;
                int j = (va == 0 ? x : va == 1 ? y : z) - v0;
                return j * w + i;
            }

            @Override
            boolean inside(int x, int y, int z) {
                return bits.get(index(x, y, z));
            }

            @Override
            Block texture(int x, int y, int z, Block chosen) {
                Block mine = own == null ? null : own[index(x, y, z)];
                return mine == null ? chosen : mine;
            }
        };
        region.lo[axis] = a0;
        region.hi[axis] = a1;
        region.lo[ua] = u0;
        region.hi[ua] = u0 + w;
        region.lo[va] = v0;
        region.hi[va] = v0 + h;
        return region;
    }

    /**
     * An outline (corner points u, v, u, v… on the plane across {@code axis}, in pixels) with the depth
     * a0..a1. Pixel centres inside the outline count (even–odd, so a self-crossing outline leaves holes).
     * Null when it encloses nothing or is too wide.
     */
    public static Region outline(int axis, int a0, int a1, int[] points) {
        int n = points.length / 2;
        if (n < 3 || n > MAX_POINTS || axis < 0 || axis > 2) {
            return null;
        }
        int u0 = Integer.MAX_VALUE, v0 = Integer.MAX_VALUE, u1 = Integer.MIN_VALUE, v1 = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            u0 = Math.min(u0, points[i * 2]);
            u1 = Math.max(u1, points[i * 2]);
            v0 = Math.min(v0, points[i * 2 + 1]);
            v1 = Math.max(v1, points[i * 2 + 1]);
        }
        int w = u1 - u0;
        int h = v1 - v0;
        if (w <= 0 || h <= 0 || w > MAX_BLOCKS * 16 || h > MAX_BLOCKS * 16) {
            return null;
        }
        BitSet bits = new BitSet(w * h);
        double[] cross = new double[n];
        for (int j = 0; j < h; j++) {
            double cy = v0 + j + 0.5;
            int k = 0;
            for (int i = 0; i < n; i++) {
                int x1 = points[i * 2], y1 = points[i * 2 + 1];
                int x2 = points[(i + 1) % n * 2], y2 = points[(i + 1) % n * 2 + 1];
                if ((y1 <= cy) != (y2 <= cy)) {
                    cross[k++] = x1 + (cy - y1) * (x2 - x1) / (double) (y2 - y1);
                }
            }
            java.util.Arrays.sort(cross, 0, k);
            for (int c = 0; c + 1 < k; c += 2) {
                int from = Math.max(0, (int) Math.ceil(cross[c] - 0.5 - u0));
                int to = Math.min(w, (int) Math.ceil(cross[c + 1] - 0.5 - u0));
                if (to > from) {
                    bits.set(j * w + from, j * w + to);
                }
            }
        }
        return bits.isEmpty() ? null : mask(axis, a0, a1, u0, v0, w, h, bits, null);
    }

    /** A flat face: the connected surface pixels on one plane, and the texture behind each. */
    public static final class Face {
        public final Direction dir;
        /** The plane's coordinate (a pixel boundary) along the face's axis. */
        public final int plane;
        public final int u0, v0, w, h;
        public final BitSet bits;
        final Block[] own;

        Face(Direction dir, int plane, int u0, int v0, int w, int h, BitSet bits, Block[] own) {
            this.dir = dir;
            this.plane = plane;
            this.u0 = u0;
            this.v0 = v0;
            this.w = w;
            this.h = h;
            this.bits = bits;
            this.own = own;
        }

        public int axis() {
            return dir.getAxis().ordinal();
        }

        /** The face given a depth: outward (pulled out, in each pixel's own texture) or inward. */
        public Region region(int depth, boolean outward) {
            boolean up = (dir.getDirection() == Direction.AxisDirection.POSITIVE) == outward;
            return mask(axis(), up ? plane : plane - depth, up ? plane + depth : plane, u0, v0, w, h, bits, outward ? own : null);
        }
    }

    /** What fills world pixels, block by block (cached while one face is followed). */
    private static final class Lookup {
        private final BlockView world;
        private final HashMap<Long, Object> blocks = new HashMap<>();
        private final BlockPos.Mutable pos = new BlockPos.Mutable();

        Lookup(BlockView world) {
            this.world = world;
        }

        /** The texture filling a pixel, or null when it is empty (or not something the wand edits). */
        Block at(int x, int y, int z) {
            pos.set(x >> 4, y >> 4, z >> 4);
            Object block = blocks.computeIfAbsent(pos.asLong(), key -> {
                BlockState state = world.getBlockState(pos);
                if (state.getBlock() instanceof ShapeBlock) {
                    return ShapeBlock.data(world, pos);
                }
                return wholeBlock(state, world, pos) ? state.getBlock() : Boolean.FALSE;
            });
            if (block instanceof ShapeData data) {
                return data.get(x & 15, y & 15, z & 15) ? data.material(data.materialIndex(x & 15, y & 15, z & 15)) : null;
            }
            return block instanceof Block solid ? solid : null;
        }
    }

    /**
     * Follows the flat face that pixel (x, y, z) shows toward {@code dir}: every pixel on the same
     * plane that is filled with nothing in front of it, connected to the first, up to
     * {@link #FACE_REACH} pixels away. Null when that pixel is no surface. Runs on either side.
     */
    public static Face face(BlockView world, int x, int y, int z, Direction dir) {
        int axis = dir.getAxis().ordinal();
        int ua = U[axis];
        int va = V[axis];
        int[] seed = {x, y, z};
        int step = dir.getDirection() == Direction.AxisDirection.POSITIVE ? 1 : -1;
        int size = FACE_REACH * 2;
        int wu = seed[ua] - FACE_REACH;
        int wv = seed[va] - FACE_REACH;
        Lookup lookup = new Lookup(world);
        BitSet seen = new BitSet(size * size);
        BitSet on = new BitSet(size * size);
        Block[] own = new Block[size * size];
        int[] stack = new int[size * size];
        int top = 0;
        stack[top++] = FACE_REACH * size + FACE_REACH;
        seen.set(stack[0]);
        int[] p = new int[3];
        int i0 = size, j0 = size, i1 = -1, j1 = -1;
        while (top > 0) {
            int cell = stack[--top];
            int i = cell % size;
            int j = cell / size;
            p[axis] = seed[axis];
            p[ua] = wu + i;
            p[va] = wv + j;
            Block behind = lookup.at(p[0], p[1], p[2]);
            if (behind == null) {
                continue;
            }
            p[axis] += step;
            if (lookup.at(p[0], p[1], p[2]) != null) {
                continue;
            }
            on.set(cell);
            own[cell] = behind;
            i0 = Math.min(i0, i);
            i1 = Math.max(i1, i);
            j0 = Math.min(j0, j);
            j1 = Math.max(j1, j);
            if (i > 0 && !seen.get(cell - 1)) {
                seen.set(cell - 1);
                stack[top++] = cell - 1;
            }
            if (i < size - 1 && !seen.get(cell + 1)) {
                seen.set(cell + 1);
                stack[top++] = cell + 1;
            }
            if (j > 0 && !seen.get(cell - size)) {
                seen.set(cell - size);
                stack[top++] = cell - size;
            }
            if (j < size - 1 && !seen.get(cell + size)) {
                seen.set(cell + size);
                stack[top++] = cell + size;
            }
        }
        if (i1 < 0) {
            return null;
        }
        int w = i1 - i0 + 1;
        int h = j1 - j0 + 1;
        BitSet bits = new BitSet(w * h);
        Block[] cropped = new Block[w * h];
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int cell = (j + j0) * size + i + i0;
                if (on.get(cell)) {
                    bits.set(j * w + i);
                    cropped[j * w + i] = own[cell];
                }
            }
        }
        return new Face(dir, step > 0 ? seed[axis] + 1 : seed[axis], wu + i0, wv + j0, w, h, bits, cropped);
    }

    // ------------------------------------------------------------ plumbing

    static void register() {
        WAND = Registry.register(Registries.ITEM, StationAnnouncer.id("shape_wand"), new ShapeWandItem(new Item.Settings().maxCount(1)));
        ModContent.OPERATIONS_ENTRIES.add(WAND);

        // op, region type, then  box: 6 ints, kind, param  ·  outline: axis, a0, a1, n, n × (u, v)
        //  ·  face: the surface pixel x y z, direction, depth, outward?   — then the texture id
        ServerPlayNetworking.registerGlobalReceiver(EDIT_C2S, (server, player, handler, buf, responseSender) -> {
            int op = buf.readByte();
            int type = buf.readByte();
            int[] a;
            if (type == REGION_OUTLINE) {
                int axis = buf.readByte();
                int a0 = buf.readInt();
                int a1 = buf.readInt();
                int n = Math.min(MAX_POINTS, buf.readUnsignedByte());
                a = new int[3 + n * 2];
                a[0] = axis;
                a[1] = a0;
                a[2] = a1;
                for (int i = 0; i < n * 2; i++) {
                    a[3 + i] = buf.readInt();
                }
            } else if (type == REGION_FACE) {
                a = new int[]{buf.readInt(), buf.readInt(), buf.readInt(), buf.readByte(), buf.readUnsignedByte(), buf.readBoolean() ? 1 : 0};
            } else if (type == REGION_BEAM) {
                a = new int[]{buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(),
                        buf.readUnsignedByte(), buf.readUnsignedByte(), buf.readByte()};
            } else if (type == REGION_BALL) {
                a = new int[]{buf.readInt(), buf.readInt(), buf.readInt(), buf.readUnsignedByte(), buf.readBoolean() ? 1 : 0};
            } else {
                a = new int[]{buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readInt(), buf.readByte(),
                        buf.readByte()};
            }
            Identifier texture = buf.readIdentifier();
            server.execute(() -> {
                if (!Nudges.allowed(player)) {
                    player.sendMessage(Text.translatable("msg.station_announcer.shape.not_allowed"), true);
                    return;
                }
                if (op < CARVE || op > PAINT) {
                    return;
                }
                Region region = region(player.getServerWorld(), type, a);
                if (region == null) {
                    player.sendMessage(Text.translatable("msg.station_announcer.shape.nothing"), true);
                    return;
                }
                double cx = (region.lo[0] + region.hi[0]) / 32.0, cy = (region.lo[1] + region.hi[1]) / 32.0,
                        cz = (region.lo[2] + region.hi[2]) / 32.0;
                if (player.squaredDistanceTo(cx, cy, cz) > 160.0 * 160.0) {
                    return;
                }
                int[] result = apply(player.getServerWorld(), player, player.getUuid(), region, op,
                        Shapes.texture(Registries.BLOCK.get(texture)));
                player.sendMessage(message(result), true);
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(UNDO_C2S, (server, player, handler, buf, responseSender) ->
                server.execute(() -> player.sendMessage(undo(server.getWorlds(), player.getUuid()), true)));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> UNDO.remove(handler.player.getUuid()));
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> UNDO.clear());
        ShapeCopy.register();

        // Pixels everywhere.  /shape fill|carve|paint x0 y0 z0 x1 y1 z1 [kind param [block]]
        //   /shape face <op> x y z <direction 0-5> <depth> <outward 0|1> [block]
        //   /shape outline <op> <axis> <a0> <a1> <block> <u,v u,v …>     /shape undo
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) -> {
            var root = CommandManager.literal("shape").requires(source -> source.hasPermissionLevel(2));
            String[] verbs = {"carve", "fill", "paint"};
            for (int op = 0; op < verbs.length; op++) {
                int o = op;
                root.then(CommandManager.literal(verbs[op])
                        .then(CommandManager.argument("x0", IntegerArgumentType.integer())
                                .then(CommandManager.argument("y0", IntegerArgumentType.integer())
                                        .then(CommandManager.argument("z0", IntegerArgumentType.integer())
                                                .then(CommandManager.argument("x1", IntegerArgumentType.integer())
                                                        .then(CommandManager.argument("y1", IntegerArgumentType.integer())
                                                                .then(CommandManager.argument("z1", IntegerArgumentType.integer())
                                                                        .executes(c -> command(c, o, BOX, 0, null))
                                                                        .then(CommandManager.argument("kind", IntegerArgumentType.integer(0, 2))
                                                                                .then(CommandManager.argument("param", IntegerArgumentType.integer(0, 7))
                                                                                        .executes(c -> command(c, o, IntegerArgumentType.getInteger(c, "kind"),
                                                                                                IntegerArgumentType.getInteger(c, "param"), null))
                                                                                        .then(CommandManager.argument("block", StringArgumentType.greedyString())
                                                                                                .executes(c -> command(c, o, IntegerArgumentType.getInteger(c, "kind"),
                                                                                                        IntegerArgumentType.getInteger(c, "param"),
                                                                                                        StringArgumentType.getString(c, "block")))))))))))));
            }
            root.then(CommandManager.literal("face")
                    .then(CommandManager.argument("op", IntegerArgumentType.integer(0, 2))
                            .then(CommandManager.argument("x", IntegerArgumentType.integer())
                                    .then(CommandManager.argument("y", IntegerArgumentType.integer())
                                            .then(CommandManager.argument("z", IntegerArgumentType.integer())
                                                    .then(CommandManager.argument("direction", IntegerArgumentType.integer(0, 5))
                                                            .then(CommandManager.argument("depth", IntegerArgumentType.integer(1, MAX_DEPTH))
                                                                    .then(CommandManager.argument("outward", IntegerArgumentType.integer(0, 1))
                                                                            .executes(c -> run(c, REGION_FACE, new int[]{IntegerArgumentType.getInteger(c, "x"),
                                                                                    IntegerArgumentType.getInteger(c, "y"), IntegerArgumentType.getInteger(c, "z"),
                                                                                    IntegerArgumentType.getInteger(c, "direction"), IntegerArgumentType.getInteger(c, "depth"),
                                                                                    IntegerArgumentType.getInteger(c, "outward")}, null))
                                                                            .then(CommandManager.argument("block", IdentifierArgumentType.identifier())
                                                                                    .executes(c -> run(c, REGION_FACE, new int[]{IntegerArgumentType.getInteger(c, "x"),
                                                                                            IntegerArgumentType.getInteger(c, "y"), IntegerArgumentType.getInteger(c, "z"),
                                                                                            IntegerArgumentType.getInteger(c, "direction"), IntegerArgumentType.getInteger(c, "depth"),
                                                                                            IntegerArgumentType.getInteger(c, "outward")},
                                                                                            IdentifierArgumentType.getIdentifier(c, "block"))))))))))));
            root.then(CommandManager.literal("outline")
                    .then(CommandManager.argument("op", IntegerArgumentType.integer(0, 2))
                            .then(CommandManager.argument("axis", IntegerArgumentType.integer(0, 2))
                                    .then(CommandManager.argument("a0", IntegerArgumentType.integer())
                                            .then(CommandManager.argument("a1", IntegerArgumentType.integer())
                                                    .then(CommandManager.argument("block", IdentifierArgumentType.identifier())
                                                            .then(CommandManager.argument("points", StringArgumentType.greedyString())
                                                                    .executes(c -> {
                                                                        String[] parts = StringArgumentType.getString(c, "points").trim().split("[ ,]+");
                                                                        int[] a = new int[3 + parts.length];
                                                                        a[0] = IntegerArgumentType.getInteger(c, "axis");
                                                                        a[1] = IntegerArgumentType.getInteger(c, "a0");
                                                                        a[2] = IntegerArgumentType.getInteger(c, "a1");
                                                                        try {
                                                                            for (int i = 0; i < parts.length; i++) {
                                                                                a[3 + i] = Integer.parseInt(parts[i]);
                                                                            }
                                                                        } catch (NumberFormatException e) {
                                                                            return 0;
                                                                        }
                                                                        return run(c, REGION_OUTLINE, a, IdentifierArgumentType.getIdentifier(c, "block"));
                                                                    }))))))));
            // any region by its numbers (beam, ball…):  /shape region <op> <type> <block> <numbers…>
            root.then(CommandManager.literal("region")
                    .then(CommandManager.argument("op", IntegerArgumentType.integer(0, 2))
                            .then(CommandManager.argument("type", IntegerArgumentType.integer(0, 4))
                                    .then(CommandManager.argument("block", IdentifierArgumentType.identifier())
                                            .then(CommandManager.argument("numbers", StringArgumentType.greedyString())
                                                    .executes(c -> {
                                                        int[] a = ShapeCopy.numbers(StringArgumentType.getString(c, "numbers"));
                                                        return a == null ? 0 : run(c, IntegerArgumentType.getInteger(c, "type"), a,
                                                                IdentifierArgumentType.getIdentifier(c, "block"));
                                                    }))))));
            ShapeCopy.commands(root);
            root.then(CommandManager.literal("undo").executes(c -> {
                ServerPlayerEntity player = c.getSource().getPlayer();
                Text text = undo(c.getSource().getServer().getWorlds(), player == null ? CONSOLE : player.getUuid());
                c.getSource().sendFeedback(() -> text, false);
                return 1;
            }));
            dispatcher.register(root);
        });
    }

    /** Builds the region a packet or command describes; null when it describes nothing usable. */
    private static Region region(ServerWorld world, int type, int[] a) {
        if (type == REGION_OUTLINE) {
            return a.length < 9 || a[2] <= a[1] ? null : outline(a[0], a[1], a[2], java.util.Arrays.copyOfRange(a, 3, a.length));
        }
        if (type == REGION_BEAM) {
            return a.length < 9 || a[8] < 0 || a[8] > 5 ? null : beam(new int[]{a[0], a[1], a[2]}, new int[]{a[3], a[4], a[5]}, a[6], a[7],
                    Direction.byId(a[8]));
        }
        if (type == REGION_BALL) {
            return a.length < 5 ? null : ball(a[0], a[1], a[2], a[3], a[4] != 0);
        }
        if (a.length < 6) {
            return null;
        }
        if (type == REGION_FACE) {
            if (a[3] < 0 || a[3] > 5 || a[4] < 1 || a[4] > MAX_DEPTH) {
                return null;
            }
            Face face = face(world, a[0], a[1], a[2], Direction.byId(a[3]));
            return face == null ? null : face.region(a[4], a[5] != 0);
        }
        int[] lo = new int[3];
        int[] hi = new int[3];
        for (int i = 0; i < 3; i++) {
            lo[i] = Math.min(a[i], a[i + 3]);
            hi[i] = Math.max(a[i], a[i + 3]);
        }
        return box(lo, hi, a.length > 6 ? a[6] : BOX, a.length > 7 ? a[7] : 0);
    }

    /**
     * The frame of a bar from a to b (pixels) that stands out of a surface facing {@code out}:
     * {along x y z, across x y z, outward x y z, length} — unit vectors. When the bar runs straight
     * out of the surface there is no "outward" side and it is centred both ways (length &lt; 0 marks that
     * by a negative last-but-one flag: element 10 = 1).
     */
    public static double[] beamFrame(int[] a, int[] b, Direction out) {
        double dx = b[0] - a[0], dy = b[1] - a[1], dz = b[2] - a[2];
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-6) {
            return null;
        }
        dx /= len;
        dy /= len;
        dz /= len;
        double nx = out.getOffsetX(), ny = out.getOffsetY(), nz = out.getOffsetZ();
        // across = out × along
        double ax = ny * dz - nz * dy, ay = nz * dx - nx * dz, az = nx * dy - ny * dx;
        double al = Math.sqrt(ax * ax + ay * ay + az * az);
        boolean centred = al < 0.05;
        if (centred) {
            // straight out of the surface: any side will do
            double ox = Math.abs(dx) < 0.9 ? 1 : 0, oz = Math.abs(dx) < 0.9 ? 0 : 1;
            ax = -(dy * oz);
            ay = dx * oz - dz * ox;
            az = dy * ox;
            al = Math.sqrt(ax * ax + ay * ay + az * az);
        }
        ax /= al;
        ay /= al;
        az /= al;
        // outward = along × across
        double mx = dy * az - dz * ay, my = dz * ax - dx * az, mz = dx * ay - dy * ax;
        return new double[]{dx, dy, dz, ax, ay, az, mx, my, mz, len, centred ? 1 : 0};
    }

    /** A bar {@code width} across and {@code height} out of the surface, between two points on it. */
    public static Region beam(int[] a, int[] b, int width, int height, Direction out) {
        double[] f = beamFrame(a, b, out);
        if (f == null || width < 1 || height < 1 || width > MAX_WIDTH || height > MAX_WIDTH) {
            return null;
        }
        boolean centred = f[10] != 0;
        double half = width / 2.0;
        Region region = new Region() {
            @Override
            boolean inside(int x, int y, int z) {
                double px = x + 0.5 - a[0], py = y + 0.5 - a[1], pz = z + 0.5 - a[2];
                double t = px * f[0] + py * f[1] + pz * f[2];
                if (t < 0 || t > f[9]) {
                    return false;
                }
                double across = px * f[3] + py * f[4] + pz * f[5];
                if (Math.abs(across) > half) {
                    return false;
                }
                double outward = px * f[6] + py * f[7] + pz * f[8];
                return centred ? Math.abs(outward) <= height / 2.0 : outward >= 0 && outward <= height;
            }
        };
        int reach = width + height + 1;
        for (int i = 0; i < 3; i++) {
            region.lo[i] = Math.min(a[i], b[i]) - reach;
            region.hi[i] = Math.max(a[i], b[i]) + reach;
        }
        return region;
    }

    /** A blob of the given radius round a point: a ball, or a cube. */
    public static Region ball(int cx, int cy, int cz, int radius, boolean square) {
        if (radius < 1 || radius > MAX_RADIUS) {
            return null;
        }
        Region region = new Region() {
            @Override
            boolean inside(int x, int y, int z) {
                if (square) {
                    return true;
                }
                double dx = x + 0.5 - cx, dy = y + 0.5 - cy, dz = z + 0.5 - cz;
                return dx * dx + dy * dy + dz * dz <= radius * (double) radius;
            }
        };
        int[] c = {cx, cy, cz};
        for (int i = 0; i < 3; i++) {
            region.lo[i] = c[i] - radius;
            region.hi[i] = c[i] + radius;
        }
        return region;
    }

    private static int command(CommandContext<ServerCommandSource> c, int op, int kind, int param, String block) {
        int[] a = {IntegerArgumentType.getInteger(c, "x0"), IntegerArgumentType.getInteger(c, "y0"), IntegerArgumentType.getInteger(c, "z0"),
                IntegerArgumentType.getInteger(c, "x1"), IntegerArgumentType.getInteger(c, "y1"), IntegerArgumentType.getInteger(c, "z1"),
                kind, param};
        return edit(c, REGION_BOX, a, op, block == null ? null : Identifier.tryParse(block.trim()));
    }

    private static int run(CommandContext<ServerCommandSource> c, int type, int[] a, Identifier block) {
        return edit(c, type, a, IntegerArgumentType.getInteger(c, "op"), block);
    }

    private static int edit(CommandContext<ServerCommandSource> c, int type, int[] a, int op, Identifier block) {
        Region region = region(c.getSource().getWorld(), type, a);
        if (region == null) {
            c.getSource().sendFeedback(() -> Text.translatable("msg.station_announcer.shape.nothing"), false);
            return 0;
        }
        Block texture = block == null ? Blocks.SMOOTH_STONE : Shapes.texture(Registries.BLOCK.get(block));
        ServerPlayerEntity player = c.getSource().getPlayer();
        long start = System.nanoTime();
        int[] result = apply(c.getSource().getWorld(), player, player == null ? CONSOLE : player.getUuid(), region, op, texture);
        long ms = (System.nanoTime() - start) / 1_000_000;
        c.getSource().sendFeedback(() -> message(result).copy().append(" (" + ms + " ms)"), false);
        return Math.max(0, result[0]);
    }

    static Text message(int[] result) {
        if (result[0] < 0) {
            return Text.translatable("msg.station_announcer.shape.too_big", MAX_BLOCKS);
        }
        return result[1] == 0 ? Text.translatable("msg.station_announcer.shape.edited", result[0])
                : Text.translatable("msg.station_announcer.shape.edited_skipped", result[0], result[1]);
    }

    /** Is pixel (x, y, z) inside the slope or round drawn in the box lo..hi? Pixel centres decide. */
    private static boolean inside(int kind, int param, int[] lo, int[] hi, int x, int y, int z) {
        if (kind == SLOPE) {
            double along = switch (param & 3) {
                case 0 -> 1 - (z + 0.5 - lo[2]) / (hi[2] - lo[2]);
                case 1 -> (x + 0.5 - lo[0]) / (hi[0] - lo[0]);
                case 2 -> (z + 0.5 - lo[2]) / (hi[2] - lo[2]);
                default -> 1 - (x + 0.5 - lo[0]) / (hi[0] - lo[0]);
            };
            double height = (y + 0.5 - lo[1]) / (hi[1] - lo[1]);
            return ((param & SLOPE_CEILING) != 0 ? 1 - height : height) <= along + 1e-9;
        }
        if (kind == ROUND) {
            int[] size = {hi[0] - lo[0], hi[1] - lo[1], hi[2] - lo[2]};
            // parameter 0–2: the round runs east–west / up / north–south; 3: along the longest side (ties: upright)
            int axis = (param & 3) < 3 ? param & 3 : size[1] >= size[0] && size[1] >= size[2] ? 1 : size[0] >= size[2] ? 0 : 2;
            double sum = 0;
            int[] p = {x, y, z};
            for (int i = 0; i < 3; i++) {
                if (i != axis) {
                    double r = size[i] / 2.0;
                    double d = (p[i] + 0.5 - lo[i] - r) / r;
                    sum += d * d;
                }
            }
            return sum <= 1.0 + 1e-9;
        }
        return true;
    }

    /**
     * Applies one edit. Returns {changed blocks, skipped blocks}; {-1, 0} when the region is too big.
     * Skipped: blocks that are neither air, a solid full block nor a Shape Block (a fence, a chest…) and
     * positions the player may not build at.
     */
    public static int[] apply(ServerWorld world, ServerPlayerEntity player, UUID who, Region region, int op, Block texture) {
        int[] lo = region.lo;
        int[] hi = region.hi;
        long total = 1;
        long inner = 1;
        for (int i = 0; i < 3; i++) {
            if (hi[i] <= lo[i] || hi[i] - lo[i] > MAX_BLOCKS * 16) {
                return new int[]{-1, 0};
            }
            total *= Math.floorDiv(hi[i] - 1, 16) - Math.floorDiv(lo[i], 16) + 1;
            inner *= Math.max(0, Math.floorDiv(hi[i], 16) - Math.floorDiv(lo[i] + 15, 16));
        }
        if (total > MAX_TOTAL || (region.plain() ? total - inner : total) > MAX_WORKED) {
            return new int[]{-1, 0};
        }
        BlockState plain = texture.getDefaultState();
        if (!wholeBlock(plain, world, BlockPos.ORIGIN)) {
            plain = null;
        }
        List<Saved> saved = new ArrayList<>();
        int skipped = 0;
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (int by = Math.floorDiv(lo[1], 16); by <= Math.floorDiv(hi[1] - 1, 16); by++) {
            for (int bz = Math.floorDiv(lo[2], 16); bz <= Math.floorDiv(hi[2] - 1, 16); bz++) {
                for (int bx = Math.floorDiv(lo[0], 16); bx <= Math.floorDiv(hi[0] - 1, 16); bx++) {
                    pos.set(bx, by, bz);
                    if (world.isOutOfHeightLimit(pos) || (player != null && !world.canPlayerModifyAt(player, pos))) {
                        skipped++;
                        continue;
                    }
                    BlockState state = world.getBlockState(pos);
                    boolean shape = state.getBlock() instanceof ShapeBlock;
                    boolean empty = !shape && (state.isAir() || state.isReplaceable());
                    boolean solid = !shape && !empty && wholeBlock(state, world, pos);
                    if (!shape && !empty && !solid) {
                        skipped++;
                        continue;
                    }
                    if (empty && op != FILL) {
                        continue;
                    }
                    int ox = bx * 16, oy = by * 16, oz = bz * 16;
                    // a block wholly inside is swapped, no pixel work (its own texture per pixel never applies there)
                    if (region.whole(ox, oy, oz) && (op == CARVE || plain != null && (op == FILL || solid))) {
                        BlockState next = op == CARVE ? Blocks.AIR.getDefaultState() : plain;
                        if (next != state) {
                            saved.add(new Saved(pos.toImmutable(), state, shape ? ShapeBlock.data(world, pos) : null));
                            world.setBlockState(pos, next, Block.NOTIFY_LISTENERS);
                        }
                        continue;
                    }
                    ShapeData before = shape ? ShapeBlock.data(world, pos) : null;
                    ShapeData.Edit edit = shape ? before.edit() : empty ? ShapeData.blank() : ShapeData.solid(state.getBlock());
                    for (int y = Math.max(lo[1], oy); y < Math.min(hi[1], oy + 16); y++) {
                        for (int z = Math.max(lo[2], oz); z < Math.min(hi[2], oz + 16); z++) {
                            for (int x = Math.max(lo[0], ox); x < Math.min(hi[0], ox + 16); x++) {
                                if (!region.inside(x, y, z)) {
                                    continue;
                                }
                                if (op == CARVE) {
                                    edit.set(x - ox, y - oy, z - oz, null);
                                } else if (op == FILL) {
                                    edit.set(x - ox, y - oy, z - oz, region.texture(x, y, z, texture));
                                } else if (edit.get(x - ox, y - oy, z - oz)) {
                                    edit.set(x - ox, y - oy, z - oz, texture);
                                }
                            }
                        }
                    }
                    if (!edit.changed()) {
                        continue;
                    }
                    ShapeData after = edit.build();
                    BlockPos at = pos.toImmutable();
                    saved.add(new Saved(at, state, before));
                    put(world, at, state, after);
                }
            }
        }
        remember(world, who, saved, false);
        return new int[]{saved.size(), skipped};
    }

    /** Puts one edit on a player's undo stack. */
    static void remember(ServerWorld world, UUID who, List<Saved> saved, boolean full) {
        if (!saved.isEmpty()) {
            ArrayDeque<Step> steps = UNDO.computeIfAbsent(who, key -> new ArrayDeque<>());
            steps.push(new Step(world.getRegistryKey(), saved, full));
            long kept = 0;
            int keep = 0;
            for (Step step : steps) {
                kept += step.blocks().size();
                if (keep >= UNDO_DEPTH || (keep > 0 && kept > UNDO_BLOCKS)) {
                    break;
                }
                keep++;
            }
            while (steps.size() > keep) {
                steps.removeLast();
            }
        }
    }

    /** Writes a shape at {@code pos} as the cheapest block that shows it: air, an ordinary block, or a Shape Block. */
    /**
     * A plain block the wand may carve and that a full shape of one texture turns back into: a whole
     * cube with nothing in it. See-through cubes count (glass of every colour, ice, leaves).
     */
    public static boolean wholeBlock(BlockState state, net.minecraft.world.BlockView world, BlockPos pos) {
        return !state.isAir() && !state.hasBlockEntity() && state.getFluidState().isEmpty() && state.isFullCube(world, pos);
    }

    static void put(ServerWorld world, BlockPos pos, BlockState current, ShapeData shape) {
        if (shape.isEmpty()) {
            world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
            return;
        }
        if (shape.isFull() && shape.paletteSize() == 1) {
            BlockState plain = shape.material().getDefaultState();
            if (wholeBlock(plain, world, pos)) {
                world.setBlockState(pos, plain, Block.NOTIFY_ALL);
                return;
            }
        }
        if (!(current.getBlock() instanceof ShapeBlock)) {
            world.setBlockState(pos, Shapes.BLOCK.getDefaultState(), Block.NOTIFY_ALL);
        }
        if (world.getBlockEntity(pos) instanceof ShapeBlockEntity entity) {
            entity.set(shape);
        }
    }

    private static Text undo(Iterable<ServerWorld> worlds, UUID who) {
        ArrayDeque<Step> steps = UNDO.get(who);
        if (steps == null || steps.isEmpty()) {
            return Text.translatable("msg.station_announcer.shape.nothing_to_undo");
        }
        Step step = steps.pop();
        int flags = step.full() ? Block.NOTIFY_LISTENERS | Block.FORCE_STATE
                : step.blocks().size() > 4096 ? Block.NOTIFY_LISTENERS : Block.NOTIFY_ALL;
        for (ServerWorld world : worlds) {
            if (world.getRegistryKey() != step.world()) {
                continue;
            }
            for (int i = step.blocks().size() - 1; i >= 0; i--) {
                Saved block = step.blocks().get(i);
                if (step.full()) {
                    ShapeCopy.restore(world, block);
                    continue;
                }
                world.setBlockState(block.pos(), block.state(), flags);
                if (block.data() != null && world.getBlockEntity(block.pos()) instanceof ShapeBlockEntity entity) {
                    entity.set(block.data());
                }
            }
        }
        return Text.translatable("msg.station_announcer.shape.undone", step.blocks().size());
    }
}
