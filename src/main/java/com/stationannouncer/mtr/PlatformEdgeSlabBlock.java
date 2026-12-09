package com.stationannouncer.mtr;

import com.stationannouncer.material.MaterialBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.Waterloggable;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.entity.ai.pathing.NavigationType;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.fluid.Fluids;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.Properties;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldAccess;

/**
 * The platform edge cut in half: the same concrete + tactile strip, half a
 * block tall, as a bottom or a top slab ({@link #HALF}; vanilla slab click
 * rules), waterloggable. Everything else is {@link PlatformEdgeBlock}: it
 * adopts the floor it touches, keeps the joint grid, and trains open their
 * doors against it (MTR's test scans a few cells around the doorway for a
 * {@code PlatformHelper}, so the half height does not matter).
 *
 * <p>A second slab put into the same cell makes a plain full
 * {@code platform_edge} (no double state here). This block is the concrete
 * one; with a texture picked the item places
 * {@link PlatformEdgeMaterialSlabBlock} instead.
 */
public class PlatformEdgeSlabBlock extends PlatformEdgeBlock implements Waterloggable {
    public static final EnumProperty<BlockHalf> HALF = Properties.BLOCK_HALF;
    public static final BooleanProperty WATERLOGGED = Properties.WATERLOGGED;
    private static final VoxelShape BOTTOM = Block.createCuboidShape(0, 0, 0, 16, 8, 16);
    private static final VoxelShape TOP = Block.createCuboidShape(0, 8, 0, 16, 16, 16);

    public PlatformEdgeSlabBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(HALF, BlockHalf.BOTTOM).with(WATERLOGGED, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        super.appendProperties(builder);
        builder.add(HALF, WATERLOGGED);
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return state.get(HALF) == BlockHalf.TOP ? TOP : BOTTOM;
    }

    @Override
    public boolean hasSidedTransparency(BlockState state) {
        return true;
    }

    @Override
    public BlockState getPlacementState(ItemPlacementContext context) {
        BlockPos pos = context.getBlockPos();
        BlockState existing = context.getWorld().getBlockState(pos);
        if (existing.isOf(this)) {
            // the other half: one full platform edge, as the first slab was laid
            return MtrStationDecor.PLATFORM_EDGE.getDefaultState()
                    .with(TRACK_SIDE, existing.get(TRACK_SIDE)).with(SLAB, existing.get(SLAB))
                    .with(CLEAN, existing.get(CLEAN)).with(JOINT_NORTH, existing.get(JOINT_NORTH))
                    .with(JOINT_WEST, existing.get(JOINT_WEST));
        }
        BlockState state = super.getPlacementState(context);
        Direction side = context.getSide();
        boolean top = side == Direction.DOWN
                || (side != Direction.UP && context.getHitPos().y - pos.getY() > 0.5);
        return state.with(HALF, top ? BlockHalf.TOP : BlockHalf.BOTTOM)
                .with(WATERLOGGED, context.getWorld().getFluidState(pos).getFluid() == Fluids.WATER);
    }

    /** Vanilla slab rule: the same item clicked onto the open half fills the cell. */
    @Override
    public boolean canReplace(BlockState state, ItemPlacementContext context) {
        if (!context.getStack().isOf(asItem()) || !PlatformEdgeItem.material(context.getStack()).isEmpty()) {
            return false; // a slab carrying a material is another block
        }
        if (!context.canReplaceExisting()) {
            return true;
        }
        boolean upper = context.getHitPos().y - context.getBlockPos().getY() > 0.5;
        Direction side = context.getSide();
        if (state.get(HALF) == BlockHalf.BOTTOM) {
            return side == Direction.UP || (upper && side.getAxis().isHorizontal());
        }
        return side == Direction.DOWN || (!upper && side.getAxis().isHorizontal());
    }

    /** The MTR brush flips the slab between the bottom and top half. */
    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand,
                              BlockHitResult hit) {
        if (!MaterialBlock.isBrush(player.getStackInHand(hand))) {
            return ActionResult.PASS;
        }
        if (!world.isClient) {
            world.setBlockState(pos, state.cycle(HALF), Block.NOTIFY_ALL);
        }
        return ActionResult.success(world.isClient);
    }

    @Override
    public FluidState getFluidState(BlockState state) {
        return state.get(WATERLOGGED) ? Fluids.WATER.getStill(false) : super.getFluidState(state);
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (state.get(WATERLOGGED)) {
            world.scheduleFluidTick(pos, Fluids.WATER, Fluids.WATER.getTickRate(world));
        }
        return super.getStateForNeighborUpdate(state, direction, neighborState, world, pos, neighborPos);
    }

    @Override
    public boolean canPathfindThrough(BlockState state, BlockView world, BlockPos pos, NavigationType type) {
        return type == NavigationType.WATER && world.getFluidState(pos).isIn(net.minecraft.registry.tag.FluidTags.WATER);
    }
}
