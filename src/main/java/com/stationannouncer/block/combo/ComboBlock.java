package com.stationannouncer.block.combo;

import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.loot.context.LootContextParameterSet;
import net.minecraft.loot.context.LootContextParameters;
import net.minecraft.state.StateManager;
import net.minecraft.state.property.IntProperty;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.WorldView;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Several blocks in one cell ({@link ComboData}, kept by {@link ComboBlockEntity}). It is made by
 * placing a block where another already stands ({@link Combos#place}) and has no item of its own.
 * The parts keep their LOOK, shape and light, not their behaviour: a part does not connect, open,
 * tick or hold anything. No renderer, no ticker — the parts' models are baked into the chunk mesh
 * (needs Indium beside Sodium). 128 states: {@code light} = the brightest part, × the 8 ways a
 * tool may have turned it.
 */
public class ComboBlock extends Block implements BlockEntityProvider {
    public static final IntProperty LIGHT = IntProperty.of("light", 0, 15);
    /** How the stored parts stand in the world, for tools that turn block states (see {@code ShapeBlock}). */
    public static final net.minecraft.state.property.DirectionProperty FACING = net.minecraft.state.property.Properties.HORIZONTAL_FACING;
    public static final net.minecraft.state.property.BooleanProperty FLIPPED = net.minecraft.state.property.BooleanProperty.of("flipped");

    public ComboBlock(Settings settings) {
        super(settings);
        setDefaultState(getDefaultState().with(LIGHT, 0).with(FACING, net.minecraft.util.math.Direction.NORTH).with(FLIPPED, false));
    }

    @Override
    protected void appendProperties(StateManager.Builder<Block, BlockState> builder) {
        builder.add(LIGHT, FACING, FLIPPED);
    }

    @Override
    public BlockState rotate(BlockState state, net.minecraft.util.BlockRotation rotation) {
        return state.with(FACING, rotation.rotate(state.get(FACING)));
    }

    @Override
    public BlockState mirror(BlockState state, net.minecraft.util.BlockMirror mirror) {
        return mirror == net.minecraft.util.BlockMirror.NONE ? state : state.with(FACING, mirror.apply(state.get(FACING))).cycle(FLIPPED);
    }

    public static int way(BlockState state) {
        return com.stationannouncer.block.Turns.way(state.get(FACING), state.get(FLIPPED));
    }

    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return new ComboBlockEntity(pos, state);
    }

    public static ComboData data(BlockView world, BlockPos pos) {
        return world.getBlockEntity(pos) instanceof ComboBlockEntity combo ? combo.data() : ComboData.EMPTY;
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return data(world, pos).outline();
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return data(world, pos).collision();
    }

    @Override
    public ItemStack getPickStack(WorldView world, BlockPos pos, BlockState state) {
        List<ComboData.Part> parts = data(world, pos).parts();
        return parts.isEmpty() ? ItemStack.EMPTY : new ItemStack(parts.get(parts.size() - 1).state().getBlock());
    }

    /** Broken whole (survival): one item per part. */
    @Override
    public List<ItemStack> getDroppedStacks(BlockState state, LootContextParameterSet.Builder builder) {
        List<ItemStack> drops = new ArrayList<>();
        if (builder.getOptional(LootContextParameters.BLOCK_ENTITY) instanceof ComboBlockEntity combo) {
            for (ComboData.Part part : combo.data().parts()) {
                ItemStack stack = new ItemStack(part.state().getBlock());
                if (!stack.isEmpty()) {
                    drops.add(stack);
                }
            }
        }
        return drops;
    }
}
