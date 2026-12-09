package com.stationannouncer.mtraddon.dispatch;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.item.TooltipContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtLong;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * Street Namer: right-click blocks along a road to drop points (sneak-click a block takes
 * the last one back), then right-click the air to name it. With no points, right-clicking
 * the air beside a street named before opens it to rename, re-kind or remove. Sneak-right-
 * click the air clears the points. The points live in the item (so they survive a relog
 * and the client can draw them).
 */
public class StreetNamerItem extends Item {
    public static final String KEY = "StreetPts";

    public StreetNamerItem() {
        super(new Item.Settings().maxCount(1));
    }

    /** The clicked points as packed block positions (the client draws them at the block tops). */
    public static List<BlockPos> blocks(ItemStack stack) {
        List<BlockPos> out = new ArrayList<>();
        NbtCompound root = stack.getNbt();
        if (root == null || !root.contains(KEY, NbtElement.LIST_TYPE)) {
            return out;
        }
        NbtList list = root.getList(KEY, NbtElement.LONG_TYPE);
        for (int i = 0; i < list.size(); i++) {
            out.add(BlockPos.fromLong(((NbtLong) list.get(i)).longValue()));
        }
        return out;
    }

    /** The points as XZ block centres. */
    public static List<double[]> points(ItemStack stack) {
        List<double[]> out = new ArrayList<>();
        for (BlockPos pos : blocks(stack)) {
            out.add(new double[] {pos.getX() + 0.5, pos.getZ() + 0.5});
        }
        return out;
    }

    public static void clear(ItemStack stack) {
        if (stack.getNbt() != null) {
            stack.getNbt().remove(KEY);
        }
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        PlayerEntity player = context.getPlayer();
        if (player == null) {
            return ActionResult.PASS;
        }
        if (!context.getWorld().isClient() && player instanceof ServerPlayerEntity sp) {
            if (!Streets.allowed(sp)) {
                sp.sendMessage(Text.translatable("msg.station_announcer.streets.not_allowed"), true);
                return ActionResult.SUCCESS;
            }
            ItemStack stack = context.getStack();
            NbtList list = stack.getOrCreateNbt().getList(KEY, NbtElement.LONG_TYPE);
            if (player.isSneaking()) {
                if (!list.isEmpty()) {
                    list.remove(list.size() - 1);
                }
                sp.sendMessage(Text.translatable("msg.station_announcer.streets.undo", list.size()), true);
            } else if (list.size() >= StreetStore.MAX_POINTS) {
                sp.sendMessage(Text.translatable("msg.station_announcer.streets.full", StreetStore.MAX_POINTS), true);
            } else {
                list.add(NbtLong.of(context.getBlockPos().asLong()));
                sp.sendMessage(Text.translatable(list.size() < 2 ? "msg.station_announcer.streets.first"
                        : "msg.station_announcer.streets.point", list.size()), true);
            }
            stack.getOrCreateNbt().put(KEY, list);
        }
        return ActionResult.SUCCESS;
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity player, Hand hand) {
        ItemStack stack = player.getStackInHand(hand);
        if (player.isSneaking()) {
            if (!world.isClient()) {
                clear(stack);
                player.sendMessage(Text.translatable("msg.station_announcer.streets.cleared"), true);
            }
            return TypedActionResult.success(stack, world.isClient());
        }
        int count = blocks(stack).size();
        if (count >= 2) {
            if (world.isClient()) {
                Streets.NEW_SCREEN_OPENER.accept(hand, count);
            }
            return TypedActionResult.success(stack, world.isClient());
        }
        if (!world.isClient() && player instanceof ServerPlayerEntity sp) {
            if (!Streets.allowed(sp)) {
                sp.sendMessage(Text.translatable("msg.station_announcer.streets.not_allowed"), true);
            } else {
                StreetStore.Street near = Streets.nearest(sp);
                if (near != null) {
                    Streets.openEdit(sp, hand, near);
                } else {
                    sp.sendMessage(Text.translatable("msg.station_announcer.streets.hint"), true);
                }
            }
        }
        return TypedActionResult.success(stack, world.isClient());
    }

    @Override
    public boolean hasGlint(ItemStack stack) {
        return !blocks(stack).isEmpty();
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        int n = blocks(stack).size();
        if (n > 0) {
            tooltip.add(Text.translatable("tooltip.station_announcer.street_namer.points", n).formatted(Formatting.GRAY));
        }
        tooltip.add(Text.translatable("tooltip.station_announcer.street_namer.use").formatted(Formatting.DARK_GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.street_namer.name").formatted(Formatting.DARK_GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.street_namer.edit").formatted(Formatting.DARK_GRAY));
    }
}
