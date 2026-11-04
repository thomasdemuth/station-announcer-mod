package com.stationannouncer.material;

import com.stationannouncer.rail.RailItemLogic;
import net.minecraft.block.Block;
import net.minecraft.client.item.TooltipContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Ramp rail item. Modes (right-click the air, sneak = back): Auto — the rail
 * shapes itself from the ramp and the rails beside it; Run — click a start and
 * an end to lay a whole run; then each {@link RampRailBlock.Shape} forced.
 * See {@link RailItemLogic}.
 */
public class RampRailItem extends BlockItem {
    public RampRailItem(Block block, Settings settings) {
        super(block, settings);
    }

    private RampRailBlock rail() {
        return (RampRailBlock) getBlock();
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity player, Hand hand) {
        // Only reached when the click did NOT target a block — the cycle gesture.
        return RailItemLogic.use(world, player, hand, rail());
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        ActionResult run = RailItemLogic.useOnBlock(context, rail());
        return run != null ? run : super.useOnBlock(context);
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        super.appendTooltip(stack, world, tooltip, context);
        RailItemLogic.tooltip(stack, rail(), tooltip);
    }
}
