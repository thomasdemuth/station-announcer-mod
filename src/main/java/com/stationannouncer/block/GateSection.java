package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.DoorHinge;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

/**
 * Anything that forms part of a fare-control run: the dividing walls, the
 * doors and the track gate.
 *
 * <p>It exists so they can see each other across the package split (the doors
 * live in the MTR package, the walls do not need MTR at all) and so a run
 * shares ONE post at each joint rather than standing two side by side.</p>
 *
 * <h2>The join rule</h2>
 * Sections join when their panels run along the same axis - which way each one
 * FACES does not matter (the doors face wherever the player looked, so a run
 * often holds a door turned the other way). A post stands on the boundary
 * between two cells, and exactly one of the two cells owns it:
 * <ol>
 *   <li>a track gate never draws a boundary post; its neighbour draws one
 *       unless the gate's own hinge post already stands on that edge;</li>
 *   <li>a door beats a wall - a doorway carries both of its posts;</li>
 *   <li>two of a kind facing the SAME way: the cell that has the boundary on
 *       its LEFT (the original rule - every section draws its left post);</li>
 *   <li>two of a kind facing OPPOSITE ways (the boundary is then the left of
 *       both, or the right of both): the cell facing north or east.</li>
 * </ol>
 * Every clause reads only the two cells' blocks and facings, so the result is
 * the same whichever was placed first. Whether the owner actually draws is its
 * own business (a wall follows its post spacing, a door always draws).
 */
public interface GateSection {
    /**
     * Doors only: whether the door draws the post on its left edge. Replaces
     * the doors' old {@code left} flag (which their models never read) one for
     * one, so the state count is unchanged, and it defaults to true, so a door
     * saved before it existed loads drawing its left post as it always did.
     */
    BooleanProperty LEFT_POST = BooleanProperty.of("left_post");

    /** Whether {@code state} is a section whose panel runs along the same axis as one facing {@code facing}. */
    static boolean joins(BlockState state, Direction facing) {
        if (!(state.getBlock() instanceof GateSection) || !state.contains(GateWallBlock.FACING)) {
            return false;
        }
        return state.get(GateWallBlock.FACING).getAxis() == facing.getAxis();
    }

    /**
     * Whether the cell asking owns the post on the boundary it shares with
     * {@code neighbour}, which stands in direction {@code toward} and
     * {@link #joins} it.
     *
     * @param door   the asking cell is a door (anything but a wall)
     * @param facing the asking cell's facing
     */
    static boolean ownsPost(boolean door, Direction facing, Direction toward, BlockState neighbour) {
        Block block = neighbour.getBlock();
        Direction other = neighbour.get(GateWallBlock.FACING);
        if (block instanceof TrackWarningGateBlock) {
            Direction hingeEdge = neighbour.get(TrackWarningGateBlock.HINGE) == DoorHinge.LEFT
                    ? other.rotateYCounterclockwise() : other.rotateYClockwise();
            return hingeEdge != toward.getOpposite();
        }
        boolean otherDoor = !(block instanceof GateWallBlock);
        if (door != otherDoor) {
            return door;
        }
        if (other == facing) {
            return toward == facing.rotateYCounterclockwise();
        }
        return facing == Direction.NORTH || facing == Direction.EAST;
    }

    /**
     * Re-spaces the uprights of the runs through {@code pos} after a section
     * was added there or taken away. A wall's post spacing counts cells from
     * the end of its run, and a neighbour update only reaches the cells next
     * to the change - without this the spacing depended on the order the run
     * was built in. Every section calls it from onBlockAdded/onStateReplaced
     * when the BLOCK changed (not on its own state changes).
     */
    static void respace(World world, BlockPos pos) {
        if (world.isClient) {
            return;
        }
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos cell = pos;
            for (int i = 0; i < 48; i++) {
                cell = cell.offset(direction);
                if (!world.isChunkLoaded(cell)) {
                    break;
                }
                BlockState state = world.getBlockState(cell);
                if (!(state.getBlock() instanceof GateSection)) {
                    break;
                }
                if (state.getBlock() instanceof GateWallBlock) {
                    SelfSettle.settle(state, world, cell, Direction.DOWN);
                }
            }
        }
    }
}
