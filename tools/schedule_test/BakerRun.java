import com.google.gson.*;
import com.stationannouncer.mtraddon.interline.Timetable;
import com.stationannouncer.mtraddon.schedule.ScheduleSim;
import com.stationannouncer.mtraddon.schedule.ScheduleSim.*;

import java.nio.file.*;
import java.util.*;

/**
 * Replays real lines from a /scheduledump fixture. Run from the repo root (after the javac line in
 * ScheduleSimTest's header, with gson on the classpath):
 *   java -cp OUT:gson.jar tools/schedule_test/BakerRun.java tools/schedule_test/baker_nov2026.json "Line 2"
 */
public class BakerRun {
    public static void main(String[] args) throws Exception {
        JsonObject root = JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject();
        long day = root.get("gameMillisPerDay").getAsLong();
        JsonObject platforms = root.getAsJsonObject("platforms");
        JsonObject routes = root.getAsJsonObject("routes");
        for (int a = 1; a < args.length; a++) {
            String line = args[a];
            List<Depot> depots = new ArrayList<>();
            Map<Long, String> names = new HashMap<>();
            System.out.println("\n=== " + line + " ===");
            for (JsonElement element : root.getAsJsonArray("depots")) {
                JsonObject d = element.getAsJsonObject();
                String name = d.get("name").getAsString();
                if (!name.startsWith(line)) continue;
                List<Siding> sidings = new ArrayList<>();
                int mtrAccepted = 0;
                long repeat = 0;
                for (JsonElement se : d.getAsJsonArray("sidings")) {
                    JsonObject s = se.getAsJsonObject();
                    JsonArray st = s.getAsJsonArray("stops");
                    Stop[] stops = new Stop[st.size()];
                    for (int i = 0; i < stops.length; i++) {
                        JsonArray x = st.get(i).getAsJsonArray();
                        stops[i] = new Stop(x.get(0).getAsLong(), x.get(1).getAsLong(), x.get(3).getAsLong(), x.get(4).getAsLong());
                    }
                    sidings.add(new Siding(s.get("id").getAsLong(), s.get("trains").getAsInt(), s.get("journeyMillis").getAsLong(),
                            stops, s.get("dwellCutPct").getAsInt(), s.get("speedUpPct").getAsInt()));
                    mtrAccepted += s.getAsJsonArray("departures").size();
                    repeat = Math.max(repeat, s.get("repeatMillis").getAsLong());
                }
                long[] deps;
                Depot depot;
                if (d.get("realTime").getAsBoolean()) {
                    JsonArray list = d.getAsJsonArray("realTimeDepartures");
                    deps = new long[list.size()];
                    for (int i = 0; i < deps.length; i++) deps[i] = list.get(i).getAsLong();
                    depot = Depot.realTime(d.get("id").getAsLong(), name, deps, sidings);
                } else {
                    long[] f = new long[24];
                    for (int i = 0; i < 24; i++) f[i] = d.getAsJsonArray("frequencies").get(i).getAsLong();
                    deps = Timetable.departures(f, day);
                    long delay = d.get("delayMillis").getAsLong() % day;
                    for (int i = 0; i < deps.length; i++) deps[i] = (deps[i] + delay) % day;
                    Arrays.sort(deps);
                    depot = Depot.sliders(d.get("id").getAsLong(), name, deps, day, sidings);
                }
                long offered = (long) deps.length * depot.repeatCycles();
                System.out.printf("%-26s sidings %d  offered/round %d  MTR accepted %d  (round %d s)%n", name, sidings.size(), offered, mtrAccepted, depot.periodMillis() * depot.repeatCycles() / 1000);
                names.put(depot.id(), name);
                depots.add(depot);
            }
            long warm = 7_200_000, span = 7_200_000;
            Result result = ScheduleSim.run(new Input(depots, warm, warm + span));
            Map<String, Integer> drops = new TreeMap<>();
            for (Dropped drop : result.dropped()) drops.merge(names.get(drop.depotId()) + ": " + drop.reason(), 1, Integer::sum);
            System.out.println("trips " + result.trips() + " in " + span / 1000 + " s, dropped " + drops + ", queueing " + result.waits() + " times, " + result.totalWaitMillis() / 1000 + " s total");
            List<String> rows = new ArrayList<>();
            for (Map.Entry<Long, List<Visit>> entry : result.byPlatform().entrySet()) {
                long[] gaps = result.gapsAt(entry.getKey(), null);
                if (gaps.length < 2) continue;
                JsonObject p = platforms.getAsJsonObject(Long.toString(entry.getKey()));
                long min = Arrays.stream(gaps).min().getAsLong(), max = Arrays.stream(gaps).max().getAsLong();
                long wait = entry.getValue().stream().mapToLong(Visit::waitMillis).sum();
                Set<String> who = new TreeSet<>();
                for (Visit v : entry.getValue()) who.add(routes.getAsJsonObject(Long.toString(v.routeId())).get("name").getAsString().replaceAll(".*\\|\\|", ""));
                rows.add(String.format("%-16s %-7s trains %3d  gap min %4d  avg %4d  max %4d  queue %4d s  %s", p.get("station").getAsString(), p.get("name").getAsString(),
                        entry.getValue().size(), min / 1000, Arrays.stream(gaps).sum() / gaps.length / 1000, max / 1000, wait / 1000, who));
            }
            Collections.sort(rows);
            rows.forEach(System.out::println);
        }
    }
}
