package com.stationannouncer.mtr;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.WorldAccess;

import java.util.function.Predicate;

/**
 * What the ESI canopy roofs read from the blocks under them. The ESI soffit
 * is clean wood: no grid of ties like the classic roof. Steel shows only
 * where something needs it:
 * <ul>
 *   <li>a CROSS FRAME (plate beam, flat bottom flange, top flange under the
 *       soffit) across a whole row of the roof when any cell of that row
 *       stands on a canopy post - the posts carry the frames, like the
 *       Astoria line canopies;</li>
 *   <li>a HANGER (short rod down from the soffit to a cross-shaped mounting
 *       channel at the cell bottom) over a fixture hung under the cell -
 *       roof lights, PIDS poles, hanging signs and PIDS all meet steel
 *       at the cell centre, as they did under the classic roof's ties.</li>
 * </ul>
 */
public final class EsiCanopy {
    private EsiCanopy() {
    }

    /** A canopy post (any column of the kits) stands directly under pos. */
    public static boolean postBelow(WorldAccess world, BlockPos pos) {
        return world.getBlockState(pos.down()).getBlock() instanceof ColumnBlock;
    }

    /**
     * True if any cell of the crosswise row through pos (cells matching
     * sameRoof, walked both ways along cross) stands on a post.
     */
    public static boolean frameRow(WorldAccess world, BlockPos pos, Direction cross, Predicate<BlockState> sameRoof) {
        if (postBelow(world, pos)) {
            return true;
        }
        for (Direction dir : new Direction[]{cross, cross.getOpposite()}) {
            BlockPos p = pos.offset(dir);
            for (int i = 0; i < 16 && sameRoof.test(world.getBlockState(p)); i++, p = p.offset(dir)) {
                if (postBelow(world, p)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Something hangs from this cell: the block below reaches its top near the
     * cell centre (a light strip, a pole, a hanging sign or PIDS). Posts get a
     * cross frame instead; full cubes and edge pieces (walls, lamp poles) get
     * nothing.
     */
    public static boolean hangsBelow(WorldAccess world, BlockPos pos) {
        BlockPos below = pos.down();
        BlockState state = world.getBlockState(below);
        if (state.isAir() || state.getBlock() instanceof ColumnBlock) {
            return false;
        }
        VoxelShape shape = state.getOutlineShape(world, below);
        if (shape.isEmpty() || Block.isShapeFullCube(shape)) {
            return false;
        }
        for (Box box : shape.getBoundingBoxes()) {
            if (box.maxY >= 0.8 && box.minX <= 0.5 && box.maxX >= 0.5 && box.minZ <= 0.5 && box.maxZ >= 0.5) {
                return true;
            }
        }
        return false;
    }
}
