package com.stationannouncer.item;

import com.stationannouncer.block.Nudges;
import net.minecraft.client.item.TooltipContext;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Pushes a block off the grid, one pixel per click ({@link com.stationannouncer.block.Nudge}).
 * Right-click a face = away from you, sneaking = toward you, left-click = back on the grid.
 */
public class NudgeToolItem extends Item {
    public NudgeToolItem() {
        super(new Item.Settings().maxCount(1));
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        if (context.getPlayer() == null) {
            return ActionResult.PASS;
        }
        if (context.getWorld() instanceof ServerWorld world) {
            Direction push = context.getSide().getOpposite();
            Nudges.nudge(world, context.getBlockPos(), context.getPlayer().isSneaking() ? push.getOpposite() : push, context.getPlayer());
        }
        return ActionResult.SUCCESS;
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        tooltip.add(Text.translatable("tooltip.station_announcer.nudge_tool.push").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.nudge_tool.pull").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.nudge_tool.reset").formatted(Formatting.GRAY));
    }
}
