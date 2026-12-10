package com.stationannouncer.block.shape;

import com.stationannouncer.cctv.Cctv;
import net.minecraft.block.Block;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;
import net.minecraft.world.WorldView;
import org.jetbrains.annotations.Nullable;

/**
 * One block for any extruded shape: a painted 16×16 cross-section pushed through the cell,
 * in any block's texture ({@link ShapeData}, kept by {@link ShapeBlockEntity}).
 * ONE block state, no renderer, no ticker — its cost is its quads in the chunk mesh.
 * MTR brush: edit; sneak + brush: quarter turn. Pick block copies the shape, placing pastes it.
 */
public class ShapeBlock extends Block implements BlockEntityProvider {
    public ShapeBlock(Settings settings) {
        super(settings);
    }

    @Nullable
    @Override
    public BlockEntity createBlockEntity(BlockPos pos, BlockState state) {
        return new ShapeBlockEntity(pos, state);
    }

    public static ShapeData data(BlockView world, BlockPos pos) {
        return world.getBlockEntity(pos) instanceof ShapeBlockEntity shape ? shape.data() : ShapeData.DEFAULT;
    }

    @Override
    public VoxelShape getOutlineShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return data(world, pos).voxel();
    }

    @Override
    public VoxelShape getCollisionShape(BlockState state, BlockView world, BlockPos pos, ShapeContext context) {
        return data(world, pos).voxel();
    }

    @Override
    public ActionResult onUse(BlockState state, World world, BlockPos pos, PlayerEntity player, Hand hand, BlockHitResult hit) {
        if (!Cctv.isBrush(player.getStackInHand(hand))) {
            return ActionResult.PASS;
        }
        if (!(world.getBlockEntity(pos) instanceof ShapeBlockEntity shape)) {
            return ActionResult.PASS;
        }
        if (player.isSneaking()) {
            if (!world.isClient && world.canPlayerModifyAt(player, pos)) {
                shape.set(shape.data().turned());
                player.sendMessage(Text.translatable("msg.station_announcer.shape.turned"), true);
            }
            return ActionResult.success(world.isClient);
        }
        if (world.isClient) {
            Shapes.OPENER.accept(shape);
        }
        return ActionResult.success(world.isClient);
    }

    /** Pick block always carries the shape, so the next one placed is a copy. */
    @Override
    public ItemStack getPickStack(WorldView world, BlockPos pos, BlockState state) {
        ItemStack stack = new ItemStack(this);
        if (world.getBlockEntity(pos) instanceof ShapeBlockEntity shape) {
            BlockItem.setBlockEntityNbt(stack, Shapes.BLOCK_ENTITY, shape.data().write(new NbtCompound()));
        }
        return stack;
    }
}
