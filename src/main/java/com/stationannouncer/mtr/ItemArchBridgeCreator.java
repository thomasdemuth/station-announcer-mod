package com.stationannouncer.mtr;

import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import org.mtr.core.data.Rail;
import org.mtr.mapping.holder.ActionResult;
import org.mtr.mapping.holder.Hand;
import org.mtr.mapping.holder.ItemSettings;
import org.mtr.mapping.holder.ItemStack;
import org.mtr.mapping.holder.ItemUsageContext;
import org.mtr.mapping.holder.MutableText;
import org.mtr.mapping.holder.PlayerEntity;
import org.mtr.mapping.holder.ServerPlayerEntity;
import org.mtr.mapping.holder.TextFormatting;
import org.mtr.mapping.holder.TooltipContext;
import org.mtr.mapping.holder.World;
import org.mtr.mapping.mapper.TextHelper;
import org.mtr.mod.item.ItemNodeModifierSelectableBlockBase;

import java.util.List;

/**
 * The Arch Bridge Creator: click two rail nodes to PICK the span (the arch's
 * feet land at the two nodes, minus the trims; parallel tracks are found and
 * the arch straddles all of them), see it as a ghost on the real valley in
 * the side panel, Build. Sneak-click a block to use it for the member chosen
 * in the panel; right-click the air for the panel.
 */
public class ItemArchBridgeCreator extends ItemNodeModifierSelectableBlockBase {
    private static final String FROM = "ArchFrom";

    public ItemArchBridgeCreator() {
        super(false, 0, 0, new ItemSettings(new net.minecraft.item.Item.Settings().maxCount(1)));
    }

    @Override
    public ActionResult useOnBlock2(ItemUsageContext context) {
        PlayerEntity player = context.getPlayer();
        net.minecraft.block.BlockState clicked = context.getWorld().getBlockState(context.getBlockPos()).data;
        boolean onNode = clicked.getBlock() instanceof org.mtr.mod.block.BlockNode;
        if (player != null && player.isSneaking() && !onNode && !clicked.isAir()) {
            if (!context.getWorld().isClient()) {
                net.minecraft.item.ItemStack stack = context.getStack().data;
                ArchSpec spec = ArchSpec.read(stack);
                spec.setMaterial(spec.pickTarget, BridgeSpec.stringify(clicked));
                spec.write(stack);
                player.data.sendMessage(Text.translatable("msg.station_announcer.earthworks.picked",
                        Text.translatable(clicked.getBlock().getTranslationKey()), spec.pickTarget.label), true);
            }
            return ActionResult.SUCCESS;
        }
        if (!context.getWorld().isClient()) {
            NbtCompound nbt = context.getStack().data.getNbt();
            if (nbt != null) {
                if (nbt.contains(TAG_POS)) {
                    nbt.putLong(FROM, nbt.getLong(TAG_POS));
                } else {
                    nbt.remove(FROM);
                }
            }
        }
        return MtrPillars.claimNodeClick(context, super.useOnBlock2(context));
    }

    @Override
    protected void onConnect(Rail rail, ServerPlayerEntity player, ItemStack stack, int radius, int height) {
        NbtCompound nbt = stack.data.getNbt();
        net.minecraft.util.math.BlockPos from = nbt != null && nbt.contains(FROM)
                ? net.minecraft.util.math.BlockPos.fromLong(nbt.getLong(FROM)) : null;
        if (nbt != null) {
            nbt.remove(FROM);
        }
        ArchService.pickRail(player.data, rail, from, ArchSpec.read(stack.data));
    }

    @Override
    public void useWithoutResult(World world, PlayerEntity player, Hand hand) {
        if (world.isClient()) {
            MtrPillars.SETTINGS_OPENER.accept(hand.data);
        }
    }

    @Override
    public boolean hasGlint2(ItemStack stack) {
        NbtCompound nbt = stack.data.getNbt();
        return nbt != null && nbt.contains(TAG_POS);
    }

    @Override
    public void addTooltips(ItemStack stack, World world, List<MutableText> tooltip, TooltipContext options) {
        ArchSpec spec = ArchSpec.read(stack.data);
        tooltip.add(TextHelper.literal(spec.type.label + " · " + spec.rib.label + " rib · rise " + spec.rise)
                .formatted(TextFormatting.GRAY));
        tooltip.add(TextHelper.literal("Click two rail nodes: the arch's feet").formatted(TextFormatting.DARK_GRAY));
        tooltip.add(TextHelper.literal("Sneak-click a block: use it for the chosen part").formatted(TextFormatting.DARK_GRAY));
        tooltip.add(TextHelper.translatable("tooltip.station_announcer.creator.settings").formatted(TextFormatting.DARK_GRAY));
    }
}
