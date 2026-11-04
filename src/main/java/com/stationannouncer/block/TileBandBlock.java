package com.stationannouncer.block;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;

/**
 * The station-colour tile band, which steps up and down by itself where the
 * wall climbs (beside a stair, under a stepped ceiling).
 *
 * <p>A step is one COLUMN with band blocks at both levels: the low run ends
 * in that column and the high run starts there. The lower block of the column
 * becomes {@link Shape#LOWER} (the band comes in from the low side and turns
 * up), the block above it {@link Shape#UPPER} (comes up from below and turns
 * toward the high side). The two vertical legs meet across the block boundary,
 * two tiles wide, so the band reads as one stroke. A continuous incline is just
 * one such column per block.</p>
 *
 * <p>{@link #RISE} is the direction the band climbs toward. Both blocks of a
 * step must agree, so each one also checks its partner's side cells — that is
 * what keeps a plain double band (two runs stacked) from turning its end into
 * a step. Those checks look at diagonal cells, which vanilla never sends
 * updates for, so adding or removing a band refreshes its diagonal neighbours
 * explicitly.</p>
 */
public class TileBandBlock extends Block {
    public enum Shape implements StringIdentifiable {
        STRAIGHT("straight"), LOWER("lower"), UPPER("upper");

        private final String name;

        Shape(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    public static final EnumProperty<Shape> SHAPE = EnumProperty.of("shape", Shape.class);
    public static final DirectionProperty RISE = DirectionProperty.of("rise", Direction.Type.HORIZONTAL);

    public TileBandBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(SHAPE, Shape.STRAIGHT).with(RISE, Direction.NORTH));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(SHAPE, RISE);
    }

    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        return shapeAt(context.getWorld(), context.getBlockPos());
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        return shapeAt(world, pos);
    }

    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        if (world.isClient || oldState.isOf(this)) {
            return;
        }
        // /fill, /setblock and pastes never call getPlacementState.
        BlockState shaped = shapeAt(world, pos);
        if (shaped != state) {
            world.setBlockState(pos, shaped, Block.NOTIFY_ALL);
        }
        refreshDiagonals(world, pos);
    }

    @Override
    public void onStateReplaced(BlockState state, World world, BlockPos pos, BlockState newState, boolean moved) {
        super.onStateReplaced(state, world, pos, newState, moved);
        if (!world.isClient && !newState.isOf(this)) {
            refreshDiagonals(world, pos);
        }
    }

    private void refreshDiagonals(World world, BlockPos pos) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            for (int dy = -1; dy <= 1; dy += 2) {
                BlockPos cell = pos.offset(side).up(dy);
                BlockState current = world.getBlockState(cell);
                if (current.isOf(this)) {
                    BlockState shaped = shapeAt(world, cell);
                    if (shaped != current) {
                        world.setBlockState(cell, shaped, Block.NOTIFY_ALL);
                    }
                }
            }
        }
    }

    /** What the band at {@code pos} should look like, from where the other bands are. */
    public BlockState shapeAt(BlockView world, BlockPos pos) {
        BlockPos up = pos.up();
        BlockPos down = pos.down();
        for (Direction rise : Direction.Type.HORIZONTAL) {
            Direction low = rise.getOpposite();
            // Bottom of a step: low run comes in, band carries on straight up,
            // and the block above turns toward the high side.
            if (band(world, up) && band(world, pos.offset(low)) && !band(world, pos.offset(rise))
                    && band(world, up.offset(rise)) && !band(world, up.offset(low))) {
                return getDefaultState().with(SHAPE, Shape.LOWER).with(RISE, rise);
            }
            // Top of a step: the mirror of the above, seen from the block below.
            if (band(world, down) && band(world, pos.offset(rise)) && !band(world, pos.offset(low))
                    && band(world, down.offset(low)) && !band(world, down.offset(rise))) {
                return getDefaultState().with(SHAPE, Shape.UPPER).with(RISE, rise);
            }
        }
        return getDefaultState();
    }

    private boolean band(BlockView world, BlockPos pos) {
        return world.getBlockState(pos).isOf(this);
    }
}
