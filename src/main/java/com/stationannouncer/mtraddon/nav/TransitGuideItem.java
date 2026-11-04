package com.stationannouncer.mtraddon.nav;

import net.minecraft.client.item.TooltipContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * The Transit Guide: a pocket journey planner. Right-click opens the guide screen
 * (client: {@code TransitGuideScreen}) — pick where to go, and the trip runs on the HUD
 * step by step, including where on the train to ride.
 */
public class TransitGuideItem extends Item {
    /** Client installs the screen opener; a no-op on a dedicated server. */
    public static Consumer<Hand> OPENER = hand -> {
    };

    public TransitGuideItem(Settings settings) {
        super(settings);
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity user, Hand hand) {
        if (world.isClient()) {
            OPENER.accept(hand);
        }
        return TypedActionResult.success(user.getStackInHand(hand), world.isClient());
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        tooltip.add(Text.translatable("item.station_announcer.transit_guide.tooltip").formatted(Formatting.GRAY));
    }
}
