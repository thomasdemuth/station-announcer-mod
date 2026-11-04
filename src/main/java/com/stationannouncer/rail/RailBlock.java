package com.stationannouncer.rail;

import net.minecraft.block.BlockState;
import net.minecraft.block.StairsBlock;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A handrail block that can shape itself (subway handrails, ramp rails): the
 * item's Auto and Run modes ask it for the state that fits a cell, and placing
 * or breaking a rail asks the rails beside it to turn corners or straighten.
 */
public interface RailBlock {
    /** The state for {@code pos}: stairs / ramp under it, rails beside it, then the hint. */
    BlockState autoState(BlockView view, BlockPos pos, RailHint hint);

    /** A rough state for a run cell before its neighbours exist (FLAT along {@code walk}). */
    BlockState provisional(Direction walk);

    /** Number of shapes the item can force (after Auto and Run). */
    int manualShapes();

    /** Lang key of manual shape {@code index}. */
    String shapeKey(int index);

    /** A neighbour changed: a flat rail may turn a corner, a corner may straighten. */
    void refreshTurn(World world, BlockPos pos);

    /** Ascent of a stair block a rail can climb over (subway, vanilla and material stairs), else null. */
    @Nullable
    static Direction stairAscent(BlockState state) {
        if (state.getBlock() instanceof com.stationannouncer.block.SubwayStairBlock) {
            return state.get(com.stationannouncer.block.SubwayStairBlock.FACING);
        }
        if (state.getBlock() instanceof StairsBlock && state.get(StairsBlock.HALF) == BlockHalf.BOTTOM) {
            return state.get(StairsBlock.FACING);
        }
        return null;
    }

    /** Refresh the rails on the four sides of {@code pos}. */
    static void refreshAround(World world, BlockPos pos) {
        if (world.isClient || RailRun.building()) {
            return;
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos p = pos.offset(d);
            BlockState s = world.getBlockState(p);
            if (s.getBlock() instanceof RailBlock rail) {
                rail.refreshTurn(world, p);
            }
        }
    }
}
