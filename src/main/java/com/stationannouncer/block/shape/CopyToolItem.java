package com.stationannouncer.block.shape;

import net.minecraft.client.item.TooltipContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * The Copy Tool: mark a box of blocks and copy it, then paste it somewhere (turned, mirrored)
 * or lay it along a curve drawn through clicked points ({@link ShapeCopy}). The selection, the
 * curve and the previews live on the client; the server keeps the copy and does the pasting.
 */
public class CopyToolItem extends Item {
    /** Client: a click on a block (a corner, where to paste, or a point of the curve). */
    public static Consumer<ItemUsageContext> CLICK = context -> {
    };
    /** Client: a click in the air (the menu; with sneak the next mode). */
    public static Runnable USE_AIR = () -> {
    };

    public CopyToolItem(Settings settings) {
        super(settings);
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        if (context.getWorld().isClient) {
            CLICK.accept(context);
        }
        return ActionResult.success(context.getWorld().isClient);
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity user, Hand hand) {
        if (world.isClient) {
            USE_AIR.run();
        }
        return TypedActionResult.success(user.getStackInHand(hand), world.isClient);
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        tooltip.add(Text.translatable("tooltip.station_announcer.copy_tool.copy").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.copy_tool.paste").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.copy_tool.menu").formatted(Formatting.GRAY));
    }
}
