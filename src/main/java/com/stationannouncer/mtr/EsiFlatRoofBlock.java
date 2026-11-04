package com.stationannouncer.mtr;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;

/**
 * ESI flat canopy (39 Av - Dutch Kills): a level silver deck over the wood
 * soffit, any length and width. {@link #AXIS} is the platform direction:
 * open edges ALONG it (the long sides) hang the lattice frieze under a
 * silver fascia; open edges ACROSS it (the run ends) get the fascia only, so
 * the ends read open like the real canopies. NORTH/EAST/SOUTH/WEST = a flat
 * roof cell continues that way. Same eave height as the gable's eave
 * (deck underside 6 px up), so the two line up side by side.
 * BEAM / HANG as on {@link EsiRoofBlock}. Assets: tools/gen_esi_roof.py.
 */
public class EsiFlatRoofBlock extends Block {
    public static final EnumProperty<Direction.Axis> AXIS = Properties.HORIZONTAL_AXIS;
    public static final BooleanProperty NORTH = Properties.NORTH;
    public static final BooleanProperty EAST = Properties.EAST;
    public static final BooleanProperty SOUTH = Properties.SOUTH;
    public static final BooleanProperty WEST = Properties.WEST;
    public static final BooleanProperty BEAM = EsiRoofBlock.BEAM;
    public static final BooleanProperty HANG = EsiRoofBlock.HANG;

    private static final VoxelShape OUTLINE = Block.createCuboidShape(0, 0, 0, 16, 8, 16);
    private static final VoxelShape COLLISION = Block.createCuboidShape(0, 6, 0, 16, 8, 16);

    public EsiFlatRoofBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(AXIS, Direction.Axis.X).with(NORTH, false).with(EAST, false)
                .with(SOUTH, false).with(WEST, false).with(BEAM, false).with(HANG, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(AXIS, NORTH, EAST, SOUTH, WEST, BEAM, HANG);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return OUTLINE;
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return COLLISION;
    }

    private static BooleanProperty side(Direction dir) {
        return switch (dir) {
            case NORTH -> NORTH;
            case EAST -> EAST;
            case SOUTH -> SOUTH;
            default -> WEST;
        };
    }

    private BlockState compute(BlockState state, WorldAccess world, BlockPos pos) {
        Direction.Axis axis = state.get(AXIS);
        for (Direction dir : Direction.Type.HORIZONTAL) {
            state = state.with(side(dir), world.getBlockState(pos.offset(dir)).isOf(this));
        }
        Direction cross = axis == Direction.Axis.X ? Direction.NORTH : Direction.EAST;
        return state.with(BEAM, EsiCanopy.frameRow(world, pos, cross, other -> other.isOf(this)))
                .with(HANG, EsiCanopy.hangsBelow(world, pos));
    }

    /** Neighbours first: continue the axis of a flat roof beside us; sneak (or none beside) = the way you look. */
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        Direction.Axis axis = context.getHorizontalPlayerFacing().getAxis();
        if (context.getPlayer() == null || !context.getPlayer().isSneaking()) {
            for (Direction dir : Direction.Type.HORIZONTAL) {
                BlockState other = context.getWorld().getBlockState(context.getBlockPos().offset(dir));
                if (other.isOf(this)) {
                    axis = other.get(AXIS);
                    break;
                }
            }
        }
        return compute(getDefaultState().with(AXIS, axis), context.getWorld(), context.getBlockPos());
    }

    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        if (world.isClient) {
            return;
        }
        BlockState wanted = compute(state, world, pos);
        if (wanted != state) {
            world.setBlockState(pos, wanted, Block.NOTIFY_LISTENERS);
        }
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        return direction == Direction.UP ? state : compute(state, world, pos);
    }
}
