package com.stationannouncer.mtr;

import com.stationannouncer.block.GateSection;
import com.stationannouncer.block.GateWallBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.registry.Registries;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.WorldAccess;

import java.util.Locale;

/**
 * Array end: the stainless end panel that closes the last lane, with a post
 * carrying the arch riser the neighbouring turnstile's arch lands on. Placed
 * in the cell on the last turnstile's lane side, facing the same way.
 *
 * <p>The panel only fills x 11..16 of the cell; the other 11 px (toward the
 * cap's own lane side) is open. With a dividing wall beyond it that opening
 * was a walk-round past the fare line (Thomas, 2026-10-29). So when a gate
 * section — grille, bar wall, emergency or employee door — stands on that side
 * with its run along the same axis, {@link #WALL} carries the wall's ironwork
 * across the gap, on the wall's centre plane and WITH collision, in each half
 * that has a wall beside it. {@link #WALL_TOP} draws the capping rail: always
 * on the upper half (the cap ends there), on the lower only when the wall
 * itself ends at that level.</p>
 */
public class TurnstileCapBlock extends TurnstileBaseBlock {
    public enum Infill implements StringIdentifiable {
        NONE, BARS, GRILLE;

        @Override
        public String asString() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static final EnumProperty<Infill> WALL = EnumProperty.of("wall", Infill.class);
    public static final BooleanProperty WALL_TOP = BooleanProperty.of("wall_top");

    private final VoxelShape[] lowerShape;
    private final VoxelShape[] upperShape;
    private final VoxelShape[] lowerFilled;
    private final VoxelShape[] upperFilled;

    public TurnstileCapBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(WALL, Infill.NONE).with(WALL_TOP, false));
        VoxelShape lower = createCuboidShape(11, 0, 0, 16, 16, 16);
        VoxelShape upper = VoxelShapes.union(
                createCuboidShape(11, 0, 0, 16, 11, 4),
                createCuboidShape(12, 11, 0, 15, 14, 3)).simplify();
        this.lowerShape = rotations(lower);
        this.upperShape = rotations(upper);
        // the gap panel, on the dividing wall's plane (gen_turnstile_assets.py: write_cap_fillers)
        this.lowerFilled = rotations(VoxelShapes.union(lower, createCuboidShape(0, 0, 6, 11, 16, 10)).simplify());
        this.upperFilled = rotations(VoxelShapes.union(upper,
                createCuboidShape(0, 0, 6, 12.8, 16, 10),
                createCuboidShape(11.2, 0, 4.5, 12.8, 16, 11.5)).simplify());
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(WALL, WALL_TOP);
    }

    @Override
    protected BlockState withNeighbours(BlockState state, WorldAccess world, BlockPos pos) {
        BlockPos side = pos.offset(laneSide(state));
        BlockState neighbour = world.getBlockState(side);
        Infill infill = infillFor(neighbour, state.get(FACING));
        boolean top = false;
        if (infill != Infill.NONE) {
            if (state.get(HALF) == DoubleBlockHalf.UPPER) {
                top = true;
            } else {
                // the wall ends at this level when nothing of its run stands above it
                top = !GateSection.joins(world.getBlockState(side.up()), neighbour.get(GateWallBlock.FACING));
            }
        }
        return state.with(WALL, infill).with(WALL_TOP, top);
    }

    /** Which ironwork closes the gap for this neighbour, if it is a gate section running across our lane side. */
    private static Infill infillFor(BlockState neighbour, Direction facing) {
        if (!(neighbour.getBlock() instanceof GateSection) || !neighbour.contains(GateWallBlock.FACING)) {
            return Infill.NONE;
        }
        // Runs along the row only when its facing is on the same axis as ours.
        if (neighbour.get(GateWallBlock.FACING).getAxis() != facing.getAxis()) {
            return Infill.NONE;
        }
        // A corner cell's panel turns away from us; its arms do not reach this side.
        if (neighbour.contains(GateWallBlock.BEND) && neighbour.get(GateWallBlock.BEND) != GateWallBlock.Bend.NONE) {
            return Infill.NONE;
        }
        return Registries.BLOCK.getId(neighbour.getBlock()).getPath().contains("grille") ? Infill.GRILLE : Infill.BARS;
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        boolean filled = state.get(WALL) != Infill.NONE;
        if (state.get(HALF) == DoubleBlockHalf.UPPER) {
            return rotated(filled ? upperFilled : upperShape, state);
        }
        return rotated(filled ? lowerFilled : lowerShape, state);
    }
}
