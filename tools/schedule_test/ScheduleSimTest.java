import com.stationannouncer.mtraddon.schedule.ScheduleSim;
import com.stationannouncer.mtraddon.schedule.ScheduleSim.*;
import com.stationannouncer.mtraddon.interline.Timetable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Headless schedule replay (pure Java, no world). Run from the repo root:
 *   javac -d OUT src/main/java/com/stationannouncer/mtraddon/interline/{InterlineModel,Timetable}.java \
 *         src/main/java/com/stationannouncer/mtraddon/schedule/ScheduleSim.java
 *   java -cp OUT tools/schedule_test/ScheduleSimTest.java
 *
 * The Line 2 case (Thomas, 2026-12-01): full line every 100 s + Slauson short turn every 200 s
 * can never be even on the core; "Full, Full, Short" on a 120 s base is.
 */
public class ScheduleSimTest {
    static int fails;
    static final long S = 1000, DAY = 1_200_000, REAL = 86_400_000;
    // platforms: 1 = 187 St, 2 = Kransfield, 3 = Slauson, 4 = Parsons, 5 = Albany (core), 9 = Lookout Court
    static void check(String name, boolean ok, Object detail) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + name + (ok ? "" : "   " + detail));
        if (!ok) fails++;
    }

    static Stop[] stops(long route, long dwell, long... platformAt) {
        Stop[] out = new Stop[platformAt.length / 2];
        for (int i = 0; i < out.length; i++) out[i] = new Stop(platformAt[2 * i], route, platformAt[2 * i + 1] * S, platformAt[2 * i + 1] * S + dwell * S);
        return out;
    }

    static long[] every(long first, long step, long period) {
        List<Long> out = new ArrayList<>();
        for (long t = first; t < period; t += step) out.add(t);
        return out.stream().mapToLong(Long::longValue).toArray();
    }

    public static void main(String[] args) {
        Siding full = new Siding(1, 0, 900 * S, stops(20, 15, 1, 30, 2, 90, 3, 150, 4, 210, 5, 400, 9, 700), 0, 0);
        Siding shortTurn = new Siding(2, 0, 800 * S, stops(21, 15, 3, 40, 4, 100, 5, 290, 9, 590), 0, 0);

        // today: sliders 2 and 1 -> 100 s and 200 s, best phase = short turn in the middle of a gap
        Depot fullNow = Depot.sliders(10, "187", Timetable.departures(Timetable.uniform(2), DAY), DAY, List.of(full));
        Depot shortNow = Depot.sliders(11, "Slauson", shift(Timetable.departures(Timetable.uniform(1), DAY), 160 * S, DAY), DAY, List.of(shortTurn));
        Result now = ScheduleSim.run(new Input(List.of(fullNow, shortNow), DAY, 3 * DAY));
        long[] gapsNow = now.gapsAt(5, null);
        check("sliders: core gaps are 50/50/100", min(gapsNow) == 50 * S && max(gapsNow) == 100 * S, Arrays.toString(gapsNow));

        // plan: 120 s base, pattern Full Full Short, departures timed back from the core (platform 5)
        long base = 120 * S, cycle = 3 * base;
        long[] fullDeps = merge(every(0, cycle, REAL), every(base, cycle, REAL));
        long[] shortDeps = every(2 * base + (400 - 290) * S, cycle, REAL);
        Depot fullPlan = Depot.realTime(10, "187", fullDeps, List.of(full));
        Depot shortPlan = Depot.realTime(11, "Slauson", shortDeps, List.of(shortTurn));
        Result plan = ScheduleSim.run(new Input(List.of(fullPlan, shortPlan), 3_600 * S, 7_200 * S));
        long[] core = plan.gapsAt(5, null);
        check("plan: core is an even 120 s", min(core) == base && max(core) == base, Arrays.toString(core));
        long[] outer = plan.gapsAt(1, null);
        check("plan: 187 St sees 2 and 4 minutes", min(outer) == base && max(outer) == 2 * base, Arrays.toString(outer));
        check("plan: nobody queues", plan.waits() == 0 && plan.dropped().isEmpty(), plan.waits() + " waits");

        // fleet: one siding with 2 trains, 500 s round trip, a departure every 200 s -> every 600 s per train
        Siding two = new Siding(3, 2, 500 * S, stops(30, 15, 5, 100), 0, 0);
        Depot limited = Depot.sliders(12, "fleet", every(0, 200 * S, DAY), DAY, List.of(two));
        Result fleet = ScheduleSim.run(new Input(List.of(limited), DAY, 2 * DAY));
        check("fleet: MTR drops what no train can take", fleet.dropped().size() == 2 && fleet.trips() == 4, fleet.dropped().size() + " dropped, " + fleet.trips() + " trips");
        check("fleet: reason given", fleet.dropped().stream().allMatch(d -> d.reason().equals(ScheduleSim.NO_TRAIN_TIMETABLED)), fleet.dropped());

        // occupancy: two feeds reach platform 5 five seconds apart; the second queues and stays late
        Siding a = new Siding(4, 0, 600 * S, stops(40, 20, 5, 100, 9, 300), 0, 0);
        Siding b = new Siding(5, 0, 600 * S, stops(41, 20, 5, 105, 9, 305), 0, 0);
        Result bunch = ScheduleSim.run(new Input(List.of(Depot.sliders(13, "a", new long[]{0}, DAY, List.of(a)),
                Depot.sliders(14, "b", new long[]{0}, DAY, List.of(b))), 0, DAY));
        Visit second = bunch.byPlatform().get(5L).get(1);
        check("occupancy: follower waits for dwell + clearance", second.waitMillis() == 23 * S, second);
        check("occupancy: the delay reaches the next stop", bunch.byPlatform().get(9L).get(1).lateMillis() == 23 * S, bunch.byPlatform().get(9L));

        // recovery: with a 50 % dwell cut the late train gets 10 s back at each stop
        Siding b2 = new Siding(5, 0, 600 * S, stops(41, 20, 5, 105, 9, 305), 50, 0);
        Siding lead = new Siding(4, 0, 600 * S, stops(40, 20, 5, 100), 0, 0);
        Result recover = ScheduleSim.run(new Input(List.of(Depot.sliders(13, "a", new long[]{0}, DAY, List.of(lead)),
                Depot.sliders(14, "b", new long[]{0}, DAY, List.of(b2))), 0, DAY));
        check("recovery: dwell cut shortens the delay", recover.byPlatform().get(9L).get(0).lateMillis() == 3 * S, recover.byPlatform().get(9L));

        // late home: one train, 190 s round trip, departures every 200 s, but it queues 23 s behind another line
        Siding tight = new Siding(6, 1, 190 * S, stops(50, 20, 5, 105), 0, 0);
        Result late = ScheduleSim.run(new Input(List.of(Depot.sliders(13, "a", every(0, 200 * S, DAY), DAY, List.of(a)),
                Depot.sliders(15, "tight", every(0, 200 * S, DAY), DAY, List.of(tight))), 0, DAY));
        check("late home: the next departure is missed", late.dropped().stream().anyMatch(d -> d.reason().equals(ScheduleSim.TRAIN_LATE_HOME)), late.dropped());

        // hold rule: platform 5 waits for a connection at platform 7 (window 30 s, transfer 10 s)
        Map<Long, Hold> rule = Map.of(5L, new Hold(new long[]{7}, 30 * S, 10 * S));
        Siding connection = new Siding(7, 0, 600 * S, stops(42, 20, 7, 130), 0, 0);
        Result heldRun = ScheduleSim.run(new Input(List.of(Depot.sliders(13, "a", new long[]{0}, DAY, List.of(a)),
                Depot.sliders(16, "c", new long[]{0}, DAY, List.of(connection))), 0, DAY, ScheduleSim.DEFAULT_CLEARANCE_MILLIS, rule, 120 * S));
        Visit kept = heldRun.byPlatform().get(5L).get(0);
        check("hold: leaves 10 s after the connection lands", kept.holdMillis() == 20 * S && kept.depart() == 140 * S, kept);
        check("hold: the wait reaches the next stop", heldRun.byPlatform().get(9L).get(0).lateMillis() == 20 * S, heldRun.byPlatform().get(9L));
        Siding far = new Siding(7, 0, 600 * S, stops(42, 20, 7, 160), 0, 0);
        Result free = ScheduleSim.run(new Input(List.of(Depot.sliders(13, "a", new long[]{0}, DAY, List.of(a)),
                Depot.sliders(16, "c", new long[]{0}, DAY, List.of(far))), 0, DAY, ScheduleSim.DEFAULT_CLEARANCE_MILLIS, rule, 120 * S));
        check("hold: a connection outside the window is not waited for", free.byPlatform().get(5L).get(0).holdMillis() == 0, free.byPlatform().get(5L));

        System.out.println(fails == 0 ? "ALL PASS" : fails + " FAILED");
        if (fails > 0) System.exit(1);
    }

    static long[] shift(long[] in, long by, long period) {
        long[] out = Arrays.stream(in).map(t -> (t + by) % period).toArray();
        Arrays.sort(out);
        return out;
    }
    static long[] merge(long[] a, long[] b) {
        long[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        Arrays.sort(out);
        return out;
    }
    static long min(long[] v) { return Arrays.stream(v).min().orElse(-1); }
    static long max(long[] v) { return Arrays.stream(v).max().orElse(-1); }
}
