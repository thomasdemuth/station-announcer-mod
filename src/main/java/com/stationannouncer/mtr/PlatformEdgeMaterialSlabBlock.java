package com.stationannouncer.mtr;

import com.stationannouncer.material.MaterialBlock;
import com.stationannouncer.material.MaterialPalette;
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
import net.minecraft.item.ItemStack;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.BooleanProperty;
import net.minecraft.state.property.DirectionProperty;
import net.minecraft.state.property.EnumProperty;
import net.minecraft.state.property.IntProperty;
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
import net.minecraft.world.WorldView;
import org.mtr.mod.block.PlatformHelper;

import java.util.List;

/**
 * The platform edge slab wearing a MATERIAL (any full block under the tactile
 * strip) instead of concrete — what the slab item places once a texture is
 * picked, the way a full material edge is a flat curved edge. No item of its
 * own: it drops and picks as the slab item carrying the material.
 *
 * <p>{@link #MATERIAL} is the curved edge's palette index (the 16 materials a
 * world's edges share, {@link MaterialPalette#curvedIndexFor}), so the block
 * is 4 facings × 2 halves × waterlogged × 16 = 256 states. Drawn by the
 * client's ShapeModel. Two slabs of the same material in one cell make the
 * full material edge. Trains open their doors against it.</p>
 */
public class PlatformEdgeMaterialSlabBlock extends Block implements PlatformHelper, Waterloggable {
    public static final DirectionProperty TRACK_SIDE = Properties.HORIZONTAL_FACING;
    public static final EnumProperty<BlockHalf> HALF = Properties.BLOCK_HALF;
    public static final BooleanProperty WATERLOGGED = Properties.WATERLOGGED;
    public static final IntProperty MATERIAL = IntProperty.of("material", 0, MaterialPalette.CURVED_SLOTS - 1);
    private static final VoxelShape BOTTOM = Block.createCuboidShape(0, 0, 0, 16, 8, 16);
    private static final VoxelShape TOP = Block.createCuboidShape(0, 8, 0, 16, 16, 16);

    public PlatformEdgeMaterialSlabBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(TRACK_SIDE, Direction.NORTH).with(HALF, BlockHalf.BOTTOM)
                .with(WATERLOGGED, false).with(MATERIAL, 0));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(TRACK_SIDE, HALF, WATERLOGGED, MATERIAL);
    }

    /** The material string of a placed slab, on the side {@code client} says. */
    public static String materialOf(BlockState state, boolean client) {
        return MaterialPalette.curvedMaterialAt(state.get(MATERIAL), client);
    }

    /** The slab for a placement with {@code material}; null when the world's edge materials are used up. */
    static BlockState placement(ItemPlacementContext context, String material) {
        World world = context.getWorld();
        BlockPos pos = context.getBlockPos();
        int index = MaterialPalette.curvedIndexFor(material, world.isClient);
        if (index < 0) {
            if (!world.isClient && context.getPlayer() != null) {
                context.getPlayer().sendMessage(net.minecraft.text.Text.translatable(
                        "msg.station_announcer.curved_edge.palette_full", MaterialPalette.CURVED_SLOTS), true);
            }
            return world.isClient ? MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB.getDefaultState() : null;
        }
        BlockState existing = world.getBlockState(pos);
        if (existing.isOf(MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB)) {
            // the other half: one full material edge, facing as the first slab was laid
            BlockState full = CurvedCut.withIndex(CurvedPlatforms.CURVED_PLATFORM_EDGE.getDefaultState()
                    .with(CurvedPlatformEdgeBlock.TRACK_SIDE, existing.get(TRACK_SIDE)), CurvedCut.FLAT);
            return CurvedPlatformEdgeBlock.withSurface(full, CurvedPlatformEdgeBlock.materialSurface(index, true));
        }
        Direction side = context.getSide();
        boolean top = side == Direction.DOWN
                || (side != Direction.UP && context.getHitPos().y - pos.getY() > 0.5);
        return MtrStationDecor.PLATFORM_EDGE_MATERIAL_SLAB.getDefaultState()
                .with(TRACK_SIDE, context.getHorizontalPlayerFacing())
                .with(HALF, top ? BlockHalf.TOP : BlockHalf.BOTTOM)
                .with(WATERLOGGED, world.getFluidState(pos).getFluid() == Fluids.WATER)
                .with(MATERIAL, index);
    }

    /** The same slab item, with the same material, clicked onto the open half fills the cell. */
    @Override
    public boolean canReplace(BlockState state, ItemPlacementContext context) {
        ItemStack stack = context.getStack();
        if (!stack.isOf(MtrStationDecor.PLATFORM_EDGE_SLAB.asItem())
                || !PlatformEdgeItem.material(stack).equals(materialOf(state, context.getWorld().isClient))) {
            return false;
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

    /** The slab item carrying this block's material. */
    public ItemStack stackFor(BlockState state, boolean client) {
        ItemStack stack = new ItemStack(MtrStationDecor.PLATFORM_EDGE_SLAB);
        PlatformEdgeItem.setMaterial(stack, materialOf(state, client));
        return stack;
    }

    @Override
    public List<ItemStack> getDroppedStacks(BlockState state, LootContextParameterSet.Builder builder) {
        List<ItemStack> drops = super.getDroppedStacks(state, builder);
        for (ItemStack drop : drops) {
            if (drop.isOf(MtrStationDecor.PLATFORM_EDGE_SLAB.asItem())) {
                PlatformEdgeItem.setMaterial(drop, materialOf(state, false));
            }
        }
        return drops;
    }

    @Override
    public ItemStack getPickStack(WorldView world, BlockPos pos, BlockState state) {
        return stackFor(state, world.isClient());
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
    public FluidState getFluidState(BlockState state) {
        return state.get(WATERLOGGED) ? Fluids.WATER.getStill(false) : super.getFluidState(state);
    }

    @Override
    public BlockState getStateForNeighborUpdate(BlockState state, Direction direction, BlockState neighborState,
                                                WorldAccess world, BlockPos pos, BlockPos neighborPos) {
        if (state.get(WATERLOGGED)) {
            world.scheduleFluidTick(pos, Fluids.WATER, Fluids.WATER.getTickRate(world));
        }
        return state;
    }

    @Override
    public boolean canPathfindThrough(BlockState state, BlockView world, BlockPos pos, NavigationType type) {
        return type == NavigationType.WATER && world.getFluidState(pos).isIn(FluidTags.WATER);
    }

    @Override
    public BlockState onBreak(World world, BlockPos pos, BlockState state, PlayerEntity player) {
        com.stationannouncer.material.MaterialBlocks.clientRemesh(world, pos);
        return super.onBreak(world, pos, state, player);
    }
}
