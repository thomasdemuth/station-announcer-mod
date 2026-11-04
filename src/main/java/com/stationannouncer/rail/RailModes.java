package com.stationannouncer.rail;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * The rail items' mode, kept on the stack: 0 = Auto (each rail shapes itself),
 * 1 = Run (click a start and an end), 2.. = one forced shape. The pending run
 * start lives on the stack too, so the client can draw the preview.
 */
public final class RailModes {
    public static final String KEY = "RailMode";
    private static final String START = "RailRunStart";
    private static final String DIM = "RailRunDim";
    private static final String HIT_X = "RailRunHitX";
    private static final String HIT_Z = "RailRunHitZ";

    public static final int AUTO = 0;
    public static final int RUN = 1;

    private RailModes() {
    }

    public static int count(RailBlock rail) {
        return 2 + rail.manualShapes();
    }

    public static int get(ItemStack stack, RailBlock rail) {
        int mode = stack.hasNbt() ? stack.getNbt().getInt(KEY) : AUTO;
        return Math.floorMod(mode, count(rail));
    }

    /** The forced shape index, or -1 in Auto / Run. */
    public static int manual(ItemStack stack, RailBlock rail) {
        int mode = get(stack, rail);
        return mode >= 2 ? mode - 2 : -1;
    }

    public static void set(ItemStack stack, int mode) {
        stack.getOrCreateNbt().putInt(KEY, mode);
    }

    public static Text name(RailBlock rail, int mode) {
        return switch (mode) {
            case AUTO -> Text.translatable("gui.station_announcer.rail_mode.auto");
            case RUN -> Text.translatable("gui.station_announcer.rail_mode.run");
            default -> Text.translatable(rail.shapeKey(mode - 2));
        };
    }

    public static net.minecraft.text.MutableText line(RailBlock rail, int mode) {
        return Text.translatable("gui.station_announcer.rail_mode", name(rail, mode), mode + 1, count(rail));
    }

    // ------------------------------------------------------------ run start

    @Nullable
    public static BlockPos start(ItemStack stack, World world) {
        NbtCompound nbt = stack.getNbt();
        if (nbt == null || !nbt.contains(START)) {
            return null;
        }
        if (!world.getRegistryKey().getValue().toString().equals(nbt.getString(DIM))) {
            return null;
        }
        return BlockPos.fromLong(nbt.getLong(START));
    }

    public static boolean hasStart(ItemStack stack) {
        return stack.hasNbt() && stack.getNbt().contains(START);
    }

    public static double hitX(ItemStack stack) {
        return stack.hasNbt() ? stack.getNbt().getDouble(HIT_X) : 0;
    }

    public static double hitZ(ItemStack stack) {
        return stack.hasNbt() ? stack.getNbt().getDouble(HIT_Z) : 0;
    }

    public static void setStart(ItemStack stack, World world, BlockPos pos, double hitX, double hitZ) {
        NbtCompound nbt = stack.getOrCreateNbt();
        nbt.putLong(START, pos.asLong());
        nbt.putString(DIM, world.getRegistryKey().getValue().toString());
        nbt.putDouble(HIT_X, hitX);
        nbt.putDouble(HIT_Z, hitZ);
    }

    public static void clearStart(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        if (nbt != null) {
            nbt.remove(START);
            nbt.remove(DIM);
            nbt.remove(HIT_X);
            nbt.remove(HIT_Z);
        }
    }
}
