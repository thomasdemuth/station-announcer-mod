package com.stationannouncer.mtr;

import com.stationannouncer.block.ElRoofBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.WorldAccess;

/**
 * ESI canopy gable (Astoria line, 2018-2020): the classic roof's width /
 * hip / valley logic at a much shallower pitch ({@link #PITCH}), with a clean
 * wood soffit. {@link #BEAM} draws a cross frame when the cell's crosswise row
 * stands on a post, {@link #HANG} a hanger over a fixture hung under the cell
 * (see {@link EsiCanopy}). Assets: tools/gen_esi_roof.py (called from
 * gen_esi_theme.py).
 */
public class EsiRoofBlock extends ElRoofBlock {
    /** gen_esi_roof.RISE = 2.5 px per block (~8.9 degrees); the models are stepped, not rotated. */
    public static final double PITCH = Math.toDegrees(Math.atan(2.5 / 16.0));
    public static final BooleanProperty BEAM = BooleanProperty.of("beam");
    public static final BooleanProperty HANG = BooleanProperty.of("hang");

    public EsiRoofBlock(Settings settings) {
        super(settings, PITCH);
        setDefaultState(getDefaultState().with(BEAM, false).with(HANG, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(BEAM, HANG);
    }

    @Override
    protected BlockState compute(BlockState state, WorldAccess world, BlockPos pos) {
        BlockState s = super.compute(state, world, pos);
        Direction cross = crossNeg(s.get(AXIS));
        return s.with(BEAM, EsiCanopy.frameRow(world, pos, cross, other -> other.isOf(this) && other.get(AXIS) == s.get(AXIS)))
                .with(HANG, EsiCanopy.hangsBelow(world, pos));
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        // DOWN too: a post or fixture placed/removed under the cell changes BEAM/HANG
        return direction == Direction.UP ? state : compute(state, world, pos);
    }
}
