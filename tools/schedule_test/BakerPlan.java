import com.google.gson.JsonParser;
import com.stationannouncer.mtraddon.schedule.*;
import com.stationannouncer.mtraddon.schedule.ScheduleSim.*;
import com.stationannouncer.mtraddon.schedule.ServicePlan.*;

import java.nio.file.*;
import java.util.*;

/**
 * Service plans for the real lines of the Nov 2026 fixture, replayed. Run from the repo root:
 *   java -cp OUT:gson.jar tools/schedule_test/BakerPlan.java tools/schedule_test/baker_nov2026.json
 */
public class BakerPlan {
    static ScheduleDump dump;
    static final long S = 1000;

    public static void main(String[] args) throws Exception {
        dump = new ScheduleDump(JsonParser.parseString(Files.readString(Path.of(args[0]))).getAsJsonObject());

        System.out.println("=== Line 2: Full Full Short, 120 s at Slauson/4 ===");
        plan(dump.platform("Slauson", "4"), 120 * S, List.of("Full", "Full", "Short"), Map.of("Full", "Line 2 - 187", "Short", "Line 2 - Slouson"),
                new String[][]{{"187 St", "4"}, {"Slauson", "4"}, {"Albany", "3"}, {"Lookout Court", "3"}, {"Lookout Court", "2"}, {"Albany", "2"}, {"Slauson", "3"}, {"187 St", "3"}});

        for (long headway : new long[]{120, 122, 124, 125, 126, 128, 130}) {
            System.out.println("=== Line 1: 7 A + 5 B, " + headway + " s at Woodyville/3 ===");
            boolean clean = plan(dump.platform("Woodyville", "3"), headway * S, ServicePlan.spread(new String[]{"A", "B"}, new int[]{7, 5}),
                    Map.of("A", "Line 1 - Armory A", "B", "Line 1 - Armory B"),
                    new String[][]{{"Woodyville", "3"}, {"Albany", "4"}, {"Elfwood", "4"}, {"Elfwood", "1"}, {"Albany", "1"}, {"Armory", "2"}});
            if (clean) break;
        }
    }

    static boolean plan(long timingPoint, long headway, List<String> pattern, Map<String, String> depotByKey, String[][] show) {
        List<Variant> variants = new ArrayList<>();
        for (Map.Entry<String, String> entry : depotByKey.entrySet()) {
            Depot depot = dump.depot(entry.getValue());
            variants.add(new Variant(entry.getKey(), depot.id(), ServicePlan.offsetTo(depot.sidings(), timingPoint)));
        }
        Map<Long, long[]> lists = ServicePlan.departures(variants, List.of(new Period(0, ServicePlan.REAL_DAY, headway, pattern)));
        List<Depot> depots = new ArrayList<>();
        for (Variant variant : variants) {
            Depot now = dump.depots.get(variant.depotId());
            depots.add(Depot.realTime(now.id(), now.name(), lists.get(now.id()), now.sidings()));
            System.out.printf("  %-6s %-20s %4d departures a day, %d s to the timing point%n", variant.key(), now.name(), lists.get(now.id()).length, variant.offsetMillis() / S);
        }
        System.out.println("  pattern " + pattern);
        long from = 4 * 3_600 * S, until = from + 2 * 3_600 * S;
        Result result = ScheduleSim.run(new Input(depots, from, until));
        Map<String, Integer> drops = new TreeMap<>();
        for (Dropped drop : result.dropped()) drops.merge(dump.depotNames.get(drop.depotId()) + ": " + drop.reason(), 1, Integer::sum);
        System.out.println("  2 h: " + result.trips() + " trips, dropped " + drops + ", queueing " + result.waits() + " times (" + result.totalWaitMillis() / S + " s)");
        for (String[] where : show) {
            long[] gaps = result.gapsAt(dump.platform(where[0], where[1]), null);
            if (gaps.length == 0) continue;
            Map<Long, Integer> histogram = new TreeMap<>();
            for (long gap : gaps) histogram.merge(Math.round(gap / 1000.0), 1, Integer::sum);
            System.out.printf("  %-18s gaps (s → count) %s%n", where[0] + "/" + where[1], histogram);
        }
        return result.dropped().isEmpty() && result.waits() == 0;
    }
}
