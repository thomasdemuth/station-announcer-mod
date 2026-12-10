package com.stationannouncer.block.shape;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.item.TooltipContext;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Places a Shape Block. A fresh item takes the texture of the solid block it is placed
 * against; an item that carries a shape (pick block on a Shape Block) pastes that shape.
 */
public class ShapeBlockItem extends BlockItem {
    public ShapeBlockItem(Block block, Settings settings) {
        super(block, settings);
    }

    @Override
    public ActionResult place(ItemPlacementContext context) {
        World world = context.getWorld();
        boolean carries = BlockItem.getBlockEntityNbt(context.getStack()) != null;
        BlockPos pos = context.getBlockPos();
        Block against = null;
        if (!carries && !world.isClient && !context.canReplaceExisting()) {
            BlockPos behind = pos.offset(context.getSide().getOpposite());
            BlockState state = world.getBlockState(behind);
            if (state.isOpaqueFullCube(world, behind) && !state.hasBlockEntity()) {
                against = state.getBlock();
            }
        }
        ActionResult result = super.place(context);
        if (against != null && result.isAccepted() && world.getBlockEntity(pos) instanceof ShapeBlockEntity shape) {
            shape.set(shape.data().retextured(against));
        }
        return result;
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        NbtCompound nbt = BlockItem.getBlockEntityNbt(stack);
        if (nbt != null) {
            ShapeData data = ShapeData.read(nbt);
            tooltip.add(Text.translatable("tooltip.station_announcer.shape_block.carries",
                    data.material().getName()).formatted(Formatting.AQUA));
        }
        tooltip.add(Text.translatable("tooltip.station_announcer.shape_block.edit").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.shape_block.turn").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.shape_block.copy").formatted(Formatting.GRAY));
    }
}
