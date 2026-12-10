package com.stationannouncer.client.render;

import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

/** The client's copy of the world's nudged-block offsets ({@link Nudge#CLIENT}) and the re-mesh when one changes. */
@Environment(EnvType.CLIENT)
public final class NudgeClient {
    /** Client thread only; {@link Nudge#CLIENT} gets a fresh copy after every change. */
    private static final Long2LongOpenHashMap MAP = new Long2LongOpenHashMap();

    private NudgeClient() {
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(Nudges.SYNC_S2C, (client, handler, buf, sender) -> {
            boolean first = buf.readBoolean();
            int count = buf.readInt();
            long[] data = new long[count * 2];
            for (int i = 0; i < data.length; i++) {
                data[i] = buf.readLong();
            }
            client.execute(() -> {
                if (first) {
                    long[] old = MAP.keySet().toLongArray();
                    MAP.clear();
                    for (long pos : old) {
                        remesh(client, pos);
                    }
                }
                for (int i = 0; i < data.length; i += 2) {
                    MAP.put(data[i], data[i + 1]);
                    remesh(client, data[i]);
                }
                publish();
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(Nudges.SET_S2C, (client, handler, buf, sender) -> {
            long pos = buf.readLong();
            long value = buf.readLong();
            client.execute(() -> {
                if (value == 0) {
                    MAP.remove(pos);
                } else {
                    MAP.put(pos, value);
                }
                publish();
                remesh(client, pos);
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            MAP.clear();
            publish();
        }));
    }

    private static void publish() {
        Nudge.mark(MAP);
        Nudge.CLIENT = MAP.isEmpty() ? null : new Long2LongOpenHashMap(MAP);
    }

    private static void remesh(MinecraftClient client, long packedPos) {
        if (client.worldRenderer == null || client.world == null) {
            return;
        }
        int x = BlockPos.unpackLongX(packedPos);
        int y = BlockPos.unpackLongY(packedPos);
        int z = BlockPos.unpackLongZ(packedPos);
        client.worldRenderer.scheduleBlockRenders(x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
    }
}
