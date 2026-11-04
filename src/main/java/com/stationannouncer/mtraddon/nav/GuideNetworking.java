package com.stationannouncer.mtraddon.nav;

import com.stationannouncer.StationAnnouncer;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.data.Station;
import org.mtr.core.simulation.Simulator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Transit Guide's one round trip: the whole station list of the player's dimension,
 * each with the bullets of the lines calling there. MTR only syncs stations NEAR the
 * player to a client, so a "where to?" list has to come from the server.
 *
 * <pre>
 * C2S guide_stations_request: (empty)
 * S2C guide_stations: varInt count (max 2048), per station:
 *     string name (64), varInt lineCount (max 8), per line: string label (8), int color
 * </pre>
 * Planning itself stays on {@code /nav <exact name>} — the same path, messages and HUD.
 */
public final class GuideNetworking {
    public static final Identifier STATIONS_REQUEST_C2S = StationAnnouncer.id("guide_stations_request");
    public static final Identifier STATIONS_S2C = StationAnnouncer.id("guide_stations");
    public static final int MAX_STATIONS = 2048;
    public static final int MAX_LINES = 8;

    /** One request per player per 2 s is plenty for a screen that asks once on open. */
    private static final Map<UUID, Long> LAST_REQUEST = new ConcurrentHashMap<>();

    private record Line(String label, int color) {
    }

    private GuideNetworking() {
    }

    public static final TransitGuideItem TRANSIT_GUIDE = new TransitGuideItem(new net.minecraft.item.Item.Settings().maxCount(1));

    public static void register() {
        net.minecraft.registry.Registry.register(net.minecraft.registry.Registries.ITEM,
                StationAnnouncer.id("transit_guide"), TRANSIT_GUIDE);
        com.stationannouncer.ModContent.OPERATIONS_ENTRIES.add(TRANSIT_GUIDE);
        ServerPlayNetworking.registerGlobalReceiver(STATIONS_REQUEST_C2S, (server, player, handler, buf, sender) ->
                server.execute(() -> request(server, player)));
    }

    private static void request(MinecraftServer server, ServerPlayerEntity player) {
        long now = System.currentTimeMillis();
        Long last = LAST_REQUEST.get(player.getUuid());
        if (last != null && now - last < 2000) {
            return;
        }
        LAST_REQUEST.put(player.getUuid(), now);
        Simulator simulator = NavCommand.simulatorFor(player.getServerWorld());
        if (simulator == null) {
            return;
        }
        UUID id = player.getUuid();
        simulator.run(() -> {
            Map<String, List<Line>> stations;
            try {
                BoardingAdvice.refresh(simulator);
                stations = collect(simulator);
            } catch (Throwable throwable) {
                StationAnnouncer.LOGGER.warn("Transit Guide station list failed ({})", throwable.toString());
                return;
            }
            server.execute(() -> {
                ServerPlayerEntity target = server.getPlayerManager().getPlayer(id);
                if (target != null) {
                    ServerPlayNetworking.send(target, STATIONS_S2C, write(stations));
                }
            });
        });
    }

    /** SIMULATOR THREAD: name → the lines (bullet + colour) calling there, sorted by name. */
    private static Map<String, List<Line>> collect(Simulator simulator) {
        Map<Long, List<Line>> byStation = new HashMap<>();
        for (Route route : simulator.routes) {
            if (route == null || route.getHidden()) {
                continue;
            }
            String label = NavPlanner.routeLabel(route.getRouteNumber(), route.getName());
            Line line = new Line(label, route.getColor() & 0xFFFFFF);
            for (RoutePlatformData data : route.getRoutePlatforms()) {
                Platform platform = data == null ? null : data.platform;
                Station station = platform == null ? null : platform.area;
                if (station == null) {
                    continue;
                }
                List<Line> lines = byStation.computeIfAbsent(station.getId(), k -> new ArrayList<>());
                if (lines.size() < MAX_LINES && lines.stream().noneMatch(l -> l.color == line.color
                        && l.label.equalsIgnoreCase(line.label))) {
                    lines.add(line);
                }
            }
        }
        List<Station> sorted = new ArrayList<>();
        for (Station station : simulator.stations) {
            if (station != null && !NavPlanner.displayName(station.getName()).isEmpty()) {
                sorted.add(station);
            }
        }
        sorted.sort((a, b) -> NavPlanner.displayName(a.getName()).compareToIgnoreCase(NavPlanner.displayName(b.getName())));
        Map<String, List<Line>> out = new LinkedHashMap<>();
        for (Station station : sorted) {
            String name = NavPlanner.displayName(station.getName());
            String key = name.toLowerCase(Locale.ROOT);
            if (out.size() >= MAX_STATIONS) {
                break;
            }
            // same-named stations (MTR allows them) merge: /nav cannot tell them apart anyway
            List<Line> lines = out.computeIfAbsent(key + "\u0000" + name, k -> new ArrayList<>());
            for (Line l : byStation.getOrDefault(station.getId(), List.of())) {
                if (lines.size() < MAX_LINES && !lines.contains(l)) {
                    lines.add(l);
                }
            }
        }
        return out;
    }

    private static PacketByteBuf write(Map<String, List<Line>> stations) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(stations.size());
        for (Map.Entry<String, List<Line>> entry : stations.entrySet()) {
            String name = entry.getKey().substring(entry.getKey().indexOf('\u0000') + 1);
            buf.writeString(name.length() > 64 ? name.substring(0, 64) : name, 64);
            buf.writeVarInt(entry.getValue().size());
            for (Line line : entry.getValue()) {
                buf.writeString(line.label.length() > 8 ? line.label.substring(0, 8) : line.label, 8);
                buf.writeInt(line.color);
            }
        }
        return buf;
    }
}
