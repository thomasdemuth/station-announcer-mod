package com.stationannouncer.cctv;

import com.stationannouncer.block.FacingDecorBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

/**
 * A CCTV monitor: a CRT in a steel hood or a flat panel, hung from the
 * ceiling or bracketed to a wall. FACING = the way the picture faces (toward
 * the player who placed it). Monitors of the same block side by side merge:
 * hanging ones share one ceiling rail, so a bank of two or three reads as one
 * unit, but every monitor keeps its own cameras.
 *
 * <p>Model frame (FACING = north): picture on the low-z side, back at z 16.
 * {@code right} = another monitor at model +x. The picture rectangles here
 * are a contract with {@code tools/gen_cctv_assets.py} and the renderer.</p>
 */
public class CctvScreenBlock extends Block implements BlockEntityProvider {
    public enum Kind {
        // picture x0, y0, x1, y1, plane z (model px)
        CRT_HANGING(true, true, 2, 3.5f, 14, 12.5f, 0.98f),
        CRT_WALL(true, false, 2, 3.5f, 14, 12.5f, 0.98f),
        LCD_HANGING(false, true, 1, 2.75f, 15, 13.25f, 6.98f),
        LCD_WALL(false, false, 1, 2.75f, 15, 13.25f, 13.98f);

        public final boolean crt;
        public final boolean hanging;
        public final float x0, y0, x1, y1, z;

        Kind(boolean crt, boolean hanging, float x0, float y0, float x1, float y1, float z) {
            this.crt = crt;
            this.hanging = hanging;
            this.x0 = x0;
            this.y0 = y0;
            this.x1 = x1;
            this.y1 = y1;
            this.z = z;
        }
    }

    public static final DirectionProperty FACING = Properties.HORIZONTAL_FACING;
    public static final BooleanProperty LEFT = BooleanProperty.of("left");
    public static final BooleanProperty RIGHT = BooleanProperty.of("right");

    public final Kind kind;
    private final VoxelShape[] shapes;

    public CctvScreenBlock(Settings settings, Kind kind) {
        super(settings);
        this.kind = kind;
        VoxelShape north = switch (kind) {
            case CRT_HANGING -> VoxelShapes.union(Block.createCuboidShape(0.5, 1.5, 0, 15.5, 14.5, 14.5),
                    Block.createCuboidShape(0, 14.5, 6.5, 16, 16, 9.5));
            case CRT_WALL -> Block.createCuboidShape(0.5, 1.5, 0, 15.5, 14.5, 16);
            case LCD_HANGING -> VoxelShapes.union(Block.createCuboidShape(0, 2, 6.5, 16, 14, 9.5),
                    Block.createCuboidShape(0, 14, 7, 16, 16, 9.5));
            case LCD_WALL -> Block.createCuboidShape(0, 2, 13.5, 16, 14, 16);
        };
        this.shapes = FacingDecorBlock.rotations(north.simplify());
        setDefaultState(getDefaultState().with(FACING, Direction.NORTH).with(LEFT, false).with(RIGHT, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(FACING, LEFT, RIGHT);
    }

    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        BlockState state = getDefaultState().with(FACING, context.getHorizontalPlayerFacing().getOpposite());
        return withConnections(state, context.getWorld(), context.getBlockPos());
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        return withConnections(state, world, pos);
    }

    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        if (!world.isClient && !oldState.isOf(this)) {
            BlockState settled = withConnections(state, world, pos);
            if (settled != state) {
                world.setBlockState(pos, settled, Block.NOTIFY_LISTENERS);
            }
        }
    }

    /** Model +x for this facing (the rotation the blockstate applies to the north model). */
    public static Direction modelPlusX(Direction facing) {
        return switch (facing) {
            case EAST -> Direction.SOUTH;
            case SOUTH -> Direction.WEST;
            case WEST -> Direction.NORTH;
            default -> Direction.EAST;
        };
    }

    private BlockState withConnections(BlockState state, BlockView world, BlockPos pos) {
        Direction facing = state.get(FACING);
        Direction plusX = modelPlusX(facing);
        return state.with(RIGHT, joins(world, pos.offset(plusX), facing))
                .with(LEFT, joins(world, pos.offset(plusX.getOpposite()), facing));
    }

    private boolean joins(BlockView world, BlockPos pos, Direction facing) {
        BlockState other = world.getBlockState(pos);
        return other.isOf(this) && other.get(FACING) == facing;
    }

    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!Cctv.isBrush(player.getStackInHand(hand))) {
            return ActionResult.PASS;
        }
        if (world.isClient && world.getBlockEntity(pos) instanceof CctvScreenBlockEntity screen) {
            Cctv.OPEN_SCREEN.accept(screen);
        }
        return ActionResult.success(world.isClient);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return shapes[state.get(FACING).getHorizontal()];
    }

    @Override
    public BlockState rotate(BlockState state, BlockRotation rotation) {
        return state.with(FACING, rotation.rotate(state.get(FACING)));
    }

    @Override
    public BlockState mirror(BlockState state, BlockMirror mirror) {
        return state.with(FACING, mirror.apply(state.get(FACING))).with(LEFT, state.get(RIGHT)).with(RIGHT, state.get(LEFT));
    }

    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return new CctvScreenBlockEntity(pos, state);
    }
}
