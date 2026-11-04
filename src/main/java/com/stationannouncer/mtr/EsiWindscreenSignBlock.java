package com.stationannouncer.mtr;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.FacingDecorBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;
import org.jetbrains.annotations.Nullable;

/**
 * The ESI platform windscreen with the station name along its top (Astoria Blvd,
 * 2019): off-white panels in a grey square-tube frame under a black name sign.
 * Free-standing, two cells tall like a door; the block entity and the sign live
 * in the UPPER cell, the lower cell is the data half for loot.
 *
 * <p>One block = one panel bay. Blocks side by side with the same facing (and
 * the same half) merge: LEFT / RIGHT say whether the screen continues toward
 * {@code facing.rotateYCounterclockwise()} (model -x) / {@code rotateYClockwise()}
 * (model +x). Every block draws its left post, a block with nothing on its
 * right closes the run with an end post, and in the upper cell the inner posts
 * stop under the sign so a run carries ONE continuous sign. The renderer paints
 * one name across the run from the upper cell with nothing on its LEFT
 * ({@code StationDecorRenderer.paintWindscreenSign}); the MTR brush opens the
 * sign editor on whichever segment the run draws ({@code MtaSignPainter.signOwner}).
 *
 * <p>Geometry: {@code tools/gen_esi_windscreen.py}. The sign numbers below are
 * shared with it and with the renderer / editor.
 */
public class EsiWindscreenSignBlock extends FacingDecorBlock implements BlockEntityProvider {
    public static final EnumProperty<DoubleBlockHalf> HALF = Properties.DOUBLE_BLOCK_HALF;
    public static final BooleanProperty LEFT = BooleanProperty.of("left");
    public static final BooleanProperty RIGHT = BooleanProperty.of("right");

    /** Top of the black sign, model px in the upper cell. */
    public static final float SIGN_TOP = 14.5f;
    /** Sign height in canvas units (7.5 model px x 4). */
    public static final int SIGN_HEIGHT = 30;
    /** The sign's front face, model z (the back face is the mirror about z 8). */
    public static final float SIGN_FRONT = 7.3f;

    public EsiWindscreenSignBlock(Settings settings) {
        // the screen is a wall 2 px deep through the middle of the cell, both halves
        super(settings, createCuboidShape(0.0, 0.0, 7.0, 16.0, 16.0, 9.0));
        setDefaultState(getDefaultState().with(HALF, DoubleBlockHalf.LOWER).with(LEFT, false).with(RIGHT, false));
    }

    /** The painted sign's width in canvas units for a run of {@code run} blocks (between the end posts). */
    public static int signWidth(int run) {
        return 64 * run - 16;
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(HALF, LEFT, RIGHT);
    }

    /** {@code other} continues {@code state}'s screen: same block, facing and half. */
    public static boolean joins(BlockState state, BlockState other) {
        return other.getBlock() == state.getBlock()
                && other.get(FACING) == state.get(FACING)
                && other.get(HALF) == state.get(HALF);
    }

    /** {@code other} is part of the same sign as {@code state} (an upper cell of the same run). */
    public static boolean sameSign(BlockState state, BlockState other) {
        return state.getBlock() instanceof EsiWindscreenSignBlock
                && state.get(HALF) == DoubleBlockHalf.UPPER && joins(state, other);
    }

    private BlockState withRun(BlockState state, BlockView world, BlockPos pos) {
        Direction facing = state.get(FACING);
        return state
                .with(LEFT, joins(state, world.getBlockState(pos.offset(facing.rotateYCounterclockwise()))))
                .with(RIGHT, joins(state, world.getBlockState(pos.offset(facing.rotateYClockwise()))));
    }

    /**
     * Faces the placer (FacingDecorBlock's rule), except that a screen placed
     * in line with an existing one that faces the other way turns to match it,
     * so the two merge instead of meeting at a doubled post. Sneak = always the
     * look direction.
     */
    @Nullable
    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        if (pos.getY() >= world.getTopY() - 1 || !world.getBlockState(pos.up()).canReplace(context)) {
            return null; // needs two cells of room
        }
        Direction facing = context.getHorizontalPlayerFacing().getOpposite();
        if (!context.shouldCancelInteraction()) {
            for (Direction side : new Direction[]{facing.rotateYClockwise(), facing.rotateYCounterclockwise()}) {
                BlockState neighbour = world.getBlockState(pos.offset(side));
                if (neighbour.isOf(this) && neighbour.get(FACING) == facing.getOpposite()) {
                    facing = facing.getOpposite();
                    break;
                }
            }
        }
        return withRun(getDefaultState().with(FACING, facing), world, pos);
    }

    @Override
    public void onPlaced(World world, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack stack) {
        super.onPlaced(world, pos, state, placer, stack);
        BlockPos up = pos.up();
        world.setBlockState(up, withRun(state.with(HALF, DoubleBlockHalf.UPPER), world, up), Block.NOTIFY_ALL);
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        DoubleBlockHalf half = state.get(HALF);
        if (direction.getAxis() == Direction.Axis.Y
                && (half == DoubleBlockHalf.LOWER) == (direction == Direction.UP)
                && (!neighborState.isOf(this) || neighborState.get(HALF) == half)) {
            return Blocks.AIR.getDefaultState(); // the other half went: so does this one
        }
        return direction.getAxis().isHorizontal() ? withRun(state, world, pos) : state;
    }

    /** /setblock, /fill and pastes never call getPlacementState: join the run here too. */
    @Override
    public void onBlockAdded(BlockState state, World world, BlockPos pos, BlockState oldState, boolean notify) {
        super.onBlockAdded(state, world, pos, oldState, notify);
        if (!world.isClient && !oldState.isOf(this)) {
            BlockState joined = withRun(state, world, pos);
            if (joined != state) {
                world.setBlockState(pos, joined, Block.NOTIFY_ALL);
            }
        }
    }

    /** Creative: breaking the upper cell must not let the lower one drop the item (vanilla door rule). */
    @Override
    public BlockState onBreak(World world, BlockPos pos, BlockState state, PlayerEntity player) {
        if (!world.isClient && player.isCreative() && state.get(HALF) == DoubleBlockHalf.UPPER) {
            BlockPos lower = pos.down();
            BlockState below = world.getBlockState(lower);
            if (below.isOf(this) && below.get(HALF) == DoubleBlockHalf.LOWER) {
                world.setBlockState(lower, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL | Block.SKIP_DROPS);
                world.syncWorldEvent(player, 2001, lower, Block.getRawIdFromState(below));
            }
        }
        return super.onBreak(world, pos, state, player);
    }

    /** The sign (and its block entity) is in the upper cell. */
    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return state.get(HALF) == DoubleBlockHalf.UPPER ? new StationDecorBlockEntity(pos, state) : null;
    }

    /** The MTR brush opens the sign editor, from either cell. */
    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!player.getStackInHand(hand).isOf(org.mtr.mod.Items.BRUSH.get().data)) {
            return ActionResult.PASS;
        }
        if (world.isClient) {
            BlockPos upper = state.get(HALF) == DoubleBlockHalf.UPPER ? pos : pos.up();
            if (world.getBlockEntity(upper) instanceof StationDecorBlockEntity decor) {
                StationAnnouncer.GUI_OPENER.accept(decor);
            }
            return ActionResult.SUCCESS;
        }
        return ActionResult.CONSUME;
    }
}
