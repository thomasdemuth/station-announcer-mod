package com.stationannouncer.mtraddon.schedule;

import com.stationannouncer.mtraddon.interline.InterlineModel;
import com.stationannouncer.mtraddon.interline.Timetable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.LongPredicate;

/**
 * Headless replay of a set of depots — pure Java, no MTR types, safe on any thread
 * (SCHEDULING_PLAN.md §2). It answers "what would really happen" for a timetable, which
 * the timetable arithmetic in {@link Timetable} cannot:
 *
 * <ul>
 *   <li><b>Siding acceptance</b>, replicated from MTR 4.0.1's departure writer: sidings are
 *       tried round-robin and a siding takes a departure only when one of its trains is
 *       timetabled to be home; a departure nobody takes never runs.</li>
 *   <li><b>Trains that are late home</b> miss the departure they were given.</li>
 *   <li><b>Platform occupancy</b>: a train that reaches a platform while another one is
 *       still there (or just left) waits outside, and that delay travels with it to every
 *       later stop — minus what MTR's own late-train dwell cut / speed-up recover.</li>
 *   <li><b>Hold rules</b> (the mod's own, {@code HoldRuleEngine}): a train ready to leave a
 *       ruled platform waits for one connecting arrival at a watched platform plus the
 *       transfer time. The watched trains have to be in the replay for that.</li>
 * </ul>
 *
 * <p>All times are real milliseconds. A siding's {@link Stop}s are millis after the siding
 * departure, exactly MTR's baked stop times (dwell included), so the replay of an
 * undisturbed train reproduces the PIDS timetable.</p>
 */
public final class ScheduleSim {
    /** Time after a departure before the next train can be at the platform. */
    public static final long DEFAULT_CLEARANCE_MILLIS = 8_000;

    private ScheduleSim() {
    }

    /** One timetabled stop of a siding's trains: millis after the siding departure. */
    public record Stop(long platformId, long routeId, long arrive, long depart) {
    }

    /**
     * One siding.
     *
     * @param trains        trains it holds; 0 = unlimited (MTR's "unlimited vehicles")
     * @param journeyMillis siding departure to being back in the siding
     * @param dwellCutPct   MTR's "delayed vehicle reduce dwell time" percentage
     * @param speedUpPct    MTR's "delayed vehicle speed increase" percentage
     */
    public record Siding(long id, int trains, long journeyMillis, Stop[] stops, int dwellCutPct, int speedUpPct) {
    }

    /**
     * One depot.
     *
     * @param departures   sorted departure instants in {@code [0, periodMillis)}
     * @param periodMillis what the list repeats on: the game day for slider depots,
     *                     86 400 000 for MTR real-time lists
     * @param repeatCycles how many periods MTR writes in one go (its {@code repeatDepartures}:
     *                     the longest journey in game days, rounded up; 1 for real-time
     *                     lists). MTR decides which siding takes what over exactly that
     *                     many periods, starting with every train home, and the result then
     *                     repeats — it never checks that a train is really back for the
     *                     next round, which is what {@link #TRAIN_LATE_HOME} catches.
     * @param sidings      in MTR's order (sorted)
     */
    public record Depot(long id, String name, long[] departures, long periodMillis, int repeatCycles, List<Siding> sidings) {
        /** Slider depot: cycles from the longest journey, as MTR does. */
        public static Depot sliders(long id, String name, long[] departures, long dayMillis, List<Siding> sidings) {
            long longest = 0;
            for (Siding siding : sidings) {
                longest = Math.max(longest, siding.journeyMillis());
            }
            return new Depot(id, name, departures, dayMillis, (int) Math.max(1, (longest + dayMillis - 1) / dayMillis), sidings);
        }

        /** MTR real-time list (milliseconds of the real day). */
        public static Depot realTime(long id, String name, long[] departures, List<Siding> sidings) {
            return new Depot(id, name, departures, 86_400_000L, 1, sidings);
        }
    }

    /**
     * A hold rule on a platform: a train ready to leave waits for the soonest arrival at a
     * {@code watched} platform within {@code windowMillis}, or one that landed less than
     * {@code transferMillis} ago, and leaves {@code transferMillis} after that arrival.
     */
    public record Hold(long[] watched, long windowMillis, long transferMillis) {
    }

    /** The mod's deadlock cap on one hold (config {@code holdRules.maxHoldSeconds}). */
    public static final long DEFAULT_MAX_HOLD_MILLIS = 120_000;

    /**
     * @param fromMillis    start of the measured window (give the replay a warm-up before it)
     * @param untilMillis   end of the measured window
     * @param holds         hold rules by ruled platform id
     * @param maxHoldMillis longest one hold may last, on top of its transfer time
     */
    public record Input(List<Depot> depots, long fromMillis, long untilMillis, long clearanceMillis,
                        Map<Long, Hold> holds, long maxHoldMillis) {
        public Input(List<Depot> depots, long fromMillis, long untilMillis) {
            this(depots, fromMillis, untilMillis, DEFAULT_CLEARANCE_MILLIS);
        }

        public Input(List<Depot> depots, long fromMillis, long untilMillis, long clearanceMillis) {
            this(depots, fromMillis, untilMillis, clearanceMillis, Map.of(), DEFAULT_MAX_HOLD_MILLIS);
        }
    }

    /**
     * One call at a platform. {@code waitMillis} = time spent queueing outside for it,
     * {@code holdMillis} = time a hold rule kept it there after its dwell.
     */
    public record Visit(long platformId, long routeId, long depotId, long sidingId, long arrive, long depart,
                        long waitMillis, long lateMillis, long holdMillis) {
    }

    /** A departure that does not run. */
    public record Dropped(long depotId, long sidingId, long departure, String reason) {
    }

    public static final String NO_TRAIN_TIMETABLED = "no train timetabled to be home";
    public static final String TRAIN_LATE_HOME = "train not back in time";

    /** Everything inside the measured window. */
    public record Result(long fromMillis, long untilMillis, Map<Long, List<Visit>> byPlatform, List<Dropped> dropped,
                         long totalWaitMillis, int waits, int trips) {
        /** Sorted departure instants at a platform; {@code routes} null = every route. */
        public long[] departuresAt(long platformId, LongPredicate routes) {
            List<Visit> visits = byPlatform.getOrDefault(platformId, List.of());
            return visits.stream().filter(v -> routes == null || routes.test(v.routeId()))
                    .mapToLong(Visit::depart).sorted().toArray();
        }

        /** Headway statistics of the departures at a platform over the measured window. */
        public InterlineModel.Stats headways(long platformId, LongPredicate routes) {
            long[] times = departuresAt(platformId, routes);
            for (int i = 0; i < times.length; i++) {
                times[i] -= fromMillis;
            }
            return Timetable.stats(times, untilMillis - fromMillis);
        }

        /** Gaps between consecutive departures at a platform (not wrapped). */
        public long[] gapsAt(long platformId, LongPredicate routes) {
            long[] times = departuresAt(platformId, routes);
            long[] gaps = new long[Math.max(0, times.length - 1)];
            for (int i = 0; i < gaps.length; i++) {
                gaps[i] = times[i + 1] - times[i];
            }
            return gaps;
        }
    }

    // ------------------------------------------------------------------ replay

    // At one instant: a train coming home first (it can take a departure at that very moment).
    private static final int HOME = 0;
    private static final int DISPATCH = 1;
    private static final int ARRIVE = 2;

    private static final class Trip {
        final Depot depot;
        final Siding siding;
        final long departure;
        int stop;
        int train = -1;
        long late;

        Trip(Depot depot, Siding siding, long departure) {
            this.depot = depot;
            this.siding = siding;
            this.departure = departure;
        }
    }

    private record Event(long time, long order, int type, Trip trip) {
    }

    public static Result run(Input input) {
        if (input.holds().isEmpty()) {
            return replay(input, Map.of(), null);
        }
        // A hold looks at arrivals that have not happened yet. First pass without holds for
        // those arrival times, then again with them until the watched trains stop moving
        // (they can be held themselves).
        Map<Long, long[]> known = new HashMap<>();
        for (Hold hold : input.holds().values()) {
            for (long watched : hold.watched()) {
                known.put(watched, new long[0]);
            }
        }
        Input plain = new Input(input.depots(), input.fromMillis(), input.untilMillis(), input.clearanceMillis());
        replay(plain, Map.of(), known);
        Result result = null;
        for (int pass = 0; pass < 4; pass++) {
            Map<Long, long[]> next = new HashMap<>(known);
            result = replay(input, known, next);
            boolean same = true;
            for (Map.Entry<Long, long[]> entry : next.entrySet()) {
                same &= Arrays.equals(entry.getValue(), known.get(entry.getKey()));
            }
            known = next;
            if (same) {
                break;
            }
        }
        return result;
    }

    /**
     * One pass.
     *
     * @param known    arrival instants (sorted) at watched platforms, from the pass before
     * @param arrivals when not null: its keys' arrival instants of this pass are written into it
     */
    private static Result replay(Input input, Map<Long, long[]> known, Map<Long, long[]> arrivals) {
        Map<Long, List<Long>> seen = new HashMap<>();
        if (arrivals != null) {
            for (long platformId : arrivals.keySet()) {
                seen.put(platformId, new ArrayList<>());
            }
        }
        long from = input.fromMillis();
        long until = input.untilMillis();
        PriorityQueue<Event> queue = new PriorityQueue<>(
                Comparator.comparingLong(Event::time).thenComparingInt(Event::type).thenComparingLong(Event::order));
        List<Dropped> dropped = new ArrayList<>();
        long[] order = {0};

        for (Depot depot : input.depots()) {
            for (Accepted accepted : assign(depot, until, dropped, from)) {
                queue.add(new Event(accepted.departure, order[0]++, DISPATCH, new Trip(depot, accepted.siding, accepted.departure)));
            }
        }

        Map<Long, long[]> home = new HashMap<>(); // siding id -> when each train is next in the siding
        Map<Long, Long> freeAt = new HashMap<>(); // platform id -> when the next train can be there
        Map<Long, List<Visit>> byPlatform = new HashMap<>();
        long totalWait = 0;
        int waits = 0;
        int trips = 0;

        while (!queue.isEmpty()) {
            Event event = queue.poll();
            Trip trip = event.trip();
            Siding siding = trip.siding;
            if (event.type() == HOME) {
                home.get(siding.id())[trip.train] = event.time();
                continue;
            }
            if (event.type() == DISPATCH) {
                if (siding.trains() > 0) {
                    long[] trains = home.computeIfAbsent(siding.id(), id -> new long[siding.trains()]);
                    for (int i = 0; i < trains.length; i++) {
                        if (trains[i] <= trip.departure) {
                            trip.train = i;
                            break;
                        }
                    }
                    if (trip.train < 0) {
                        if (trip.departure >= from && trip.departure < until) {
                            dropped.add(new Dropped(trip.depot.id(), siding.id(), trip.departure, TRAIN_LATE_HOME));
                        }
                        continue;
                    }
                    trains[trip.train] = Long.MAX_VALUE; // out on the line
                }
                if (trip.departure >= from && trip.departure < until) {
                    trips++;
                }
                next(queue, order, trip);
                continue;
            }

            Stop stop = siding.stops()[trip.stop];
            long planned = trip.departure + stop.arrive() + trip.late;
            long arrive = Math.max(planned, freeAt.getOrDefault(stop.platformId(), Long.MIN_VALUE));
            long wait = arrive - planned;
            trip.late += wait;
            long dwell = Math.max(0, stop.depart() - stop.arrive());
            long cut = Math.min(trip.late, dwell * Math.max(0, siding.dwellCutPct()) / 100);
            trip.late -= cut;
            long ready = arrive + dwell - cut;
            long held = holdFor(input, known, stop.platformId(), ready);
            trip.late += held;
            long depart = ready + held;
            List<Long> log = seen.get(stop.platformId());
            if (log != null) {
                log.add(arrive);
            }
            freeAt.put(stop.platformId(), depart + input.clearanceMillis());
            if (depart >= from && depart < until) {
                byPlatform.computeIfAbsent(stop.platformId(), id -> new ArrayList<>()).add(new Visit(stop.platformId(),
                        stop.routeId(), trip.depot.id(), siding.id(), arrive, depart, wait, trip.late, held));
                if (wait > 0) {
                    totalWait += wait;
                    waits++;
                }
            }
            // A late train runs faster to the next stop (MTR's speed increase percentage).
            if (trip.late > 0 && siding.speedUpPct() > 0) {
                long nextArrive = trip.stop + 1 < siding.stops().length ? siding.stops()[trip.stop + 1].arrive() : siding.journeyMillis();
                long run = Math.max(0, nextArrive - stop.depart());
                trip.late -= Math.min(trip.late, run * siding.speedUpPct() / (100 + siding.speedUpPct()));
            }
            trip.stop++;
            next(queue, order, trip);
        }

        for (List<Visit> visits : byPlatform.values()) {
            visits.sort(Comparator.comparingLong(Visit::depart));
        }
        dropped.sort(Comparator.comparingLong(Dropped::departure));
        seen.forEach((platformId, times) -> arrivals.put(platformId, times.stream().mapToLong(Long::longValue).sorted().toArray()));
        return new Result(from, until, byPlatform, dropped, totalWait, waits, trips);
    }

    /** How long a hold rule keeps a train that is ready at {@code ready} (HoldRuleEngine's choice, made once). */
    private static long holdFor(Input input, Map<Long, long[]> known, long platformId, long ready) {
        Hold hold = input.holds().get(platformId);
        if (hold == null) {
            return 0;
        }
        long awaited = 0;
        for (long watched : hold.watched()) {
            long[] times = known.get(watched);
            if (times == null || times.length == 0) {
                continue;
            }
            int next = Arrays.binarySearch(times, ready + 1);
            next = next < 0 ? -next - 1 : next;
            if (next < times.length && times[next] - ready <= hold.windowMillis() && (awaited == 0 || times[next] < awaited)) {
                awaited = times[next];
            }
            if (awaited == 0 && hold.transferMillis() > 0 && next > 0 && ready - times[next - 1] < hold.transferMillis()) {
                awaited = times[next - 1];
            }
        }
        if (awaited == 0) {
            return 0;
        }
        return Math.max(0, Math.min(awaited, ready + input.maxHoldMillis()) + hold.transferMillis() - ready);
    }

    /** Queue the trip's next stop, or bring its train home. */
    private static void next(PriorityQueue<Event> queue, long[] order, Trip trip) {
        Siding siding = trip.siding;
        if (trip.stop < siding.stops().length) {
            queue.add(new Event(trip.departure + siding.stops()[trip.stop].arrive() + trip.late, order[0]++, ARRIVE, trip));
        } else if (trip.train >= 0) {
            queue.add(new Event(trip.departure + siding.journeyMillis() + trip.late, order[0]++, HOME, trip));
        }
    }

    private record Accepted(Siding siding, long departure) {
    }

    /**
     * MTR's departure writer: departures in order, sidings tried round-robin from the one
     * after the last that accepted, a siding accepting when a train is timetabled home
     * ({@code departure >= previous + journey}).
     */
    private static List<Accepted> assign(Depot depot, long until, List<Dropped> dropped, long from) {
        List<Accepted> out = new ArrayList<>();
        List<Siding> sidings = depot.sidings();
        if (sidings.isEmpty() || depot.departures().length == 0 || depot.periodMillis() <= 0) {
            return out;
        }
        if (sidings.stream().allMatch(siding -> siding.trains() < 0)) {
            return out; // driven by hand only: nothing is timetabled, so nothing is dropped either
        }
        long[] departures = depot.departures().clone();
        Arrays.sort(departures);
        int cycles = Math.max(1, depot.repeatCycles());
        long repeat = depot.periodMillis() * cycles;
        // One round of MTR's writer: every train home at the start.
        long[][] returns = new long[sidings.size()][];
        for (int i = 0; i < returns.length; i++) {
            returns[i] = new long[Math.max(0, sidings.get(i).trains())];
        }
        List<long[]> round = new ArrayList<>(); // {offset in the round, siding index or -1}
        int sidingIndex = 0;
        for (int cycle = 0; cycle < cycles; cycle++) {
            for (long phase : departures) {
                long departure = phase + depot.periodMillis() * cycle;
                int taker = -1;
                for (int j = 0; j < sidings.size() && taker < 0; j++) {
                    int index = (sidingIndex + j) % sidings.size();
                    Siding siding = sidings.get(index);
                    if (siding.trains() < 0) {
                        continue; // manual siding
                    }
                    if (siding.trains() == 0) {
                        taker = index;
                    } else {
                        for (int t = 0; t < returns[index].length; t++) {
                            if (departure >= returns[index][t]) {
                                returns[index][t] = departure + siding.journeyMillis();
                                taker = index;
                                break;
                            }
                        }
                    }
                }
                if (taker >= 0) {
                    sidingIndex++;
                }
                round.add(new long[]{departure, taker});
            }
        }
        for (long start = 0; start < until; start += repeat) {
            for (long[] entry : round) {
                long departure = start + entry[0];
                if (departure >= until) {
                    continue;
                }
                if (entry[1] >= 0) {
                    out.add(new Accepted(sidings.get((int) entry[1]), departure));
                } else if (departure >= from) {
                    dropped.add(new Dropped(depot.id(), 0, departure, NO_TRAIN_TIMETABLED));
                }
            }
        }
        return out;
    }
}
