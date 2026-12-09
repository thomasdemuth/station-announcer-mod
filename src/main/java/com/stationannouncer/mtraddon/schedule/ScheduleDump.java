package com.stationannouncer.mtraddon.schedule;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.stationannouncer.mtraddon.interline.Timetable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reads the JSON {@link ScheduleExport} writes back into replay objects — pure Java + Gson,
 * so the offline tools and tests can work from a saved world's fixture.
 */
public final class ScheduleDump {
    public final long gameMillisPerDay;
    /** Depots as they run today, by id (insertion = file order). */
    public final Map<Long, ScheduleSim.Depot> depots = new LinkedHashMap<>();
    public final Map<Long, String> depotNames = new LinkedHashMap<>();
    /** Departures MTR had accepted per depot when the dump was written. */
    public final Map<Long, Integer> mtrAccepted = new LinkedHashMap<>();
    /** Hold rules by ruled platform id (empty in dumps written before they were exported). */
    public final Map<Long, ScheduleSim.Hold> holds = new LinkedHashMap<>();
    public final long maxHoldMillis;
    private final JsonObject platforms;
    private final JsonObject routes;

    public ScheduleDump(JsonObject root) {
        gameMillisPerDay = root.get("gameMillisPerDay").getAsLong();
        platforms = root.getAsJsonObject("platforms");
        routes = root.getAsJsonObject("routes");
        maxHoldMillis = root.has("maxHoldSeconds") ? root.get("maxHoldSeconds").getAsLong() * 1000 : ScheduleSim.DEFAULT_MAX_HOLD_MILLIS;
        if (root.has("holdRules")) {
            for (Map.Entry<String, JsonElement> entry : root.getAsJsonObject("holdRules").entrySet()) {
                JsonObject hold = entry.getValue().getAsJsonObject();
                JsonArray list = hold.getAsJsonArray("watched");
                long[] watched = new long[list.size()];
                for (int i = 0; i < watched.length; i++) {
                    watched[i] = list.get(i).getAsLong();
                }
                holds.put(Long.parseLong(entry.getKey()), new ScheduleSim.Hold(watched,
                        hold.get("seconds").getAsLong() * 1000, hold.get("transferSeconds").getAsLong() * 1000));
            }
        }
        // Slider lists are millis of the game day; on the replay's clock (real millis) that day starts here.
        long gameDayStart = root.has("gameMidnightMillis") ? Math.floorMod(root.get("gameMidnightMillis").getAsLong(), gameMillisPerDay) : 0;
        for (JsonElement element : root.getAsJsonArray("depots")) {
            JsonObject d = element.getAsJsonObject();
            long id = d.get("id").getAsLong();
            String name = d.get("name").getAsString();
            List<ScheduleSim.Siding> sidings = new ArrayList<>();
            int accepted = 0;
            for (JsonElement se : d.getAsJsonArray("sidings")) {
                JsonObject s = se.getAsJsonObject();
                JsonArray st = s.getAsJsonArray("stops");
                ScheduleSim.Stop[] stops = new ScheduleSim.Stop[st.size()];
                for (int i = 0; i < stops.length; i++) {
                    JsonArray x = st.get(i).getAsJsonArray();
                    stops[i] = new ScheduleSim.Stop(x.get(0).getAsLong(), x.get(1).getAsLong(), x.get(3).getAsLong(), x.get(4).getAsLong());
                }
                sidings.add(new ScheduleSim.Siding(s.get("id").getAsLong(), s.get("trains").getAsInt(),
                        s.get("journeyMillis").getAsLong(), stops, s.get("dwellCutPct").getAsInt(), s.get("speedUpPct").getAsInt()));
                accepted += s.getAsJsonArray("departures").size();
            }
            ScheduleSim.Depot depot;
            if (d.get("realTime").getAsBoolean()) {
                JsonArray list = d.getAsJsonArray("realTimeDepartures");
                long[] departures = new long[list.size()];
                for (int i = 0; i < departures.length; i++) {
                    departures[i] = list.get(i).getAsLong();
                }
                depot = ScheduleSim.Depot.realTime(id, name, departures, sidings);
            } else {
                long[] frequencies = new long[24];
                for (int i = 0; i < 24; i++) {
                    frequencies[i] = d.getAsJsonArray("frequencies").get(i).getAsLong();
                }
                long[] departures = Timetable.departures(frequencies, gameMillisPerDay);
                long delay = Math.floorMod(d.get("delayMillis").getAsLong() + gameDayStart, gameMillisPerDay);
                for (int i = 0; i < departures.length; i++) {
                    departures[i] = (departures[i] + delay) % gameMillisPerDay;
                }
                Arrays.sort(departures);
                depot = ScheduleSim.Depot.sliders(id, name, departures, gameMillisPerDay, sidings);
            }
            depots.put(id, depot);
            depotNames.put(id, name);
            mtrAccepted.put(id, accepted);
        }
    }

    /** The depot whose name starts with / equals {@code name}; null when none or ambiguous matches go to the exact one. */
    public ScheduleSim.Depot depot(String name) {
        ScheduleSim.Depot found = null;
        for (ScheduleSim.Depot depot : depots.values()) {
            if (depot.name().equals(name)) {
                return depot;
            }
            if (depot.name().startsWith(name)) {
                found = depot;
            }
        }
        return found;
    }

    /** Platform id by station and platform name, 0 when unknown. */
    public long platform(String station, String platformName) {
        for (Map.Entry<String, JsonElement> entry : platforms.entrySet()) {
            JsonObject p = entry.getValue().getAsJsonObject();
            if (p.get("station").getAsString().equals(station) && p.get("name").getAsString().equals(platformName)) {
                return Long.parseLong(entry.getKey());
            }
        }
        return 0;
    }

    public String platformLabel(long platformId) {
        JsonObject p = platforms.getAsJsonObject(Long.toString(platformId));
        return p == null ? Long.toString(platformId) : p.get("station").getAsString() + "/" + p.get("name").getAsString();
    }

    public String routeName(long routeId) {
        JsonObject r = routes.getAsJsonObject(Long.toString(routeId));
        return r == null ? Long.toString(routeId) : r.get("name").getAsString();
    }
}
