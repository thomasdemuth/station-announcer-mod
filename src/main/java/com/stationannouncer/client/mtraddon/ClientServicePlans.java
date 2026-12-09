package com.stationannouncer.client.mtraddon;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.stationannouncer.mtraddon.schedule.ServicePlans;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.network.PacketByteBuf;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Client side of {@link ServicePlans}: the last snapshot the server sent per line and the
 * requests the Service tab makes. A snapshot is the server's JSON as it came (plan,
 * depots, timing candidates, the last action's report); {@link #version} moves whenever
 * one arrives so a screen can reload its draft.
 */
@Environment(EnvType.CLIENT)
public final class ClientServicePlans {
    private static final Map<String, JsonObject> SNAPSHOTS = new HashMap<>();
    private static final Map<Integer, String> PENDING = new HashMap<>();
    /** Every plan of the world: line → applied. */
    private static final Map<String, Boolean> PLANS = new HashMap<>();
    private static int nextRequest = 1;
    private static int version;

    private ClientServicePlans() {
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(ServicePlans.REPLY_S2C, (client, handler, buf, sender) -> {
            int requestId = buf.readVarInt();
            String text = buf.readString(ServicePlans.MAX_REPLY);
            client.execute(() -> {
                String line = PENDING.remove(requestId);
                try {
                    JsonObject json = JsonParser.parseString(text).getAsJsonObject();
                    if (line != null && json.has("line")) {
                        SNAPSHOTS.put(key(line), json);
                        version++;
                    }
                } catch (Exception ignored) {
                    // an unreadable reply leaves the last snapshot in place
                }
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(ServicePlans.PLANS_S2C, (client, handler, buf, sender) -> {
            Map<String, Boolean> plans = new HashMap<>();
            int count = Math.min(buf.readVarInt(), 4096);
            for (int i = 0; i < count; i++) {
                plans.put(key(buf.readString(128)), buf.readBoolean());
            }
            client.execute(() -> {
                PLANS.clear();
                PLANS.putAll(plans);
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            PLANS.clear();
            SNAPSHOTS.clear();
            PENDING.clear();
        });
    }

    private static String key(String line) {
        return line.trim().toLowerCase(Locale.ROOT);
    }

    /** The line's last snapshot, or null while the first request is on its way. */
    public static JsonObject snapshot(String line) {
        return SNAPSHOTS.get(key(line));
    }

    /** A plan exists for the line (applied or only saved). */
    public static boolean planned(String line) {
        return PLANS.containsKey(key(line));
    }

    /** The line's depots run lists written by its plan. */
    public static boolean applied(String line) {
        return PLANS.getOrDefault(key(line), false);
    }

    public static int version() {
        return version;
    }

    public static boolean busy() {
        return !PENDING.isEmpty();
    }

    /** {@code action}: get | check | apply | force | revert | remove; {@code spec} "" = act on the stored plan. */
    public static void request(String action, String line, String spec) {
        if (!ClientPlayNetworking.canSend(ServicePlans.REQUEST_C2S)) {
            return;
        }
        int id = nextRequest++;
        PENDING.put(id, line);
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(id);
        buf.writeString(action, 16);
        buf.writeString(line, 128);
        buf.writeString(spec, ServicePlans.MAX_SPEC);
        ClientPlayNetworking.send(ServicePlans.REQUEST_C2S, buf);
    }
}
