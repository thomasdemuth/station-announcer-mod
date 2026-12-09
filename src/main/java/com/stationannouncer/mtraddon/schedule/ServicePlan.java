package com.stationannouncer.mtraddon.schedule;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A line's service plan (SCHEDULING_PLAN.md §1), pure Java: the line's depots as
 * <b>variants</b> (Full, Short, Express, Yard B …), a <b>timing point</b> — a platform on
 * the shared section where the spacing is defined — and <b>periods</b> of the real day,
 * each with a headway and a repeating pattern of variants ("Full Full Short").
 *
 * <p>{@link #departures} turns that into what MTR itself runs: one real-time departure list
 * (milliseconds of the real day) per depot. A trip's siding departure is its slot at the
 * timing point minus the variant's running time to it, so trains are evenly spaced where
 * the lines share track, not merely leaving their yards evenly.</p>
 */
public final class ServicePlan {
    public static final long REAL_DAY = 86_400_000L;

    private ServicePlan() {
    }

    /**
     * @param key          the name used in patterns
     * @param offsetMillis siding departure → departure from the timing point
     */
    public record Variant(String key, long depotId, long offsetMillis) {
    }

    /**
     * @param startMillis   start within the real day
     * @param endMillis     end (exclusive); {@code <= start} = runs past midnight to it
     * @param headwayMillis spacing of slots at the timing point
     * @param pattern       variant keys, repeated slot by slot; "-" leaves a slot empty
     */
    public record Period(long startMillis, long endMillis, long headwayMillis, List<String> pattern) {
        public static Period allDay(long headwayMillis, String... pattern) {
            return new Period(0, REAL_DAY, headwayMillis, List.of(pattern));
        }
    }

    /** Sorted real-time departures (ms of the real day) per depot id. */
    public static Map<Long, long[]> departures(List<Variant> variants, List<Period> periods) {
        Map<String, Variant> byKey = new HashMap<>();
        Map<Long, List<Long>> out = new HashMap<>();
        for (Variant variant : variants) {
            byKey.put(variant.key(), variant);
            out.computeIfAbsent(variant.depotId(), id -> new ArrayList<>());
        }
        for (Period period : periods) {
            if (period.headwayMillis() <= 0 || period.pattern().isEmpty()) {
                continue;
            }
            long length = period.endMillis() > period.startMillis() ? period.endMillis() - period.startMillis()
                    : period.endMillis() + REAL_DAY - period.startMillis();
            int size = period.pattern().size();
            long slots = slots(period);
            for (long slot = 0; slot < slots; slot++) {
                // Whole-day periods spread their slots exactly over the day (see slots()).
                long at = length == REAL_DAY ? Math.round((double) slot * REAL_DAY / slots) : slot * period.headwayMillis();
                Variant variant = byKey.get(period.pattern().get((int) (slot % size)));
                if (variant != null) {
                    out.get(variant.depotId()).add(Math.floorMod(period.startMillis() + at - variant.offsetMillis(), REAL_DAY));
                }
            }
        }
        Map<Long, long[]> result = new HashMap<>();
        out.forEach((depot, list) -> {
            long[] values = list.stream().mapToLong(Long::longValue).distinct().toArray();
            Arrays.sort(values);
            result.put(depot, values);
        });
        return result;
    }

    /**
     * How many slots a period holds. MTR repeats a real-time list every real day and each
     * day decides afresh which train takes which departure, so a whole-day period must
     * repeat exactly: it holds a whole number of patterns, spread evenly — the headway
     * that runs is the asked one or slightly longer (125 s with a 12-slot pattern runs as
     * 126.3 s), never shorter. A shorter period runs the asked headway and leaves out a
     * last slot closer than one headway to its end.
     */
    public static long slots(Period period) {
        long length = period.endMillis() > period.startMillis() ? period.endMillis() - period.startMillis()
                : period.endMillis() + REAL_DAY - period.startMillis();
        if (period.headwayMillis() <= 0 || period.pattern().isEmpty()) {
            return 0;
        }
        if (length == REAL_DAY) {
            long cycle = period.headwayMillis() * period.pattern().size();
            return Math.max(1, REAL_DAY / cycle) * period.pattern().size();
        }
        return length / period.headwayMillis();
    }

    /** The headway a period really runs, in milliseconds (see {@link #slots}). */
    public static double runningHeadway(Period period) {
        long length = period.endMillis() > period.startMillis() ? period.endMillis() - period.startMillis()
                : period.endMillis() + REAL_DAY - period.startMillis();
        long slots = slots(period);
        return length == REAL_DAY && slots > 0 ? (double) REAL_DAY / slots : period.headwayMillis();
    }

    /**
     * Running time from the siding departure to leaving {@code platformId}: the median over
     * the depot's sidings of the first call there; -1 when its trains never call there.
     */
    public static long offsetTo(List<ScheduleSim.Siding> sidings, long platformId) {
        List<Long> values = new ArrayList<>();
        for (ScheduleSim.Siding siding : sidings) {
            for (ScheduleSim.Stop stop : siding.stops()) {
                if (stop.platformId() == platformId) {
                    values.add(stop.depart());
                    break;
                }
            }
        }
        if (values.isEmpty()) {
            return -1;
        }
        values.sort(Long::compare);
        return values.get(values.size() / 2);
    }

    /** A pattern that spreads {@code counts[i]} slots of each variant as evenly as it can (7 A + 5 B → A B A B A A B …). */
    public static List<String> spread(String[] keys, int[] counts) {
        int total = Arrays.stream(counts).sum();
        double[] credit = new double[keys.length];
        List<String> pattern = new ArrayList<>();
        for (int slot = 0; slot < total; slot++) {
            int best = 0;
            for (int i = 0; i < keys.length; i++) {
                credit[i] += (double) counts[i] / total;
                if (credit[i] > credit[best] + 1e-9) {
                    best = i;
                }
            }
            credit[best] -= 1;
            pattern.add(keys[best]);
        }
        return pattern;
    }

    // ------------------------------------------------------------------ a stored plan

    /** {@link Variant#offsetMillis} of a variant whose running time is read off the sidings at Apply. */
    public static final long AUTO_OFFSET = -1;

    /**
     * One line's plan as it is stored and sent.
     *
     * @param line             the line's name (before MTR's {@code ||}) — the plan's key
     * @param timingPlatformId the platform where the spacing is defined
     */
    public record Plan(String line, long timingPlatformId, List<Variant> variants, List<Period> periods) {
        public JsonObject toJson() {
            JsonObject root = new JsonObject();
            root.addProperty("line", line);
            root.addProperty("timingPlatform", Long.toString(timingPlatformId));
            JsonArray variantsJson = new JsonArray();
            for (Variant variant : variants) {
                JsonObject json = new JsonObject();
                json.addProperty("key", variant.key());
                json.addProperty("depot", Long.toString(variant.depotId()));
                json.addProperty("offsetMillis", variant.offsetMillis());
                variantsJson.add(json);
            }
            root.add("variants", variantsJson);
            JsonArray periodsJson = new JsonArray();
            for (Period period : periods) {
                JsonObject json = new JsonObject();
                json.addProperty("start", period.startMillis());
                json.addProperty("end", period.endMillis());
                json.addProperty("headway", period.headwayMillis());
                json.addProperty("pattern", String.join(" ", period.pattern()));
                periodsJson.add(json);
            }
            root.add("periods", periodsJson);
            return root;
        }

        public static Plan fromJson(JsonObject root) {
            List<Variant> variants = new ArrayList<>();
            for (JsonElement element : root.getAsJsonArray("variants")) {
                JsonObject json = element.getAsJsonObject();
                variants.add(new Variant(json.get("key").getAsString(), Long.parseLong(json.get("depot").getAsString()),
                        json.has("offsetMillis") ? json.get("offsetMillis").getAsLong() : AUTO_OFFSET));
            }
            List<Period> periods = new ArrayList<>();
            for (JsonElement element : root.getAsJsonArray("periods")) {
                JsonObject json = element.getAsJsonObject();
                periods.add(new Period(json.get("start").getAsLong(), json.get("end").getAsLong(), json.get("headway").getAsLong(),
                        pattern(json.get("pattern").getAsString())));
            }
            return new Plan(root.get("line").getAsString(), Long.parseLong(root.get("timingPlatform").getAsString()), variants, periods);
        }
    }

    /** "Full Full Short" → its keys. */
    public static List<String> pattern(String text) {
        List<String> out = new ArrayList<>();
        for (String part : text.trim().split("[\\s,]+")) {
            if (!part.isEmpty()) {
                out.add(part);
            }
        }
        return out;
    }

    /**
     * What a plan would do, replayed before anything is written.
     *
     * @param variants   the plan's variants with their running times filled in
     * @param lists      the real-time departure list per depot
     * @param minGap     shortest / longest spacing at the timing point in the replayed window (ms; 0 = no trains)
     * @param problems   plain sentences; empty = the plan runs as written
     */
    public record Check(List<Variant> variants, Map<Long, long[]> lists, int trips, int dropped, int waits, long waitMillis,
                        long minGap, long maxGap, List<String> problems, Map<Long, long[]> gaps, Map<Long, long[]> holds) {
        /**
         * @param gaps  platform id → {shortest, longest} spacing of the plan's trains there in the replayed window (ms)
         * @param holds platform id → {times a hold rule kept one of the plan's trains, total ms, longest ms}; not a
         *              problem (the rule is wanted), but it is why spacing after that platform is uneven
         */
        public Check {
        }

        public boolean clean() {
            return problems.isEmpty();
        }
    }

    /** Without hold rules: {@link #evaluate(Plan, Map, Map, long)}. */
    public static Check evaluate(Plan plan, Map<Long, ScheduleSim.Depot> depots) {
        return evaluate(plan, depots, Map.of(), ScheduleSim.DEFAULT_MAX_HOLD_MILLIS);
    }

    /**
     * Fill in the running times, build the lists and replay them on {@code depots} (the
     * railway as it is now, by depot id). One all-day period is replayed for the four hours
     * around midnight (where the list repeats); several periods for the whole day and past midnight.
     *
     * <p>The replay is not the plan's depots alone: every other depot whose trains use one of
     * the plan's platforms (they queue for it) or a platform one of the plan's hold rules
     * watches (the plan's trains wait for them) runs along, on its timetable of today.</p>
     */
    public static Check evaluate(Plan plan, Map<Long, ScheduleSim.Depot> depots, Map<Long, ScheduleSim.Hold> holds, long maxHoldMillis) {
        List<String> problems = new ArrayList<>();
        List<Variant> variants = new ArrayList<>();
        for (Variant variant : plan.variants()) {
            ScheduleSim.Depot depot = depots.get(variant.depotId());
            if (depot == null) {
                problems.add("Variant " + variant.key() + ": its depot no longer exists.");
                continue;
            }
            long offset = variant.offsetMillis() >= 0 ? variant.offsetMillis() : offsetTo(depot.sidings(), plan.timingPlatformId());
            if (offset < 0) {
                problems.add("Variant " + variant.key() + " (" + depot.name() + ") never calls at the timing point.");
                continue;
            }
            variants.add(new Variant(variant.key(), variant.depotId(), offset));
        }
        for (Period period : plan.periods()) {
            for (String key : period.pattern()) {
                if (!key.equals("-") && variants.stream().noneMatch(v -> v.key().equals(key))) {
                    problems.add("The pattern names \"" + key + "\", which is not a variant of this plan.");
                }
            }
        }
        Map<Long, long[]> lists = departures(variants, plan.periods());
        if (!problems.isEmpty() || variants.isEmpty()) {
            return new Check(variants, lists, 0, 0, 0, 0, 0, 0, problems, Map.of(), Map.of());
        }
        List<ScheduleSim.Depot> replay = new ArrayList<>();
        Map<Long, String> names = new LinkedHashMap<>();
        for (Variant variant : variants) {
            if (names.containsKey(variant.depotId())) {
                continue;
            }
            ScheduleSim.Depot now = depots.get(variant.depotId());
            names.put(now.id(), now.name());
            replay.add(ScheduleSim.Depot.realTime(now.id(), now.name(), lists.get(now.id()), now.sidings()));
        }
        // Everyone else who shares a platform with the plan, or whom the plan's trains wait for.
        java.util.Set<Long> shared = new java.util.HashSet<>();
        for (ScheduleSim.Depot depot : replay) {
            for (ScheduleSim.Siding siding : depot.sidings()) {
                for (ScheduleSim.Stop stop : siding.stops()) {
                    shared.add(stop.platformId());
                }
            }
        }
        Map<Long, ScheduleSim.Hold> rules = new HashMap<>();
        for (long platformId : List.copyOf(shared)) {
            ScheduleSim.Hold hold = holds.get(platformId);
            if (hold != null) {
                rules.put(platformId, hold);
                for (long watched : hold.watched()) {
                    shared.add(watched);
                }
            }
        }
        for (ScheduleSim.Depot depot : depots.values()) {
            if (names.containsKey(depot.id()) || depot.departures().length == 0) {
                continue;
            }
            boolean touches = false;
            for (ScheduleSim.Siding siding : depot.sidings()) {
                for (ScheduleSim.Stop stop : siding.stops()) {
                    touches |= shared.contains(stop.platformId());
                }
            }
            if (touches) {
                replay.add(depot);
            }
        }
        // Always across midnight, where the list repeats and the pattern starts over.
        boolean allDay = plan.periods().size() == 1;
        long from = allDay ? REAL_DAY - 2 * 3_600_000L : 2 * 3_600_000L;
        long until = REAL_DAY + 2 * 3_600_000L;
        ScheduleSim.Result result = ScheduleSim.run(new ScheduleSim.Input(replay, from, until,
                ScheduleSim.DEFAULT_CLEARANCE_MILLIS, rules, maxHoldMillis));
        // Only the plan's own trains are judged; the others are scenery.
        Map<String, Integer> drops = new LinkedHashMap<>();
        int droppedTrips = 0;
        for (ScheduleSim.Dropped drop : result.dropped()) {
            if (names.containsKey(drop.depotId())) {
                drops.merge(names.get(drop.depotId()) + ": " + drop.reason(), 1, Integer::sum);
                droppedTrips++;
            }
        }
        drops.forEach((what, count) -> problems.add(count + " trips would not run (" + what + ")."));
        int waits = 0;
        long waitMillis = 0;
        int trips = 0;
        Map<Long, long[]> gaps = new HashMap<>();
        Map<Long, long[]> held = new HashMap<>();
        for (Map.Entry<Long, List<ScheduleSim.Visit>> entry : result.byPlatform().entrySet()) {
            long last = Long.MIN_VALUE;
            long low = 0;
            long high = 0;
            for (ScheduleSim.Visit visit : entry.getValue()) { // sorted by departure
                if (!names.containsKey(visit.depotId())) {
                    continue;
                }
                if (visit.waitMillis() > 0) {
                    waits++;
                    waitMillis += visit.waitMillis();
                }
                if (visit.holdMillis() > 0) {
                    long[] sum = held.computeIfAbsent(entry.getKey(), id -> new long[3]);
                    sum[0]++;
                    sum[1] += visit.holdMillis();
                    sum[2] = Math.max(sum[2], visit.holdMillis());
                }
                if (last != Long.MIN_VALUE) {
                    long gap = visit.depart() - last;
                    low = low == 0 ? gap : Math.min(low, gap);
                    high = Math.max(high, gap);
                }
                last = visit.depart();
            }
            if (high > 0) {
                gaps.put(entry.getKey(), new long[]{low, high});
            }
        }
        for (long[] list : lists.values()) {
            for (long departure : list) {
                // the measured window on the list's clock (it repeats every real day)
                for (long day = 0; day <= REAL_DAY; day += REAL_DAY) {
                    trips += departure + day >= from && departure + day < until ? 1 : 0;
                }
            }
        }
        trips -= droppedTrips;
        if (waits > 0) {
            problems.add("Trains would queue outside a platform " + waits + " times (" + waitMillis / 1000 + " s in all).");
        }
        long[] timing = gaps.getOrDefault(plan.timingPlatformId(), new long[2]);
        return new Check(variants, lists, trips, droppedTrips, waits, waitMillis, timing[0], timing[1], problems, gaps, held);
    }
}
