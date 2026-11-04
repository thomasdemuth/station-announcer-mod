package com.stationannouncer.mtr;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.StringIdentifiable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

/**
 * Wall arm for the MTA subway signs (Thomas, 2026-11-03: "anchor it to the
 * wall", L-bracket from above): a horizontal steel bar in the cell ABOVE a
 * hanging {@link MtaSignBlock} (or on top of a {@link MtaSignPoleBlock} stack),
 * running along the sign's length. The sign's hanger rods / the pole's shaft
 * end at the cell boundary, right under the bar.
 *
 * <p>AXIS = the bar's direction. Each end is JOIN (the next arm cell continues
 * it), WALL (a solid face there: bolted flange) or OPEN (stops just past the
 * outer rod). Placement: clicking the side of a wall sticks the arm out of it;
 * otherwise the axis comes from an arm beside it, then a sign / pole below,
 * then the player's look. Assets: {@code tools/gen_sign_assets.py} ("arm").</p>
 */
public class MtaSignArmBlock extends Block {
    public enum End implements StringIdentifiable {
        JOIN("join"), WALL("wall"), OPEN("open");

        private final String name;

        End(String name) {
            this.name = name;
        }

        @Override
        public String asString() {
            return name;
        }
    }

    public static final EnumProperty<Direction.Axis> AXIS = Properties.HORIZONTAL_AXIS;
    public static final EnumProperty<End> NEG = EnumProperty.of("neg", End.class);
    public static final EnumProperty<End> POS = EnumProperty.of("pos", End.class);

    private static final VoxelShape SHAPE_X = Block.createCuboidShape(0, 0, 6.5, 16, 2.5, 9.5);
    private static final VoxelShape SHAPE_Z = Block.createCuboidShape(6.5, 0, 0, 9.5, 2.5, 16);

    public MtaSignArmBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(AXIS, Direction.Axis.X).with(NEG, End.OPEN).with(POS, End.OPEN));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(AXIS, NEG, POS);
    }

    private static Direction negDir(Direction.Axis axis) {
        return axis == Direction.Axis.X ? Direction.WEST : Direction.NORTH;
    }

    private static End endToward(BlockView world, BlockPos pos, Direction.Axis axis, Direction dir) {
        BlockPos next = pos.offset(dir);
        BlockState n = world.getBlockState(next);
        if (n.getBlock() instanceof MtaSignArmBlock && n.get(AXIS) == axis) {
            return End.JOIN;
        }
        return n.isSideSolidFullSquare(world, next, dir.getOpposite()) ? End.WALL : End.OPEN;
    }

    private static BlockState withEnds(BlockState state, BlockView world, BlockPos pos) {
        Direction.Axis axis = state.get(AXIS);
        Direction neg = negDir(axis);
        return state.with(NEG, endToward(world, pos, axis, neg))
                .with(POS, endToward(world, pos, axis, neg.getOpposite()));
    }

    /** The run axis of a hanging sign / pole below, or null. */
    @Nullable
    private static Direction.Axis axisBelow(BlockState below) {
        if (below.getBlock() instanceof MtaSignBlock && below.get(MtaSignBlock.MOUNT) == MtaSignBlock.Mount.HANGING) {
            return below.get(MtaSignBlock.FACING).rotateYClockwise().getAxis();
        }
        if (below.getBlock() instanceof MtaSignPoleBlock) {
            return below.get(MtaSignPoleBlock.FACING).rotateYClockwise().getAxis();
        }
        return null;
    }

    @Nullable
    private static Direction.Axis axisFromNeighbours(BlockView world, BlockPos pos) {
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockState n = world.getBlockState(pos.offset(d));
            if (n.getBlock() instanceof MtaSignArmBlock && n.get(AXIS) == d.getAxis()) {
                return d.getAxis();
            }
        }
        return axisBelow(world.getBlockState(pos.down()));
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        Direction side = context.getSide();
        Direction.Axis axis = null;
        if (side.getAxis().isHorizontal() && !context.shouldCancelInteraction()) {
            BlockPos against = pos.offset(side.getOpposite());
            BlockState clicked = world.getBlockState(against);
            if (clicked.getBlock() instanceof MtaSignArmBlock) {
                axis = clicked.get(AXIS); // extending an arm off its end (or side: keep its axis)
            } else if (clicked.isSideSolidFullSquare(world, against, side)) {
                axis = side.getAxis(); // straight out of the wall
            }
        }
        if (axis == null) {
            axis = axisFromNeighbours(world, pos);
        }
        if (axis == null) {
            axis = context.getHorizontalPlayerFacing().getAxis();
        }
        return withEnds(getDefaultState().with(AXIS, axis), world, pos);
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (direction.getAxis() != state.get(AXIS)) {
            return state;
        }
        return withEnds(state, world, pos);
    }

    /** /fill, /setblock and pastes never call getPlacementState: settle the ends. */
    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        if (world.isClient || oldState.isOf(this)) {
            return;
        }
        BlockState wanted = withEnds(state, world, pos);
        if (wanted != state) {
            world.setBlockState(pos, wanted, Block.NOTIFY_LISTENERS);
        }
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return state.get(AXIS) == Direction.Axis.X ? SHAPE_X : SHAPE_Z;
    }
}
