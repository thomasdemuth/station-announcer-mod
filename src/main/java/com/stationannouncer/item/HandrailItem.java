package com.stationannouncer.item;

import com.stationannouncer.block.HandrailBlock;
import com.stationannouncer.rail.RailItemLogic;
import net.minecraft.block.Block;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;
import java.util.List;

/**
 * Block item of the four subway handrail styles. Modes (right-click the air,
 * sneak = back): Auto — each rail shapes itself; Run — click a start and an
 * end to lay a whole run; then each shape forced. See {@link RailItemLogic}.
 */
public class HandrailItem extends BlockItem {
    public HandrailItem(Block block, Settings settings) {
        super(block, settings);
    }

    private HandrailBlock rail() {
        return (HandrailBlock) getBlock();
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
    public void appendTooltip(ItemStack stack, World world, List<Text> tooltip, net.minecraft.client.item.TooltipContext context) {
        super.appendTooltip(stack, world, tooltip, context);
        RailItemLogic.tooltip(stack, rail(), tooltip);
    }
}
