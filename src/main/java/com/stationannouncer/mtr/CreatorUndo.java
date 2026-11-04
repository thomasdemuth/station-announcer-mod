package com.stationannouncer.mtr;

import net.minecraft.block.BlockState;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * One-step undo for the simple rail creators (pillar, railing, viaduct, el
 * structure): while a build runs, every block it sets goes through
 * {@link #set}, which remembers what was there first; sneak-right-clicking the
 * air with the creator puts it all back. Server thread only; one build per
 * player, kept until the server stops.
 */
public final class CreatorUndo {
    private record Build(RegistryKey<World> dimension, LinkedHashMap<BlockPos, BlockState> before) {
    }

    private static final Map<UUID, Build> LAST = new HashMap<>();
    private static LinkedHashMap<BlockPos, BlockState> recording;

    private CreatorUndo() {
    }

    /** Runs a build and keeps its changes as the player's undo step (when it changed anything). */
    static void record(ServerPlayerEntity player, Runnable build) {
        LinkedHashMap<BlockPos, BlockState> changes = new LinkedHashMap<>();
        recording = changes;
        try {
            build.run();
        } finally {
            recording = null;
        }
        if (!changes.isEmpty()) {
            LAST.put(player.getUuid(), new Build(player.getServerWorld().getRegistryKey(), changes));
        }
    }

    /** Sets a block, remembering the previous state while a build is being recorded. */
    static void set(ServerWorld world, BlockPos pos, BlockState state) {
        if (recording != null) {
            recording.putIfAbsent(pos.toImmutable(), world.getBlockState(pos));
        }
        world.setBlockState(pos, state, 3);
    }

    /** Undoes the player's last creator build. */
    static void undo(ServerPlayerEntity player) {
        Build build = LAST.get(player.getUuid());
        if (build == null) {
            player.sendMessage(Text.translatable("msg.station_announcer.curved_platform.nothing_to_undo"), true);
            return;
        }
        ServerWorld world = player.getServerWorld();
        if (!world.getRegistryKey().equals(build.dimension())) {
            player.sendMessage(Text.translatable("msg.station_announcer.creator.undo_other_world"), true);
            return;
        }
        LAST.remove(player.getUuid());
        List<Map.Entry<BlockPos, BlockState>> entries = new ArrayList<>(build.before().entrySet());
        for (int i = entries.size() - 1; i >= 0; i--) {
            world.setBlockState(entries.get(i).getKey(), entries.get(i).getValue(), 3);
        }
        player.sendMessage(Text.translatable("msg.station_announcer.curved_platform.undone", entries.size()), true);
    }

    /** Clears every stored build (server stop). */
    static void clear() {
        LAST.clear();
    }
}
