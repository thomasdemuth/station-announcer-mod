package com.stationannouncer.cctv;

import net.minecraft.client.item.TooltipContext;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemUsageContext;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.TypedActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Wires cameras to monitors, either end first:
 * <ul>
 *   <li>Click a monitor: it is selected; every camera clicked next is added
 *       to it (up to four), and the monitor stays selected.</li>
 *   <li>Click a camera: it is selected; the next monitor clicked gets it,
 *       then the selection clears.</li>
 *   <li>Sneak-click a camera with a monitor selected: take it off that monitor.
 *       Sneak-click a monitor: clear all its cameras.</li>
 *   <li>Sneak-click air: clear the selection.</li>
 * </ul>
 * The client draws beams from every monitor to its cameras while this is held.
 */
public class CctvLinkItem extends Item {
    public static final String NBT_POS = "CctvSelected";
    public static final String NBT_KIND = "CctvKind"; // "screen" | "camera"
    private static final String NBT_DIM = "CctvDim";
    public static final int MAX_DISTANCE = 256;

    public CctvLinkItem(Settings settings) {
        super(settings);
    }

    @Nullable
    public static BlockPos selected(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return nbt != null && nbt.contains(NBT_POS) ? BlockPos.fromLong(nbt.getLong(NBT_POS)) : null;
    }

    public static boolean selectedIsScreen(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return nbt != null && "screen".equals(nbt.getString(NBT_KIND));
    }

    @Override
    public ActionResult useOnBlock(ItemUsageContext context) {
        World world = context.getWorld();
        PlayerEntity player = context.getPlayer();
        BlockPos pos = context.getBlockPos();
        boolean isScreen = world.getBlockEntity(pos) instanceof CctvScreenBlockEntity;
        boolean isCamera = world.getBlockEntity(pos) instanceof CctvCameraBlockEntity;
        if (player == null || (!isScreen && !isCamera)) {
            return ActionResult.PASS;
        }
        if (world.isClient) {
            return ActionResult.SUCCESS;
        }
        ItemStack stack = context.getStack();
        BlockPos sel = selected(stack);
        boolean selHere = sel != null && world.getRegistryKey().getValue().toString()
                .equals(stack.getNbt().getString(NBT_DIM));
        boolean selScreen = selHere && selectedIsScreen(stack) && world.getBlockEntity(sel) instanceof CctvScreenBlockEntity;
        boolean selCamera = selHere && !selectedIsScreen(stack) && world.getBlockEntity(sel) instanceof CctvCameraBlockEntity;

        if (isScreen && player.isSneaking()) {
            CctvScreenBlockEntity screen = (CctvScreenBlockEntity) world.getBlockEntity(pos);
            screen.clearCameras();
            say(player, "msg.station_announcer.cctv.cleared");
        } else if (isCamera && player.isSneaking()) {
            if (selScreen && ((CctvScreenBlockEntity) world.getBlockEntity(sel)).removeCamera(pos)) {
                say(player, "msg.station_announcer.cctv.removed");
            } else {
                say(player, "msg.station_announcer.cctv.not_on_screen");
            }
        } else if (isCamera && selScreen) {
            link(player, (CctvScreenBlockEntity) world.getBlockEntity(sel), pos);
        } else if (isScreen && selCamera) {
            if (link(player, (CctvScreenBlockEntity) world.getBlockEntity(pos), sel)) {
                clear(stack);
            }
        } else {
            select(stack, world, pos, isScreen);
            say(player, isScreen ? "msg.station_announcer.cctv.screen_selected" : "msg.station_announcer.cctv.camera_selected");
        }
        return ActionResult.CONSUME;
    }

    private static boolean link(PlayerEntity player, CctvScreenBlockEntity screen, BlockPos camera) {
        if (!camera.isWithinDistance(screen.getPos(), MAX_DISTANCE)) {
            say(player, "msg.station_announcer.cctv.too_far");
            return false;
        }
        if (screen.getCameras().contains(camera)) {
            say(player, "msg.station_announcer.cctv.already");
            return false;
        }
        if (!screen.addCamera(camera)) {
            say(player, "msg.station_announcer.cctv.full");
            return false;
        }
        player.sendMessage(Text.translatable("msg.station_announcer.cctv.linked", screen.getCameras().size(),
                CctvScreenBlockEntity.MAX_CAMERAS), true);
        return true;
    }

    private static void select(ItemStack stack, World world, BlockPos pos, boolean screen) {
        NbtCompound nbt = stack.getOrCreateNbt();
        nbt.putLong(NBT_POS, pos.asLong());
        nbt.putString(NBT_KIND, screen ? "screen" : "camera");
        nbt.putString(NBT_DIM, world.getRegistryKey().getValue().toString());
    }

    private static void clear(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        if (nbt != null) {
            nbt.remove(NBT_POS);
            nbt.remove(NBT_KIND);
            nbt.remove(NBT_DIM);
        }
    }

    private static void say(PlayerEntity player, String key) {
        player.sendMessage(Text.translatable(key), true);
    }

    @Override
    public TypedActionResult<ItemStack> use(World world, PlayerEntity player, Hand hand) {
        ItemStack stack = player.getStackInHand(hand);
        if (!player.isSneaking() || selected(stack) == null) {
            return TypedActionResult.pass(stack);
        }
        if (!world.isClient) {
            clear(stack);
            say(player, "msg.station_announcer.cctv.selection_cleared");
        }
        return TypedActionResult.success(stack, world.isClient);
    }

    @Override
    public boolean hasGlint(ItemStack stack) {
        return selected(stack) != null;
    }

    @Override
    public void appendTooltip(ItemStack stack, @Nullable World world, List<Text> tooltip, TooltipContext context) {
        tooltip.add(Text.translatable("tooltip.station_announcer.cctv_link.1").formatted(Formatting.GRAY));
        tooltip.add(Text.translatable("tooltip.station_announcer.cctv_link.2").formatted(Formatting.GRAY));
    }
}
