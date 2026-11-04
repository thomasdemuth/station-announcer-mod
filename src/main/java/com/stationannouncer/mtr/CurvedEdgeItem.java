package com.stationannouncer.mtr;

import com.stationannouncer.material.MaterialPalette;
import net.minecraft.block.Block;
import net.minecraft.client.item.TooltipContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * The curved platform edge's item: right-click the air to open the shape /
 * material picker; placing continues the edge beside it (sneak = the picked
 * shape). Settings live in the stack's NBT (keys on {@link CurvedPlatformEdgeBlock}).
 */
public class CurvedEdgeItem extends BlockItem {
    /** Client hook: open the picker for the stack in a hand. No-op on a server. */
    public static Consumer<Hand> PICKER_OPENER = hand -> {
    };

    public CurvedEdgeItem(Block block, Settings settings) {
        super(block, settings);
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity user, Hand hand) {
        if (world.isClient) {
            PICKER_OPENER.accept(hand);
        }
        return TypedActionResult.success(user.getStackInHand(hand), world.isClient);
    }

    public static int shape(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return nbt != null && nbt.contains(CurvedPlatformEdgeBlock.NBT_SHAPE)
                ? nbt.getInt(CurvedPlatformEdgeBlock.NBT_SHAPE) : CurvedCut.FLAT;
    }

    public static boolean straight(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return nbt != null && nbt.getInt(CurvedPlatformEdgeBlock.NBT_AUTO) == CurvedPlatformEdgeBlock.AUTO_STRAIGHT;
    }

    public static boolean strip(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return nbt == null || !nbt.contains(CurvedPlatformEdgeBlock.NBT_STRIP) || nbt.getBoolean(CurvedPlatformEdgeBlock.NBT_STRIP);
    }

    /** "" = concrete. */
    public static String material(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return nbt != null ? nbt.getString(CurvedPlatformEdgeBlock.NBT_MATERIAL) : "";
    }

    public static void write(ItemStack stack, int shape, boolean straight, boolean strip, String material) {
        NbtCompound nbt = stack.getOrCreateNbt();
        nbt.putInt(CurvedPlatformEdgeBlock.NBT_SHAPE, shape);
        nbt.putInt(CurvedPlatformEdgeBlock.NBT_AUTO, straight ? CurvedPlatformEdgeBlock.AUTO_STRAIGHT : CurvedPlatformEdgeBlock.AUTO_BEND);
        nbt.putBoolean(CurvedPlatformEdgeBlock.NBT_STRIP, strip);
        if (material == null || material.isEmpty()) {
            nbt.remove(CurvedPlatformEdgeBlock.NBT_MATERIAL);
        } else {
            nbt.putString(CurvedPlatformEdgeBlock.NBT_MATERIAL, material);
        }
    }

    @Override
    public Text getName(ItemStack stack) {
        String material = material(stack);
        if (material.isEmpty()) {
            return super.getName(stack);
        }
        return Text.translatable("item.station_announcer.curved_platform_edge.material", MaterialPalette.displayName(material));
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        int shape = shape(stack);
        int a = Math.round(CurvedPlatformEdgeBlock.depthPx(CurvedCut.aOf(shape)));
        int b = Math.round(CurvedPlatformEdgeBlock.depthPx(CurvedCut.bOf(shape)));
        tooltip.add(Text.translatable("tooltip.station_announcer.curved_edge.shape", a, b).formatted(Formatting.GRAY));
        tooltip.add(Text.translatable(straight(stack) ? "tooltip.station_announcer.curved_edge.auto_straight"
                : "tooltip.station_announcer.curved_edge.auto_bend").formatted(Formatting.GRAY));
        if (!strip(stack)) {
            tooltip.add(Text.translatable("tooltip.station_announcer.curved_edge.no_strip").formatted(Formatting.GRAY));
        }
        tooltip.add(Text.translatable("tooltip.station_announcer.curved_edge.hint").formatted(Formatting.DARK_GRAY));
    }
}
