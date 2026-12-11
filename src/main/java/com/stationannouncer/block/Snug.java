package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * "Snug" blocks slide onto what carries them. A turnstile above a bottom slab drops
 * the half block onto the slab; a bench in front of a half-thick wall slides back
 * until it touches it. Nothing is stored: the offset is derived from the neighbour's
 * collision shape every time, so removing the slab puts the block back, and no block
 * state or block entity is spent on it.
 *
 * <p>Everything that must agree asks {@link #offset}: the shapes
 * ({@link Placement#shift} from {@code mixin/AbstractBlockStateNudgeMixin}), the mesh
 * ({@code client/render/SnugModel}, a Fabric renderer transform — needs Indium beside
 * Sodium), block entity renderers, and anything the block positions itself (a seat).</p>
 *
 * <p>A snug block standing on another snug block (a turnstile's upper half on its
 * lower half, a wall panel on the panel below) drops by as much as the one below, so
 * tall things move in one piece. Sideways, a snug block never settles onto another snug
 * block: two facing each other would ask each other for their shape forever.</p>
 */
public final class Snug {
    public static final Direction[] FLOOR = {Direction.DOWN};

    private static final Map<Block, Function<BlockState, Direction[]>> RULES = new IdentityHashMap<>();
    /** Two-cell things (vanilla {@code half}) whose upper cell slides exactly as its lower cell does. */
    private static final java.util.Set<Block> WHOLE = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    /** Gaps smaller than this are not worth a shifted shape; larger than MAX means "nothing there". */
    private static final double MIN = 1.0 / 64.0;
    private static final double MAX = 15.0 / 16.0;
    /** How many snug blocks a stack may pass its drop up through. */
    private static final int MAX_STACK = 16;

    private Snug() {
    }

    /**
     * Makes a block snug. {@code supports} names the sides that carry it for a state
     * (DOWN for anything standing on the floor, the back for things against a wall).
     * Call during registration, before any world exists.
     */
    public static void register(Block block, Function<BlockState, Direction[]> supports) {
        RULES.put(block, supports);
    }

    /** A block that only stands on the floor. */
    public static void registerFloor(Block block) {
        RULES.put(block, state -> FLOOR);
    }

    /**
     * A two-block-high thing hung on what is behind it (a poster frame on a column): the
     * lower cell measures the gap, the upper cell goes with it, so the thing never splits.
     */
    public static void registerHung(Block block, Function<BlockState, Direction> back) {
        RULES.put(block, state -> new Direction[]{back.apply(state)});
        WHOLE.add(block);
    }

    public static boolean applies(Block block) {
        return RULES.containsKey(block);
    }

    /** How far the block at {@code pos} slides, in blocks ({@link Vec3d#ZERO} = stays). */
    public static Vec3d offset(BlockView world, BlockPos pos, BlockState state) {
        Function<BlockState, Direction[]> rule = RULES.get(state.getBlock());
        if (rule == null || world == null) {
            return Vec3d.ZERO;
        }
        if (WHOLE.contains(state.getBlock())
                && state.get(net.minecraft.state.property.Properties.DOUBLE_BLOCK_HALF)
                == net.minecraft.block.enums.DoubleBlockHalf.UPPER) {
            BlockState lower = world.getBlockState(pos.down());
            if (lower.isOf(state.getBlock())) {
                pos = pos.down();
                state = lower;
            }
        }
        double x = 0;
        double y = 0;
        double z = 0;
        for (Direction side : rule.apply(state)) {
            if (side == Direction.DOWN) {
                y -= drop(world, pos, 0);
                continue;
            }
            double gap = gap(world, pos.offset(side), side);
            x += side.getOffsetX() * gap;
            y += side.getOffsetY() * gap;
            z += side.getOffsetZ() * gap;
        }
        return x == 0 && y == 0 && z == 0 ? Vec3d.ZERO : new Vec3d(x, y, z);
    }

    /** How far a floor-standing snug block at {@code pos} drops: onto the floor, or with the snug block it stands on. */
    private static double drop(BlockView world, BlockPos pos, int depth) {
        BlockPos below = pos.down();
        BlockState neighbour = world.getBlockState(below);
        Function<BlockState, Direction[]> rule = RULES.get(neighbour.getBlock());
        if (rule == null) {
            return gap(world, below, neighbour, Direction.DOWN);
        }
        if (depth >= MAX_STACK) {
            return 0;
        }
        for (Direction side : rule.apply(neighbour)) {
            if (side == Direction.DOWN) {
                return drop(world, below, depth + 1);
            }
        }
        return 0;
    }

    private static double gap(BlockView world, BlockPos neighbourPos, Direction side) {
        BlockState neighbour = world.getBlockState(neighbourPos);
        return RULES.containsKey(neighbour.getBlock()) ? 0 : gap(world, neighbourPos, neighbour, side);
    }

    /** The empty depth between our cell and the (not snug) neighbour's body, looking toward {@code side}. */
    private static double gap(BlockView world, BlockPos neighbourPos, BlockState neighbour, Direction side) {
        if (neighbour.isAir()) {
            return 0;
        }
        VoxelShape shape = neighbour.getCollisionShape(world, neighbourPos);
        if (shape.isEmpty()) {
            return 0;
        }
        Direction.Axis axis = side.getAxis();
        double gap = side.getDirection() == Direction.AxisDirection.NEGATIVE ? 1.0 - shape.getMax(axis) : shape.getMin(axis);
        if (!(world instanceof World)) {
            // A chunk-mesh region: shapes come back unmoved there, so add the neighbour's nudge by hand.
            Vec3d nudge = Nudge.offset(Nudge.CLIENT, neighbourPos, neighbour);
            if (nudge != Vec3d.ZERO) {
                gap += nudge.getComponentAlongAxis(axis) * side.getDirection().offset();
            }
        }
        return gap < MIN || gap > MAX ? 0 : gap;
    }
}
