package com.stationannouncer.block;

import com.stationannouncer.StationAnnouncer;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.BlockView;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.World;


/**
 * A block pushed off the grid: a per-position offset in pixels (1/16 block), set with
 * the Nudge tool. The block stays ONE ordinary block in its own cell — no block state,
 * no block entity — and three things read the offset: its shapes
 * ({@code mixin/AbstractBlockStateNudgeMixin}), its chunk mesh
 * ({@code client/render/SnugModel}, needs Indium beside Sodium) and its block entity
 * renderer ({@code mixin/BlockEntityRenderDispatcherNudgeMixin}).
 *
 * <p>The offsets of a world live in one immutable {@link Long2LongMap}
 * (position → {@link #pack packed value}) that is REPLACED on every change, so the
 * mesh threads and the shape queries read it without locking. Server worlds carry
 * theirs in a mixin field ({@link Holder}); every client world reads {@link #CLIENT}.
 * A value names the block it was made for (raw registry id): whatever else ends up
 * at that position is not moved.</p>
 */
public final class Nudge {
    /** On {@code World} (mixin): the server-side offsets of that world, null = none. */
    public interface Holder {
        Long2LongMap stationAnnouncer$nudges();

        void stationAnnouncer$setNudges(Long2LongMap map);
    }

    /** Furthest a block may be pushed along an axis, in pixels. */
    public static final int MAX = 16;
    /** The client's copy for the world it is in (null = none). Written on the client thread only. */
    public static volatile Long2LongMap CLIENT;


    private Nudge() {
    }

    /** On every block state (mixin): "a block of this kind has been moved somewhere", see {@link #mark}. */
    public interface Movable {
        void stationAnnouncer$setMovable();
    }

    /**
     * Blocks the tool may move: ANY mod's and vanilla's, except air, fluids and full
     * opaque cubes (neighbours cull their faces against those, a moved one would leave
     * holes). The model wrapper uses the same test, so shape and mesh always agree.
     */
    public static boolean eligible(Block block) {
        BlockState state = block.getDefaultState();
        if (state.isAir() || block instanceof net.minecraft.block.FluidBlock) {
            return false;
        }
        return !(state.isOpaque() && state.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN));
    }

    /** Ours: these always answer "my shape may stick out of my cell" (they are few). */
    public static boolean own(Block block) {
        return StationAnnouncer.MOD_ID.equals(Registries.BLOCK.getId(block).getNamespace()) && eligible(block);
    }

    /**
     * Tells the states of every block in {@code map} that their shape may now stick out
     * of its cell (vanilla's entity collision skips neighbouring cells otherwise). Only
     * kinds of block that really were moved pay for that, not every plant and torch in
     * the game. Never unset; call wherever a map is published.
     */
    public static void mark(Long2LongMap map) {
        if (map == null) {
            return;
        }
        int last = -1;
        for (long value : map.values()) {
            int raw = (int) (value >>> 24);
            if (raw == last) {
                continue;
            }
            last = raw;
            for (BlockState state : Registries.BLOCK.get(raw).getStateManager().getStates()) {
                ((Movable) (Object) state).stationAnnouncer$setMovable();
            }
        }
    }

    /** dx,dy,dz in pixels (−MAX..MAX) + the block they belong to. Never 0 for a real offset. */
    public static long pack(Block block, int dx, int dy, int dz) {
        return ((long) Registries.BLOCK.getRawId(block) << 24) | ((dx & 0xFFL) << 16) | ((dy & 0xFFL) << 8) | (dz & 0xFFL);
    }

    public static int dx(long value) {
        return (byte) (value >> 16);
    }

    public static int dy(long value) {
        return (byte) (value >> 8);
    }

    public static int dz(long value) {
        return (byte) value;
    }

    private static Long2LongMap mapOf(BlockView view) {
        if (!(view instanceof World world)) {
            return null;
        }
        return world.isClient ? CLIENT : ((Holder) world).stationAnnouncer$nudges();
    }

    /** The packed offset that applies to {@code state} at {@code pos}, 0 = none. */
    public static long value(Long2LongMap map, BlockPos pos, BlockState state) {
        if (map == null) {
            return 0;
        }
        long value = map.get(pos.asLong());
        if (value == 0 || (int) (value >>> 24) != Registries.BLOCK.getRawId(state.getBlock())) {
            return 0;
        }
        return (value & 0xFFFFFFL) == 0 ? 0 : value;
    }

    public static Vec3d offset(BlockView view, BlockPos pos, BlockState state) {
        return offset(mapOf(view), pos, state);
    }

    /** In blocks; {@link Vec3d#ZERO} (the same instance) when the block sits on the grid. */
    public static Vec3d offset(Long2LongMap map, BlockPos pos, BlockState state) {
        long value = value(map, pos, state);
        return value == 0 ? Vec3d.ZERO : new Vec3d(dx(value) / 16.0, dy(value) / 16.0, dz(value) / 16.0);
    }

    /** True when {@code world} has no nudged blocks at all (the common case: one field read). */
    public static boolean none(World world) {
        return (world.isClient ? CLIENT : ((Holder) world).stationAnnouncer$nudges()) == null;
    }
}
