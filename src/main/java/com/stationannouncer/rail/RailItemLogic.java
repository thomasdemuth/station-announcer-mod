package com.stationannouncer.rail;

import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Shared behaviour of the rail items. Right-click the air = next mode (sneak:
 * previous; with a run started, sneak cancels it). In Run mode a block click
 * sets the start, the next one lays the run. The item icon follows the mode
 * (model predicate {@code station_announcer:rail_mode}).
 */
public final class RailItemLogic {
    private RailItemLogic() {
    }

    public static TypedActionResult<ItemStack> use(World world, PlayerEntity player, Hand hand, RailBlock rail) {
        ItemStack stack = player.getStackInHand(hand);
        if (player.isSneaking() && RailModes.hasStart(stack)) {
            RailModes.clearStart(stack);
            if (!world.isClient) {
                player.sendMessage(Text.translatable("gui.station_announcer.rail_run.cancelled"), true);
            }
            return TypedActionResult.success(stack, world.isClient);
        }
        int mode = Math.floorMod(RailModes.get(stack, rail) + (player.isSneaking() ? -1 : 1), RailModes.count(rail));
        RailModes.set(stack, mode);
        RailModes.clearStart(stack);
        if (!world.isClient) {
            player.sendMessage(RailModes.line(rail, mode), true);
        }
        return TypedActionResult.success(stack, world.isClient);
    }

    /** Run mode's block clicks; null when the item is in another mode (place normally). */
    @Nullable
    public static ActionResult useOnBlock(ItemUsageContext context, RailBlock rail) {
        ItemStack stack = context.getStack();
        if (RailModes.get(stack, rail) != RailModes.RUN || context.getPlayer() == null) {
            return null;
        }
        World world = context.getWorld();
        ItemPlacementContext placement = new ItemPlacementContext(context);
        BlockPos cell = cell(placement);
        BlockPos start = RailModes.start(stack, world);
        if (start == null) {
            Vec3d hit = context.getHitPos().subtract(Vec3d.ofCenter(cell));
            RailModes.setStart(stack, world, cell, hit.x, hit.z);
            if (!world.isClient) {
                context.getPlayer().sendMessage(Text.translatable("gui.station_announcer.rail_run.start"), true);
            }
            return ActionResult.success(world.isClient);
        }
        double hx = RailModes.hitX(stack), hz = RailModes.hitZ(stack);
        RailModes.clearStart(stack);
        if (!world.isClient && world instanceof ServerWorld server
                && context.getPlayer() instanceof ServerPlayerEntity player) {
            RailRun.build(server, player, stack, rail, start, cell, hx, hz);
        }
        return ActionResult.success(world.isClient);
    }

    /** The cell a click puts a rail in (the clicked block itself when it is replaceable). */
    public static BlockPos cell(ItemPlacementContext placement) {
        return placement.getBlockPos();
    }

    public static void tooltip(ItemStack stack, RailBlock rail, List<Text> tooltip) {
        tooltip.add(RailModes.line(rail, RailModes.get(stack, rail)).formatted(Formatting.GOLD));
        tooltip.add(Text.translatable("gui.station_announcer.rail_hint_cycle").formatted(Formatting.DARK_GRAY));
        tooltip.add(Text.translatable("gui.station_announcer.rail_hint_auto").formatted(Formatting.DARK_GRAY));
        tooltip.add(Text.translatable("gui.station_announcer.rail_hint_run").formatted(Formatting.DARK_GRAY));
    }
}
