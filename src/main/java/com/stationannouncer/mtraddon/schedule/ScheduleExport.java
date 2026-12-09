package com.stationannouncer.mtraddon.schedule;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mixin.SidingSlotAccessor;
import com.stationannouncer.mixin.SidingStopTimesAccessor;
import com.stationannouncer.mtraddon.AddonServerConfig;
import com.stationannouncer.mtraddon.AddonSnapshots;
import com.stationannouncer.mtraddon.analytics.AnalyticsAggregator;
import com.stationannouncer.mtraddon.interline.InterlineService;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import org.mtr.core.data.Depot;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Trip;
import org.mtr.core.simulation.Simulator;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArraySet;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Everything the headless schedule replay ({@link ScheduleSim}) needs about one
 * dimension's railway, read off MTR on the simulator thread: per depot its timetable
 * source (sliders / real-time list / delay), per siding the fleet, journey time, the
 * departures MTR really accepted and the baked stop times.
 *
 * <p>{@code /scheduledump} (level 2) writes it to {@code schedule_dump.json} in the game
 * directory — the fixture the offline tests and calibration read.</p>
 */
public final class ScheduleExport {
    private ScheduleExport() {
    }

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("scheduledump")
                        .requires(source -> source.hasPermissionLevel(2))
                        .executes(context -> dump(context.getSource()))));
    }

    private static int dump(ServerCommandSource source) {
        Simulator simulator = InterlineService.simulatorFor(source.getWorld());
        if (simulator == null) {
            source.sendError(Text.literal("MTR has no railway simulation for this dimension."));
            return 0;
        }
        Path file = FabricLoader.getInstance().getGameDir().resolve("schedule_dump.json");
        simulator.run(() -> {
            String message;
            try {
                JsonObject json = build(simulator);
                Files.writeString(file, new GsonBuilder().create().toJson(json), StandardCharsets.UTF_8);
                message = "Wrote " + json.getAsJsonArray("depots").size() + " depots to " + file.getFileName();
            } catch (Throwable t) {
                StationAnnouncer.LOGGER.warn("Schedule dump failed", t);
                message = "Schedule dump failed: " + t;
            }
            String text = message;
            StationAnnouncer.LOGGER.info("[schedule] {}", text);
            source.getServer().execute(() -> source.sendFeedback(() -> Text.literal(text), false));
        });
        return 1;
    }

    /** Simulator thread. */
    public static JsonObject build(Simulator simulator) {
        JsonObject root = new JsonObject();
        root.addProperty("dimension", simulator.dimension);
        root.addProperty("currentMillis", simulator.getCurrentMillis());
        root.addProperty("wallMillis", System.currentTimeMillis());
        root.addProperty("gameMillisPerDay", simulator.getGameMillisPerDay());
        // Where the game day starts on the real clock: slider depots run on it.
        root.addProperty("gameMidnightMillis", simulator.getMillisOfGameMidnight());
        JsonObject holds = new JsonObject();
        if (AddonServerConfig.get().holdRules.enabled) {
            AddonSnapshots.holdRules().forEach((platformId, rule) -> {
                JsonObject hold = new JsonObject();
                JsonArray watched = new JsonArray();
                for (long id : rule.watched()) {
                    watched.add(id);
                }
                hold.add("watched", watched);
                hold.addProperty("seconds", rule.seconds());
                hold.addProperty("transferSeconds", rule.transferSeconds());
                holds.add(Long.toString(platformId), hold);
            });
        }
        root.add("holdRules", holds);
        root.addProperty("maxHoldSeconds", AddonServerConfig.get().holdRules.maxHoldSeconds);

        JsonObject platforms = new JsonObject();
        JsonObject routes = new JsonObject();
        JsonArray depots = new JsonArray();
        for (Depot depot : simulator.depots) {
            if (depot == null) {
                continue;
            }
            JsonObject out = new JsonObject();
            out.addProperty("id", depot.getId());
            out.addProperty("name", AnalyticsAggregator.displayName(depot.getName()));
            out.addProperty("realTime", depot.getUseRealTime());
            out.addProperty("loop", depot.getRepeatInfinitely());
            out.addProperty("continuous", depot.getTransportMode().continuousMovement);
            out.addProperty("delayMillis", AddonSnapshots.depotDelays().get(depot.getId()));
            JsonArray frequencies = new JsonArray();
            for (int hour = 0; hour < 24; hour++) {
                frequencies.add(depot.getFrequency(hour));
            }
            out.add("frequencies", frequencies);
            out.add("realTimeDepartures", longs(depot.getRealTimeDepartures()));
            JsonArray routeIds = new JsonArray();
            for (Route route : depot.routes) {
                if (route == null) {
                    continue;
                }
                routeIds.add(route.getId());
                if (!routes.has(Long.toString(route.getId()))) {
                    JsonObject r = new JsonObject();
                    r.addProperty("name", route.getName());
                    r.addProperty("number", route.getRouteNumber());
                    JsonArray stops = new JsonArray();
                    for (RoutePlatformData data : route.getRoutePlatforms()) {
                        Platform platform = data.platform;
                        if (platform == null) {
                            continue;
                        }
                        stops.add(platform.getId());
                        if (!platforms.has(Long.toString(platform.getId()))) {
                            JsonObject p = new JsonObject();
                            p.addProperty("name", platform.getName());
                            p.addProperty("station", platform.area == null ? "?" : AnalyticsAggregator.displayName(platform.area.getName()));
                            p.addProperty("dwellMillis", platform.getDwellTime());
                            platforms.add(Long.toString(platform.getId()), p);
                        }
                    }
                    r.add("platforms", stops);
                    routes.add(Long.toString(route.getId()), r);
                }
            }
            out.add("routeIds", routeIds);

            JsonArray sidings = new JsonArray();
            for (Siding siding : depot.savedRails) {
                if (siding == null) {
                    continue;
                }
                SidingSlotAccessor access = (SidingSlotAccessor) (Object) siding;
                JsonObject s = new JsonObject();
                s.addProperty("id", siding.getId());
                s.addProperty("name", siding.getName());
                s.addProperty("trains", siding.getIsManual() ? -1 : siding.getIsUnlimited() ? 0 : siding.getMaxVehicles());
                s.addProperty("journeyMillis", access.stationAnnouncer$getJourneyTime());
                s.addProperty("repeatMillis", access.stationAnnouncer$getRepeatInterval(0));
                s.addProperty("dwellCutPct", siding.getDelayedVehicleReduceDwellTimePercentage());
                s.addProperty("speedUpPct", siding.getDelayedVehicleSpeedIncreasePercentage());
                s.add("departures", longs(access.stationAnnouncer$getDepartures()));
                List<Trip.StopTime> stopTimes = new ArrayList<>();
                for (ObjectArraySet<Trip.StopTime> atPlatform : ((SidingStopTimesAccessor) (Object) siding)
                        .stationAnnouncer$getPlatformTripStopTimes().values()) {
                    stopTimes.addAll(atPlatform);
                }
                stopTimes.sort((a, b) -> Long.compare(a.startTime, b.startTime));
                JsonArray stops = new JsonArray();
                for (Trip.StopTime stopTime : stopTimes) {
                    JsonArray stop = new JsonArray();
                    stop.add(stopTime.platformId);
                    stop.add(stopTime.trip == null || stopTime.trip.route == null ? 0 : stopTime.trip.route.getId());
                    stop.add(stopTime.tripStopIndex);
                    stop.add(stopTime.startTime);
                    stop.add(stopTime.endTime);
                    stops.add(stop);
                }
                s.add("stops", stops);
                sidings.add(s);
            }
            out.add("sidings", sidings);
            depots.add(out);
        }
        root.add("depots", depots);
        root.add("routes", routes);
        root.add("platforms", platforms);
        return root;
    }

    private static JsonArray longs(LongArrayList values) {
        JsonArray out = new JsonArray();
        for (int i = 0; i < values.size(); i++) {
            out.add(values.getLong(i));
        }
        return out;
    }
}
