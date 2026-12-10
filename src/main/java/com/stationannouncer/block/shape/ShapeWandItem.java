package com.stationannouncer.block.shape;

import net.minecraft.client.item.TooltipContext;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * The Shape Wand: two right-clicks mark the corners of a 3D selection that snaps to pixels
 * and may span many blocks; its menu then fills or carves it ({@link ShapeEdits}). The
 * selection lives on the client (overlay + menu); the server only receives the finished edit.
 */
public class ShapeWandItem extends Item {
    /** Client: a wand click on a block (corner, or with sneak the texture to use). */
    public static Consumer<ItemUsageContext> CLICK = context -> {
    };

    public ShapeWandItem(Settings settings) {
        super(settings);
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        if (context.getWorld().isClient) {
            CLICK.accept(context);
        }
        return ActionResult.success(context.getWorld().isClient);
    }

    /** Client: right-click in the air reopens the menu of the current selection. */
    public static Runnable USE_AIR = () -> {
    };

    @Override
    public net.minecraft.util.TypedActionResult<ItemStack> use(World world, net.minecraft.entity.player.PlayerEntity user,
                                                               net.minecraft.util.Hand hand) {
        if (world.isClient) {
            USE_AIR.run();
        }
        return net.minecraft.util.TypedActionResult.success(user.getStackInHand(hand), world.isClient);
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        tooltip.add(Text.translatable("tooltip.station_announcer.shape_wand.corners").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.shape_wand.menu").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.shape_wand.texture").formatted(Formatting.GRAY));
    }
}
