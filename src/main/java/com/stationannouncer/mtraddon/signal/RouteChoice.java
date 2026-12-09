package com.stationannouncer.mtraddon.signal;

import com.stationannouncer.mixin.SavedRailPositionsAccessor;
import com.stationannouncer.mixin.SidingVehiclesAccessor;
import com.stationannouncer.mixin.VehicleSchemaAccessor;
import org.mtr.core.data.Data;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Station;
import org.mtr.core.data.TransportMode;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Angle;
import org.mtr.core.tool.Utilities;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Manual route choice: the driver of a manual train picks which way the next facing switch takes it.
 *
 * <p><b>How.</b> MTR 4.0.1 runs a train along a fixed baked path ({@code VehicleExtraData.path} /
 * {@code immutablePath}). A choice SPLICES that path: the segments before the switch stay (so
 * {@code railProgress} keeps its meaning), the chosen branch and a way back onto the scheduled path follow,
 * and the rest of the scheduled path comes after, its distances shifted. The way back is found with MTR's own
 * connection rule (a rail continues from a node when its start angle there is the angle the train leaves by
 * and its speed limit that way is above 0; sidings excluded). It rejoins the scheduled path either before the
 * next stop, or after it having run through ANOTHER platform of the same station: a platform change, the
 * stop (dwell, platform id, stop number) moves to that platform. The vehicle mixin then lets MTR work out the
 * next stopping point again ({@code Vehicle.setNextStoppingIndex}). Points ({@link PointsEngine}) and signals
 * simply see the new path.</p>
 *
 * <p><b>Back to normal.</b> Choosing the scheduled branch again puts the path back as it was. A looping
 * (repeating) path gets its original back when the train jumps back past the first splice, so a detour is
 * taken once, not every lap. If MTR gives the vehicle a new path (a new trip), the detour is forgotten.</p>
 *
 * <p><b>Not covered.</b> Departure boards and arrivals still expect the scheduled platform; a way back that
 * needs a reversal is not searched.</p>
 *
 * <p><b>Threads.</b> {@link #request} on the server thread; {@link #take} from the vehicle mixin and
 * {@link #probe} inside {@code simulator.run}, both on the simulator thread; replies go back through the
 * callback (which hops to the server thread itself).</p>
 */
public final class RouteChoice {
    /** Choose the next branch round at the next switch. */
    public static final int NEXT = -1;
    /** How far ahead the next facing switch may be. */
    private static final double LOOK_AHEAD = 1_500.0;
    /** Longest way back onto the scheduled path. */
    private static final double MAX_DETOUR = 4_000.0;
    private static final int MAX_EXPANSIONS = 8_000;
    private static final long REQUEST_TTL = 5_000;

    private record Request(int branch, boolean force, Consumer<String> reply, long at) {
    }

    /** The path as it was before a splice, and where the splice starts. */
    private record Snapshot(ObjectArrayList<PathData> path, double totalDistance, int repeat1, int repeat2,
                            int spliceIndex, Position node) {
    }

    /** Per vehicle: the path before its first splice (lap restore) and before its latest one (undo). Simulator thread. */
    private static final class Detour {
        Snapshot first;
        Snapshot last;
        int lastIndex;
        /** The path this vehicle was given last; anything else means MTR gave it a new one (forget the detour). */
        ObjectImmutableList<PathData> installed;
    }

    /** What the vehicle mixin writes back into the vehicle. */
    public record Splice(ObjectArrayList<PathData> path, ObjectImmutableList<PathData> immutable, double totalDistance,
                         int repeat1, int repeat2) {
        Splice(ObjectArrayList<PathData> path, double totalDistance, int repeat1, int repeat2) {
            this(path, new ObjectImmutableList<>(path), totalDistance, repeat1, repeat2);
        }
    }

    private record Outcome(Splice splice, String message, int kind) {
        static final int NO_SWITCH = 0;
        static final int TOO_CLOSE = 1;
        static final int NO_WAY = 2;
        static final int OK = 3;
        static final int OK_PLATFORM = 4;
        static final int OTHER = 5;
    }

    private static final Map<Long, Request> REQUESTS = new ConcurrentHashMap<>();
    private static final Map<Long, Detour> DETOURS = new ConcurrentHashMap<>();

    private RouteChoice() {
    }

    /** Server thread: the driver (or {@code /routechoice}) asks. {@code force} = also for automatic trains. */
    public static void request(long vehicleId, int branch, boolean force, Consumer<String> reply) {
        REQUESTS.put(vehicleId, new Request(branch, force, reply, System.currentTimeMillis()));
    }

    public static void clear() {
        REQUESTS.clear();
        DETOURS.clear();
    }

    /**
     * Simulator thread, HEAD of the vehicle's simulate call: a pending choice, or the lap restore. Returns what to
     * write back into the vehicle, or null for nothing.
     */
    public static Splice take(long id, VehicleExtraData extra, double railProgress, double speed, int index,
                              int repeat1, int repeat2, double totalDistance, Data data) {
        Detour detour = DETOURS.isEmpty() ? null : DETOURS.get(id);
        if (detour != null && detour.installed != extra.immutablePath) {
            DETOURS.remove(id); // a new trip (or another mod) replaced the path
            detour = null;
        }
        if (detour != null) {
            int last = detour.lastIndex;
            detour.lastIndex = index;
            if (index < detour.first.spliceIndex && last >= detour.first.spliceIndex) {
                // Jumped back round the loop: the original path again.
                DETOURS.remove(id);
                Snapshot first = detour.first;
                return new Splice(new ObjectArrayList<>(first.path), first.totalDistance, first.repeat1, first.repeat2);
            }
        }
        if (REQUESTS.isEmpty()) {
            return null;
        }
        Request request = REQUESTS.remove(id);
        if (request == null || !(data instanceof Simulator simulator)) {
            return null;
        }
        if (System.currentTimeMillis() - request.at > REQUEST_TTL) {
            return null;
        }
        if (!request.force && !extra.getIsCurrentlyManual()) {
            request.reply.accept("Route choice only works while driving in manual.");
            return null;
        }
        try {
            Outcome outcome = choose(id, extra, railProgress, speed, index, repeat1, repeat2, totalDistance, simulator,
                    request.branch, detour, false);
            request.reply.accept(outcome.message);
            Detour now = DETOURS.get(id);
            if (outcome.splice != null && now != null) {
                now.installed = outcome.splice.immutable();
            }
            return outcome.splice;
        } catch (RuntimeException e) {
            request.reply.accept("Route choice failed: " + e);
            return null;
        }
    }

    private static Outcome choose(long id, VehicleExtraData extra, double railProgress, double speed, int index,
                                  int repeat1, int repeat2, double totalDistance, Simulator simulator, int branch,
                                  Detour detour, boolean dryRun) {
        ObjectImmutableList<PathData> path = extra.immutablePath;
        double braking = speed * speed / (2 * Math.max(1.0e-7, extra.getDeceleration()));

        // 1. The next facing switch before the next stop.
        int j = -1;
        List<Rail> options = null;
        Angle angle = null;
        Position node = null;
        for (int k = Math.max(1, index + 1); k < path.size(); k++) {
            PathData before = path.get(k - 1);
            PathData at = path.get(k);
            if (k - 1 > index && before.getDwellTime() > 0) {
                break; // stops first: choose after it leaves
            }
            if (at.getStartDistance() - railProgress > LOOK_AHEAD) {
                break;
            }
            if (before.getRail() == at.getRail()) {
                break; // reverses there
            }
            Position entry = SignalEngine.entry(at);
            Angle leaving = at.getRail().getStartAngle(entry);
            List<Rail> exits = exits(simulator, entry, leaving, at.getRail().getTransportMode());
            if (exits.size() >= 2) {
                j = k;
                options = exits;
                angle = leaving;
                node = entry;
                break;
            }
        }
        if (j < 0) {
            return new Outcome(null, "No switch ahead before the next stop.", Outcome.NO_SWITCH);
        }
        double distance = path.get(j).getStartDistance() - railProgress;
        if (distance < braking + 5) {
            return new Outcome(null, String.format("Too close to the switch (%d m) to change it now.", Math.round(distance)),
                    Outcome.TOO_CLOSE);
        }
        order(options, node, angle);

        // The scheduled branch: from the snapshot when this switch was already changed.
        boolean changedHere = detour != null && detour.last != null && detour.last.node.equals(node)
                && detour.last.spliceIndex == j;
        Rail scheduled = changedHere ? detour.last.path.get(j).getRail() : path.get(j).getRail();
        int current = options.indexOf(path.get(j).getRail());
        int want = branch == NEXT ? (current + 1) % options.size() : branch;
        if (want < 0 || want >= options.size()) {
            return new Outcome(null, "That switch has " + options.size() + " ways (0.." + (options.size() - 1) + ").",
                    Outcome.OTHER);
        }
        Rail chosen = options.get(want);
        String label = label(options, want, node, angle);
        if (chosen == path.get(j).getRail()) {
            return new Outcome(null, String.format("Switch in %d m: %s (already set).", Math.round(distance), label),
                    Outcome.OTHER);
        }
        if (changedHere && chosen == scheduled) {
            // Back to the scheduled route: the path as it was.
            Snapshot last = detour.last;
            if (!dryRun) {
                if (detour.first == last) {
                    DETOURS.remove(id);
                } else {
                    detour.last = null;
                }
            }
            return new Outcome(new Splice(new ObjectArrayList<>(last.path), last.totalDistance, last.repeat1, last.repeat2),
                    String.format("Switch in %d m: %s, as scheduled.", Math.round(distance), label), Outcome.OK);
        }

        // 2. The way back onto the scheduled path (the base when this switch was already changed).
        List<PathData> base = changedHere ? detour.last.path : path;
        double baseTotal = changedHere ? detour.last.totalDistance : totalDistance;
        int baseRepeat1 = changedHere ? detour.last.repeat1 : repeat1;
        int baseRepeat2 = changedHere ? detour.last.repeat2 : repeat2;
        int stop = -1;
        for (int k = j; k < base.size(); k++) {
            if (base.get(k).getDwellTime() > 0) {
                stop = k;
                break;
            }
        }
        int limit = base.size() - 1;
        for (int k = stop + 1; stop >= 0 && k < base.size(); k++) {
            if (base.get(k).getDwellTime() > 0) {
                limit = k;
                break;
            }
        }
        // Goals: rejoin before the stop without serving another platform, or after it having served one.
        Map<Key, Integer> goals = new HashMap<>();
        for (int k = j + 1; k <= limit; k++) {
            PathData pathData = base.get(k);
            if (base.get(k - 1).getRail() == pathData.getRail()) {
                break; // a reversal: rejoin before it
            }
            Position entry = SignalEngine.entry(pathData);
            boolean served = stop >= 0 && k > stop;
            goals.putIfAbsent(new Key(entry, pathData.getRail().getStartAngle(entry), served), k);
        }
        Map<Rail, Platform> platforms = stop < 0 ? Map.of() : stationPlatforms(simulator, base.get(stop));
        Route route = search(simulator, node, angle, chosen, goals, platforms);
        if (route == null) {
            return new Outcome(null, String.format("Switch in %d m: %s has no way back to the route.",
                    Math.round(distance), label), Outcome.NO_WAY);
        }

        // An opposing train on (or bound for) the detour track: no route, as an interlocking would refuse it.
        String opposed = opposed(simulator, id, route);
        if (opposed != null) {
            return new Outcome(null, String.format("Switch in %d m: %s, the way back is blocked by %s.",
                    Math.round(distance), label, opposed), Outcome.NO_WAY);
        }

        // 3. Splice: base[0..j) + detour + base[k..] shifted.
        int k = route.goal;
        boolean platformChange = route.served >= 0;
        if (baseRepeat1 > j && baseRepeat1 < k) {
            return new Outcome(null, "That way back would cut the train's loop; not changed.", Outcome.OTHER);
        }
        double start = base.get(j).getStartDistance();
        int stopIndexBefore = base.get(j).getStopIndex();
        int stopIndexAfter = platformChange ? base.get(k).getStopIndex() : stopIndexBefore;
        ObjectArrayList<PathData> spliced = new ObjectArrayList<>(base.size() + route.rails.size());
        for (int i = 0; i < j; i++) {
            spliced.add(base.get(i));
        }
        double at = start;
        String platformName = "";
        for (int i = 0; i < route.rails.size(); i++) {
            Rail rail = route.rails.get(i);
            double length = rail.railMath.getLength();
            PathData raw;
            if (i == route.served) {
                PathData scheduledStop = base.get(stop);
                Platform platform = platforms.get(rail);
                platformName = platform.getName();
                raw = new PathData(rail, platform.getId(), scheduledStop.getDwellTime(), scheduledStop.getStopIndex(),
                        route.nodes.get(i), route.nodes.get(i + 1));
            } else {
                raw = new PathData(rail, 0, 0, platformChange && i > route.served ? stopIndexAfter : stopIndexBefore,
                        route.nodes.get(i), route.nodes.get(i + 1));
            }
            spliced.add(new PathData(raw, at, at + length));
            at += length;
        }
        double shift = at - base.get(k).getStartDistance();
        for (int i = k; i < base.size(); i++) {
            PathData pathData = base.get(i);
            spliced.add(Math.abs(shift) < 1.0e-9 ? pathData
                    : new PathData(pathData, pathData.getStartDistance() + shift, pathData.getEndDistance() + shift));
        }
        int indexShift = route.rails.size() - (k - j);
        int newRepeat1 = baseRepeat1 > j ? baseRepeat1 + indexShift : baseRepeat1;
        int newRepeat2 = baseRepeat2 > j ? baseRepeat2 + indexShift : baseRepeat2;
        String message = platformChange
                ? String.format("Switch in %d m: %s, platform change to %s, back on the route in %d m.",
                Math.round(distance), label, platformName.isEmpty() ? "another platform" : "platform " + firstLang(platformName),
                Math.round(at - railProgress))
                : String.format("Switch in %d m: %s, rejoins the route in %d m (%s%d m).",
                Math.round(distance), label, Math.round(at - railProgress), shift >= 0 ? "+" : "", Math.round(shift));
        if (dryRun) {
            return new Outcome(null, message, platformChange ? Outcome.OK_PLATFORM : Outcome.OK);
        }
        TransportMode mode = chosen.getTransportMode();
        PathData.writePathCache(spliced, simulator, mode);

        Snapshot snapshot = new Snapshot(new ObjectArrayList<>(base), baseTotal, baseRepeat1, baseRepeat2, j, node);
        if (detour == null) {
            detour = new Detour();
            detour.first = snapshot;
            detour.lastIndex = index;
            DETOURS.put(id, detour);
        } else if (detour.first == null) {
            detour.first = snapshot;
        }
        detour.last = snapshot;
        return new Outcome(new Splice(spliced, baseTotal + shift, newRepeat1, newRepeat2), message,
                platformChange ? Outcome.OK_PLATFORM : Outcome.OK);
    }

    /** How far along their paths other trains are checked for running the detour the other way. */
    private static final double OPPOSING_LOOK = 1_500.0;

    /**
     * Another train running over a detour rail AGAINST the detour (its entry node is the detour's exit node of that
     * rail), now or within {@link #OPPOSING_LOOK} metres of its path; or standing on a detour rail at all. Null = none.
     */
    private static String opposed(Simulator simulator, long id, Route route) {
        Map<Rail, Position> entries = new IdentityHashMap<>();
        for (int i = 0; i < route.rails.size(); i++) {
            entries.put(route.rails.get(i), route.nodes.get(i));
        }
        for (Siding siding : simulator.sidings) {
            for (Vehicle vehicle : ((SidingVehiclesAccessor) (Object) siding).stationAnnouncer$getVehicles()) {
                if (vehicle.getId() == id) {
                    continue;
                }
                ObjectImmutableList<PathData> path = vehicle.vehicleExtraData.immutablePath;
                if (path.isEmpty()) {
                    continue;
                }
                double progress = ((VehicleSchemaAccessor) (Object) vehicle).stationAnnouncer$getRailProgress();
                double tail = progress - vehicle.vehicleExtraData.getTotalVehicleLength();
                int index = Utilities.getIndexFromConditionalList(path, Math.max(0, tail));
                for (int i = Math.max(0, index); i < path.size(); i++) {
                    PathData pathData = path.get(i);
                    if (pathData.getStartDistance() - progress > OPPOSING_LOOK) {
                        break;
                    }
                    Position ours = entries.get(pathData.getRail());
                    if (ours == null) {
                        continue;
                    }
                    boolean against = !SignalEngine.entry(pathData).equals(ours);
                    boolean onIt = pathData.getStartDistance() <= progress;
                    if (against) {
                        return "a train coming the other way";
                    }
                    if (onIt && ((VehicleSchemaAccessor) (Object) vehicle).stationAnnouncer$getSpeed() <= 0
                            && pathData.getDwellTime() <= 0 && i + 1 < path.size()
                            && path.get(i + 1).getRail() == pathData.getRail()) {
                        return "a train turning back there";
                    }
                }
            }
        }
        return null;
    }

    private static String firstLang(String name) {
        int bar = name.indexOf('|');
        return bar < 0 ? name : name.substring(0, bar);
    }

    /** The OTHER platforms of the station the scheduled stop is at, by their rail. */
    private static Map<Rail, Platform> stationPlatforms(Simulator simulator, PathData scheduledStop) {
        Map<Rail, Platform> map = new IdentityHashMap<>();
        Platform scheduled = simulator.platformIdMap.get(scheduledStop.getSavedRailBaseId());
        Station station = scheduled == null ? null : scheduled.area;
        if (station == null) {
            return map;
        }
        for (Platform platform : simulator.platforms) {
            if (platform == scheduled || platform.area != station) {
                continue;
            }
            SavedRailPositionsAccessor ends = (SavedRailPositionsAccessor) (Object) platform;
            Object2ObjectOpenHashMap<Position, Rail> exits = simulator.positionsToRail.get(ends.stationAnnouncer$position1());
            Rail rail = exits == null ? null : exits.get(ends.stationAnnouncer$position2());
            if (rail != null) {
                map.put(rail, platform);
            }
        }
        return map;
    }

    /**
     * Debug ({@code /routechoice probe}): for every train, what each way at its next switch would do (nothing is
     * changed). Simulator thread.
     */
    public static void probe(Simulator simulator, Consumer<String> reply) {
        int[] counts = new int[6];
        List<String> examples = new ArrayList<>();
        int vehicles = 0;
        for (Siding siding : simulator.sidings) {
            for (Vehicle vehicle : ((SidingVehiclesAccessor) (Object) siding).stationAnnouncer$getVehicles()) {
                VehicleExtraData extra = vehicle.vehicleExtraData;
                ObjectImmutableList<PathData> path = extra.immutablePath;
                if (path.isEmpty()) {
                    continue;
                }
                vehicles++;
                VehicleSchemaAccessor schema = (VehicleSchemaAccessor) (Object) vehicle;
                double progress = schema.stationAnnouncer$getRailProgress();
                int index = Utilities.getIndexFromConditionalList(path, progress);
                for (int branch = 0; branch < PointsEngine.MAX_BRANCHES; branch++) {
                    Outcome outcome = choose(vehicle.getId(), extra, progress, schema.stationAnnouncer$getSpeed(), index,
                            0, 0, 0, simulator, branch, null, true);
                    if (outcome.kind == Outcome.OTHER && outcome.message.contains("already set")) {
                        continue;
                    }
                    if (outcome.kind == Outcome.OTHER && outcome.message.contains("ways (")) {
                        break;
                    }
                    counts[outcome.kind]++;
                    if ((outcome.kind == Outcome.OK || outcome.kind == Outcome.OK_PLATFORM) && examples.size() < 6) {
                        examples.add(Long.toHexString(vehicle.getId()) + " way " + branch + ": " + outcome.message);
                    }
                    if (outcome.kind < Outcome.NO_WAY) {
                        break; // no switch / too close: the same for every way
                    }
                }
            }
        }
        reply.accept(String.format("%d trains: no switch %d, too close %d, no way back %d, rejoin %d, platform change %d, other %d%s",
                vehicles, counts[0], counts[1], counts[2], counts[3], counts[4], counts[5],
                examples.isEmpty() ? "" : " || " + String.join(" || ", examples)));
    }

    /** Debug ({@code /routechoice where}): where a train is on its path and whether it runs a detour. Simulator thread. */
    public static void where(Simulator simulator, long id, Consumer<String> reply) {
        for (Siding siding : simulator.sidings) {
            for (Vehicle vehicle : ((SidingVehiclesAccessor) (Object) siding).stationAnnouncer$getVehicles()) {
                if (vehicle.getId() != id) {
                    continue;
                }
                ObjectImmutableList<PathData> path = vehicle.vehicleExtraData.immutablePath;
                VehicleSchemaAccessor schema = (VehicleSchemaAccessor) (Object) vehicle;
                double progress = schema.stationAnnouncer$getRailProgress();
                int index = Utilities.getIndexFromConditionalList(path, progress);
                Detour detour = DETOURS.get(id);
                String at = "";
                if (index >= 0 && index < path.size()) {
                    PathData pathData = path.get(index);
                    Position a = SignalEngine.entry(pathData);
                    Position b = SignalEngine.exit(pathData);
                    at = String.format(" on %d,%d,%d -> %d,%d,%d%s", a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ(),
                            pathData.getDwellTime() > 0 ? " (platform " + pathData.getSavedRailBaseId() + ")" : "");
                    int curve = CurveSpeed.limitKmh(pathData.getRail(), simulator,
                            CurveSpeed.Settings.of(com.stationannouncer.mtraddon.AddonServerConfig.get().curves));
                    at += ", rail " + pathData.getSpeedLimitKilometersPerHour() + " km/h"
                            + (curve > 0 ? ", curve " + curve + " km/h" : "");
                }
                long dwell = index >= 1 && index <= path.size() ? path.get(index - 1).getDwellTime() : 0;
                at += String.format(", dwell %d/%d s, deviation %d s%s%s", schema.stationAnnouncer$getElapsedDwellTime() / 1000,
                        dwell / 1000, ((com.stationannouncer.mixin.VehicleDeviationAccessor) (Object) vehicle).stationAnnouncer$getDeviation() / 1000,
                        PointsEngine.why(simulator.dimension, id), SignalEngine.why(simulator.dimension, id));
                reply.accept(String.format("%s index %d/%d at %.0f m, %.0f km/h%s, detour %s", Long.toHexString(id), index,
                        path.size(), progress, schema.stationAnnouncer$getSpeed() * 3_600_000 / 1000, at,
                        detour == null ? "none" : detour.installed == path ? "running (from index " + detour.first.spliceIndex + ")"
                                : "stale"));
                return;
            }
        }
        reply.accept(Long.toHexString(id) + " not found");
    }

    /** Rails that continue from {@code node} leaving at {@code angle} (MTR's own connection rule). */
    private static List<Rail> exits(Simulator simulator, Position node, Angle angle, TransportMode mode) {
        List<Rail> list = new ArrayList<>(3);
        Object2ObjectOpenHashMap<Position, Rail> map = simulator.positionsToRail.get(node);
        if (map == null) {
            return list;
        }
        for (Rail rail : map.values()) {
            if (rail.getStartAngle(node) == angle && rail.getSpeedLimitMetersPerMillisecond(node) > 0
                    && rail.getTransportMode() == mode && !rail.isSiding()) {
                list.add(rail);
            }
        }
        return list;
    }

    /** Straightest first, then left to right. */
    private static void order(List<Rail> options, Position node, Angle angle) {
        double[] heading = heading(angle);
        options.sort((a, b) -> Double.compare(turn(b, node, heading), turn(a, node, heading)));
        Rail straight = null;
        double best = -Double.MAX_VALUE;
        for (Rail rail : options) {
            double score = local(rail, node, heading)[0] - Math.abs(turn(rail, node, heading));
            if (score > best) {
                best = score;
                straight = rail;
            }
        }
        options.remove(straight);
        options.add(0, straight);
    }

    private static String label(List<Rail> options, int index, Position node, Angle angle) {
        if (index == 0) {
            return "normal (straight)";
        }
        return turn(options.get(index), node, heading(angle)) > 0 ? "diverging left" : "diverging right";
    }

    private static double[] heading(Angle angle) {
        return new double[]{angle.cos, angle.sin};
    }

    /** Where the rail is 6 m from the node, as (along the heading, to the right of it). */
    private static double[] local(Rail rail, Position node, double[] heading) {
        Vector at = SignalEngine.point(rail, node, 0);
        Vector out = SignalEngine.point(rail, node, Math.min(6, rail.railMath.getLength()));
        double dx = out.x - at.x;
        double dz = out.z - at.z;
        return new double[]{dx * heading[0] + dz * heading[1], dz * heading[0] - dx * heading[1]};
    }

    /** Left of the heading = positive (Minecraft: +x east, +z south; left of east is north). */
    private static double turn(Rail rail, Position node, double[] heading) {
        return -local(rail, node, heading)[1];
    }

    /** A search state: at a node, leaving at an angle, having (or not) run through another platform of the station. */
    private record Key(Position node, Angle angle, boolean served) {
    }

    private static final class Route {
        final List<Rail> rails = new ArrayList<>();
        final List<Position> nodes = new ArrayList<>();
        int goal;
        /** Index in {@link #rails} of the platform that takes over the stop, -1 = none. */
        int served = -1;
    }

    private record Step(Key key, double cost) {
    }

    /** Shortest way from the switch along {@code first} to any goal (node + leaving angle on the scheduled path). */
    private static Route search(Simulator simulator, Position switchNode, Angle switchAngle, Rail first,
                                Map<Key, Integer> goals, Map<Rail, Platform> platforms) {
        if (goals.isEmpty()) {
            return null;
        }
        Map<Key, Double> cost = new HashMap<>();
        Map<Key, Key> from = new HashMap<>();
        Map<Key, Rail> via = new HashMap<>();
        PriorityQueue<Step> queue = new PriorityQueue<>((a, b) -> Double.compare(a.cost, b.cost));
        Position firstEnd = otherEnd(simulator, switchNode, first);
        if (firstEnd == null) {
            return null;
        }
        Key origin = new Key(switchNode, switchAngle, false);
        Key start = new Key(firstEnd, first.getStartAngle(firstEnd).getOpposite(), platforms.containsKey(first));
        cost.put(start, first.railMath.getLength());
        from.put(start, origin);
        via.put(start, first);
        queue.add(new Step(start, first.railMath.getLength()));
        int expansions = 0;
        while (!queue.isEmpty() && expansions++ < MAX_EXPANSIONS) {
            Step step = queue.poll();
            if (step.cost > cost.getOrDefault(step.key, Double.MAX_VALUE) + 1.0e-9) {
                continue;
            }
            Integer goal = goals.get(step.key);
            if (goal != null) {
                return route(step.key, origin, from, via, goal);
            }
            if (step.cost > MAX_DETOUR) {
                continue;
            }
            Object2ObjectOpenHashMap<Position, Rail> map = simulator.positionsToRail.get(step.key.node);
            if (map == null) {
                continue;
            }
            for (Map.Entry<Position, Rail> exit : map.entrySet()) {
                Rail rail = exit.getValue();
                if (rail.getStartAngle(step.key.node) != step.key.angle || rail.getSpeedLimitMetersPerMillisecond(step.key.node) <= 0
                        || rail.isSiding() || rail.getTransportMode() != first.getTransportMode()) {
                    continue;
                }
                boolean platform = platforms.containsKey(rail);
                if (platform && step.key.served) {
                    continue; // never two platforms of the stop's station
                }
                Position end = exit.getKey();
                Key next = new Key(end, rail.getStartAngle(end).getOpposite(), step.key.served || platform);
                double total = step.cost + rail.railMath.getLength();
                if (total < cost.getOrDefault(next, Double.MAX_VALUE)) {
                    cost.put(next, total);
                    from.put(next, step.key);
                    via.put(next, rail);
                    queue.add(new Step(next, total));
                }
            }
        }
        return null;
    }

    private static Route route(Key goalKey, Key origin, Map<Key, Key> from, Map<Key, Rail> via, int goal) {
        Route route = new Route();
        route.goal = goal;
        List<Rail> rails = new ArrayList<>();
        List<Position> nodes = new ArrayList<>();
        List<Boolean> servedAt = new ArrayList<>();
        Key at = goalKey;
        nodes.add(at.node);
        while (!at.equals(origin)) {
            Key previous = from.get(at);
            rails.add(via.get(at));
            servedAt.add(at.served && !previous.served);
            at = previous;
            nodes.add(at.node);
        }
        for (int i = rails.size() - 1; i >= 0; i--) {
            if (servedAt.get(i)) {
                route.served = route.rails.size();
            }
            route.rails.add(rails.get(i));
        }
        for (int i = nodes.size() - 1; i >= 0; i--) {
            route.nodes.add(nodes.get(i));
        }
        return route;
    }

    private static Position otherEnd(Simulator simulator, Position node, Rail rail) {
        Object2ObjectOpenHashMap<Position, Rail> map = simulator.positionsToRail.get(node);
        if (map == null) {
            return null;
        }
        for (Map.Entry<Position, Rail> exit : map.entrySet()) {
            if (exit.getValue() == rail) {
                return exit.getKey();
            }
        }
        return null;
    }
}
