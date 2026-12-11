package com.stationannouncer.block;

import com.stationannouncer.StationAnnouncer;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Several blocks picked with the Nudge Tool (sneak + left-click, or {@code /nudge select}) that then
 * move together: a push on any one of them pushes each by a pixel from where it already is, a
 * left-click puts them all back on the grid. Per player, kept only while they are online and in
 * the same dimension; the client gets the list to outline it ({@code client/render/NudgeClient}).
 */
public final class NudgeSelection {
    public static final Identifier SYNC_S2C = StationAnnouncer.id("nudge_selection");
    /** One packet's worth of positions, and a box select is scanned block by block: both stay bounded. */
    public static final int MAX = 4096;
    private static final int MAX_SCAN = 1 << 18;

    private static final class Picked {
        RegistryKey<World> dimension;
        final LongLinkedOpenHashSet blocks = new LongLinkedOpenHashSet();
        long lastToggle = Long.MIN_VALUE;
        long lastToggleAt;
    }

    private static final Map<UUID, Picked> PICKED = new HashMap<>();

    private NudgeSelection() {
    }

    public static void forget(UUID player) {
        PICKED.remove(player);
    }

    private static Picked of(PlayerEntity player, ServerWorld world, boolean create) {
        Picked picked = PICKED.get(player.getUuid());
        if (picked != null && picked.dimension != world.getRegistryKey()) {
            picked.blocks.clear();
        }
        if (picked == null && create) {
            PICKED.put(player.getUuid(), picked = new Picked());
        }
        if (picked != null) {
            picked.dimension = world.getRegistryKey();
        }
        return picked;
    }

    private static void sync(PlayerEntity player, Picked picked) {
        if (player instanceof ServerPlayerEntity online) {
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeVarInt(picked.blocks.size());
            for (long pos : picked.blocks) {
                buf.writeLong(pos);
            }
            ServerPlayNetworking.send(online, SYNC_S2C, buf);
        }
    }

    /** The picked position that is {@code pos} or another cell of the same thing; {@code Long.MIN_VALUE} when none. */
    private static long find(Picked picked, ServerWorld world, BlockPos pos) {
        if (picked.blocks.contains(pos.asLong())) {
            return pos.asLong();
        }
        for (BlockPos cell : Cells.of(world.getBlockState(pos), pos)) {
            if (picked.blocks.contains(cell.asLong())) {
                return cell.asLong();
            }
        }
        return Long.MIN_VALUE;
    }

    public static boolean has(PlayerEntity player, ServerWorld world, BlockPos pos) {
        Picked picked = of(player, world, false);
        return picked != null && !picked.blocks.isEmpty() && find(picked, world, pos) != Long.MIN_VALUE;
    }

    /** Sneak + left-click: the block joins the selection, or leaves it. */
    public static void toggle(ServerWorld world, BlockPos pos, PlayerEntity player) {
        BlockState state = world.getBlockState(pos);
        if (!Nudge.eligible(state.getBlock())) {
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.not_this"), true);
            return;
        }
        Picked picked = of(player, world, true);
        // a held button clicks again every few ticks: that is still the one click
        long now = world.getTime();
        boolean held = picked.lastToggle == pos.asLong() && now - picked.lastToggleAt < 10;
        picked.lastToggle = pos.asLong();
        picked.lastToggleAt = now;
        if (held) {
            return;
        }
        long found = find(picked, world, pos);
        if (found != Long.MIN_VALUE) {
            picked.blocks.remove(found);
        } else if (picked.blocks.size() >= MAX) {
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.selection_full", MAX), true);
            return;
        } else {
            picked.blocks.add(pos.asLong());
        }
        sync(player, picked);
        player.sendMessage(Text.translatable(found != Long.MIN_VALUE ? "msg.station_announcer.nudge.selection_removed"
                : "msg.station_announcer.nudge.selection_added", picked.blocks.size()), true);
    }

    /** Every nudgeable block in the box joins the selection. Returns how many are selected then, -1 = box too big. */
    public static int addBox(ServerWorld world, BlockPos a, BlockPos b, PlayerEntity player) {
        BlockPos min = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
        BlockPos max = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
        long volume = (long) (max.getX() - min.getX() + 1) * (max.getY() - min.getY() + 1) * (max.getZ() - min.getZ() + 1);
        if (volume > MAX_SCAN) {
            return -1;
        }
        Picked picked = of(player, world, true);
        for (BlockPos pos : BlockPos.iterate(min, max)) {
            if (picked.blocks.size() >= MAX) {
                break;
            }
            BlockState state = world.getBlockState(pos);
            if (!state.isAir() && Nudge.eligible(state.getBlock()) && find(picked, world, pos) == Long.MIN_VALUE) {
                picked.blocks.add(pos.asLong());
            }
        }
        sync(player, picked);
        return picked.blocks.size();
    }

    public static int clear(ServerWorld world, PlayerEntity player) {
        Picked picked = of(player, world, false);
        if (picked == null || picked.blocks.isEmpty()) {
            return 0;
        }
        int count = picked.blocks.size();
        picked.blocks.clear();
        sync(player, picked);
        return count;
    }

    /**
     * Moves every selected block: by one pixel along {@code direction}, by {@code dx dy dz} pixels, or
     * ({@code reset}) back onto the grid. A thing of several cells moves once; a block that is gone or
     * cannot be nudged any more drops out. Returns how many moved.
     */
    public static int move(ServerWorld world, PlayerEntity player, int dx, int dy, int dz, boolean reset) {
        Picked picked = of(player, world, false);
        if (picked == null || picked.blocks.isEmpty()) {
            return 0;
        }
        LongOpenHashSet done = new LongOpenHashSet();
        int moved = 0;
        boolean dropped = false;
        Nudges.begin();
        try {
            for (var it = picked.blocks.iterator(); it.hasNext(); ) {
                BlockPos pos = BlockPos.fromLong(it.nextLong());
                BlockState state = world.getBlockState(pos);
                if (state.isAir() || !Nudge.eligible(state.getBlock())) {
                    it.remove();
                    dropped = true;
                    continue;
                }
                if (!done.add(pos.asLong())) {
                    continue;
                }
                for (BlockPos cell : Cells.of(state, pos)) {
                    done.add(cell.asLong());
                }
                long value = Nudge.value(((Nudge.Holder) world).stationAnnouncer$nudges(), pos, state);
                int x = reset ? 0 : clamp(Nudge.dx(value) + dx);
                int y = reset ? 0 : clamp(Nudge.dy(value) + dy);
                int z = reset ? 0 : clamp(Nudge.dz(value) + dz);
                if (x != Nudge.dx(value) || y != Nudge.dy(value) || z != Nudge.dz(value)) {
                    Nudges.setAll(world, pos, state, x, y, z);
                    moved++;
                }
            }
        } finally {
            Nudges.end(world);
        }
        if (dropped) {
            sync(player, picked);
        }
        return moved;
    }

    public static void push(ServerWorld world, PlayerEntity player, Direction direction) {
        int moved = move(world, player, direction.getOffsetX(), direction.getOffsetY(), direction.getOffsetZ(), false);
        player.sendMessage(Text.translatable("msg.station_announcer.nudge.selection_moved", moved), true);
    }

    private static int clamp(int px) {
        return Math.max(-Nudge.MAX, Math.min(Nudge.MAX, px));
    }
}
