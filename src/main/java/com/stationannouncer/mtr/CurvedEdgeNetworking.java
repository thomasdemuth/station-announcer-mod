package com.stationannouncer.mtr;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.material.MaterialPalette;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/**
 * The curved edge editor's packets: the settings of the item in a hand, and an
 * edit of one placed block (brush).
 */
public final class CurvedEdgeNetworking {
    /** C2S: hand byte, shape varint, straight bool, strip bool, material ("" = concrete). */
    public static final Identifier ITEM_C2S = StationAnnouncer.id("curved_edge_item");
    /** C2S: pos, facing byte (horizontal id), shape varint, strip bool, material ("" = concrete). */
    public static final Identifier BLOCK_C2S = StationAnnouncer.id("curved_edge_block");

    /** C2S: hand byte, material (platform edge item; "" = concrete). */
    public static final Identifier EDGE_ITEM_C2S = StationAnnouncer.id("platform_edge_item");
    /** C2S: pos, material, whole-run bool (retexture a placed platform edge, straight or curved). */
    public static final Identifier EDGE_BLOCK_C2S = StationAnnouncer.id("platform_edge_block");
    private static final int MAX_RUN = 256;

    private CurvedEdgeNetworking() {
    }

    static void register() {
        ServerPlayNetworking.registerGlobalReceiver(ITEM_C2S, (server, player, handler, buf, responseSender) -> {
            Hand hand = buf.readByte() == 1 ? Hand.OFF_HAND : Hand.MAIN_HAND;
            int shape = buf.readVarInt();
            boolean straight = buf.readBoolean();
            boolean strip = buf.readBoolean();
            String material = buf.readString(MaterialPalette.MAX_MATERIAL_LENGTH);
            server.execute(() -> {
                ItemStack stack = player.getStackInHand(hand);
                if (!(stack.getItem() instanceof CurvedEdgeItem) || !validMaterial(material)) {
                    return;
                }
                CurvedEdgeItem.write(stack, clampShape(shape), straight, strip, material);
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(BLOCK_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            int facing = buf.readByte();
            int shape = buf.readVarInt();
            boolean strip = buf.readBoolean();
            String material = buf.readString(MaterialPalette.MAX_MATERIAL_LENGTH);
            server.execute(() -> editBlock(player, pos, facing, shape, strip, material));
        });
        ServerPlayNetworking.registerGlobalReceiver(EDGE_ITEM_C2S, (server, player, handler, buf, responseSender) -> {
            Hand hand = buf.readByte() == 1 ? Hand.OFF_HAND : Hand.MAIN_HAND;
            String material = buf.readString(MaterialPalette.MAX_MATERIAL_LENGTH);
            server.execute(() -> {
                ItemStack stack = player.getStackInHand(hand);
                if (stack.getItem() instanceof PlatformEdgeItem && validMaterial(material)) {
                    PlatformEdgeItem.setMaterial(stack, material);
                }
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(EDGE_BLOCK_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            String material = buf.readString(MaterialPalette.MAX_MATERIAL_LENGTH);
            boolean run = buf.readBoolean();
            server.execute(() -> retextureEdges(player, pos, material, run));
        });
    }

    private static void editBlock(ServerPlayerEntity player, BlockPos pos, int facing, int shape, boolean strip,
                                  String material) {
        if (player.squaredDistanceTo(pos.toCenterPos()) > 12 * 12 || !validMaterial(material)
                || !player.getWorld().canPlayerModifyAt(player, pos) || !player.canModifyBlocks()) {
            return;
        }
        BlockState state = player.getWorld().getBlockState(pos);
        if (!(state.getBlock() instanceof CurvedPlatformEdgeBlock)) {
            return;
        }
        BlockState next = CurvedCut.withIndex(state.with(CurvedPlatformEdgeBlock.TRACK_SIDE,
                Direction.fromHorizontal(facing & 3)), clampShape(shape));
        next = CurvedPlatformEdgeBlock.withSurface(next, player.getWorld(), pos, material, strip, player);
        if (next != state) {
            player.getWorld().setBlockState(pos, next, Block.NOTIFY_ALL);
        }
    }

    /**
     * Put {@code material} under the strip of the edge at {@code pos} and, with
     * {@code run}, of every edge joined to it (straight or curved, diagonals too,
     * same level) that had the same floor. A straight edge becomes a flat curved
     * one (the block that draws materials).
     */
    private static void retextureEdges(ServerPlayerEntity player, BlockPos pos, String material, boolean run) {
        var world = player.getWorld();
        if (player.squaredDistanceTo(pos.toCenterPos()) > 12 * 12 || MaterialPalette.parse(material) == null
                || !world.canPlayerModifyAt(player, pos) || !player.canModifyBlocks()) {
            return;
        }
        BlockState start = world.getBlockState(pos);
        if (!PlatformEdgeItem.isEdge(start)) {
            return;
        }
        if (MaterialPalette.curvedIndexFor(material, false) < 0) {
            player.sendMessage(net.minecraft.text.Text.translatable("msg.station_announcer.curved_edge.palette_full",
                    MaterialPalette.CURVED_SLOTS), true);
            return;
        }
        String old = floorOf(start);
        java.util.Set<BlockPos> seen = new java.util.HashSet<>();
        java.util.ArrayDeque<BlockPos> queue = new java.util.ArrayDeque<>();
        queue.add(pos.toImmutable());
        seen.add(pos.toImmutable());
        int changed = 0;
        while (!queue.isEmpty() && changed < MAX_RUN) {
            BlockPos at = queue.poll();
            BlockState state = world.getBlockState(at);
            if (!PlatformEdgeItem.isEdge(state) || !floorOf(state).equals(old)) {
                continue;
            }
            BlockState next = PlatformEdgeItem.retextured(state, world, at, material, player);
            if (next != state) {
                world.setBlockState(at, next, Block.NOTIFY_ALL);
            }
            changed++;
            if (!run) {
                break;
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    BlockPos n = at.add(dx, 0, dz);
                    if (seen.add(n)) {
                        queue.add(n);
                    }
                }
            }
        }
        player.sendMessage(net.minecraft.text.Text.translatable("msg.station_announcer.material.retextured", changed,
                MaterialPalette.displayName(material)), true);
    }

    /** What an edge's floor is: its material, or "" for concrete. */
    private static String floorOf(BlockState state) {
        return state.isOf(CurvedPlatforms.CURVED_PLATFORM_EDGE) ? CurvedPlatformEdgeBlock.materialOf(state, false) : "";
    }

    private static int clampShape(int shape) {
        return shape >= 0 && shape < CurvedCut.COUNT ? shape : CurvedCut.FLAT;
    }

    private static boolean validMaterial(String material) {
        return material.isEmpty() || MaterialPalette.parse(material) != null;
    }
}
