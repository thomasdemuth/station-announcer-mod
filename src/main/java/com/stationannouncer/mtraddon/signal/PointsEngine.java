package com.stationannouncer.mtraddon.signal;

import com.stationannouncer.mtraddon.AddonServerConfig;
import org.mtr.core.data.Data;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Points (switches): a rail node where two or three rails leave the same way.
 *
 * <p><b>What they do.</b> Points have a position (branch 0 = the straightest,
 * "normal") and take {@code points.throwSeconds} to move to another. A train
 * asks for the branch its path uses when it comes within braking distance plus
 * the throw time; the points are then LOCKED for it until its tail is clear.
 * While the points are moving, or held by another train, MTR is told the track
 * is blocked just short of the node ({@code VehiclePointsMixin}), so the train
 * brakes and waits like at a red signal. Trailing moves need the points set
 * too. A point machine block can ask for a position by hand or redstone; that
 * is carried out as soon as no train holds the points.</p>
 *
 * <p><b>Clock.</b> The SIMULATOR clock, so the Instant Deploy replay throws
 * points at replay speed; anything stamped more than a throw ahead of the clock
 * (deploy debris after the rewind) counts as finished / gone.</p>
 *
 * <p><b>Threads.</b> Block entities (server thread) call {@link #touch},
 * {@link #remove}, {@link #request} and read {@link Machine#result} and
 * {@link #views}. Everything else is the simulator thread.</p>
 */
public final class PointsEngine {
    public static final int MAX_BRANCHES = 3;
    /** Sample points per branch sent to clients, {@link #BLADE} metres of it. */
    public static final int SAMPLES = 5;
    public static final double BLADE = 7.5;
    public static final int MAX_THROW_SECONDS = 30;
    /** A dwelling train asks for its route this long before its dwell runs out. */
    public static final long EARLY_MILLIS = 12_000;

    /** "No vehicle" (vehicle ids are random longs, negative ones included). */
    private static final long NONE = 0L;
    private static final double BIND_RADIUS = 8.0;
    private static final long HOLDER_STALE = 2_500;
    /** Longest a train waits for points that MTR itself would let it pass, then how long it ignores points. */
    private static final long WAIT_MAX = 20_000;
    private static final long BYPASS = 15_000;
    private static volatile long forcedThrough;
    private static final long HOLD_MAX = 90_000;
    private static final long FUTURE_SLACK = 2_000;
    private static final long STALE_MACHINE_MILLIS = 5_000;
    private static final int REBUILD_EVERY = 80;

    /** What a point machine block asks for; immutable. {@code priority}: the branch whose trains go first, -1 = nearest train first. */
    public record Config(double x, double y, double z, int throwSeconds, int priority, int normal) {
        /** {@code normal}: the branch that counts as straight for signals, -1 = the straightest one (branch 0). */
        public Config(double x, double y, double z, int throwSeconds, int priority) {
            this(x, y, z, throwSeconds, priority, -1);
        }
    }

    /** One point machine block, or the settings saved for one switch (brush orb; {@link #node} set). */
    public static final class Machine {
        final long pos;
        /** For switch settings: the switch's node and its first exit end; null for a block. */
        final Position node;
        final Position end;
        volatile Config config;
        volatile long seenAt;
        /** Position asked for by hand or redstone, -1 = nothing pending. */
        volatile int request = -1;
        /** {@link #pack}. */
        public volatile int result;
        Points points;

        Machine(long pos, Config config) {
            this(pos, config, null, null);
        }

        Machine(long pos, Config config, Position node, Position end) {
            this.pos = pos;
            this.config = config;
            this.node = node;
            this.end = end;
        }
    }

    /** One set of points. Simulator thread only. */
    public static final class Points {
        final Position node;
        Rail[] branches;
        Position[] ends;
        float[] geometry;
        double x, y, z;
        int position;
        int target;
        long movingUntil;
        long throwMillis;
        boolean fresh = true;
        long holder = NONE;
        long holderSeen;
        long heldSince;
        /** How far the holder's nose still is from the node (0 = on it or unknown). */
        double holderDistance;
        int holderNeed;
        boolean holderCommitted;
        Machine machine;
        int throwCount;
        int waitCount;
        String lastWhy = "";

        Points(Position node) {
            this.node = node;
        }

        int indexOf(Rail rail) {
            for (int i = 0; i < branches.length; i++) {
                if (branches[i] == rail) {
                    return i;
                }
            }
            return -1;
        }

        /** Finishes a throw that is due. */
        boolean settle(long now) {
            if (target != position && (now >= movingUntil || movingUntil - now > throwMillis + FUTURE_SLACK)) {
                position = target;
                return true;
            }
            return false;
        }

        boolean moving() {
            return target != position;
        }

        /** The rail the points lead to now. */
        public Rail set() {
            return branches[Math.min(position, branches.length - 1)];
        }

        public Position setEnd() {
            return ends[Math.min(position, ends.length - 1)];
        }

        public boolean isMoving() {
            return moving();
        }

        public int position() {
            return position;
        }

        /** The branch that counts as straight (a home signal's lower head shows green for it): chosen in the switch's settings, else 0. */
        public int normal() {
            Machine m = machine;
            int chosen = m == null ? -1 : m.config.normal();
            return chosen >= 0 && chosen < branches.length ? chosen : 0;
        }

        /** Whether the points lie for a diverging route now. */
        public boolean diverging() {
            return position != normal();
        }

        /** Whether this way out of the points is a diverging route. */
        public boolean diverging(Rail rail) {
            return indexOf(rail) != normal();
        }

        boolean heldByOther(long id, long now) {
            if (holder == NONE || holder == id) {
                return false;
            }
            long age = now - holderSeen;
            if (age > HOLDER_STALE || age < -FUTURE_SLACK || now - heldSince > HOLD_MAX || heldSince - now > FUTURE_SLACK) {
                holder = NONE;
                return false;
            }
            return true;
        }
    }

    /** What clients draw: one set of points. Immutable. */
    public record View(double x, double y, double z, int branches, float[] geometry, int position, int target,
                       int remainingMillis, int throwMillis, boolean locked,
                       boolean hasMachine, double mx, double my, double mz, long[] node, long[] ends,
                       int setThrow, int setPriority, boolean block, int setNormal) {
    }

    private static final class Hold {
        final Points points;
        ObjectImmutableList<PathData> path;
        double clearAt;
        long expire;

        Hold(Points points) {
            this.points = points;
        }
    }

    private record Want(Points points, int need, double distance, double clearAt, double throwMillis) {
    }

    /** One vehicle as the points see it; owned by its vehicle mixin. */
    public static final class Rec {
        final long id;
        Dim dim;
        ObjectImmutableList<PathData> path;
        int index;
        double head;
        double length;
        double speed;
        long seenAt;
        final List<Hold> holds = new ArrayList<>(2);
        final List<Want> wants = new ArrayList<>(4);
        String why = "";
        long waitSince;
        long bypassUntil;

        Rec(long id) {
            this.id = id;
        }

        public int index() {
            return index;
        }
    }

    private static final class Dim {
        final HashMap<Position, Points[]> nodes = new HashMap<>();
        final HashMap<Long, Rec> recs = new HashMap<>();
        int calls;
        int signature;
    }

    /** Debug counters for {@code /pointsinfo}: throws started, vehicle ticks spent waiting for points. */
    private static volatile long throwsStarted;
    private static volatile long waitTicks;

    /** Debug: vehicle id -> {wall time it last moved, wall time last seen}. */
    public static boolean DEBUG_STUCK = Boolean.getBoolean("stationannouncer.debugStuck");
    private static final Map<Long, long[]> STOPPED = new ConcurrentHashMap<>();

    /** Debug: how many vehicles on a route have not moved for 2 and for 4 minutes. */
    public static String stuck() {
        long wall = System.currentTimeMillis();
        int live = 0;
        int two = 0;
        int four = 0;
        StringBuilder ids = new StringBuilder();
        for (Map.Entry<Long, long[]> e : STOPPED.entrySet()) {
            long[] entry = e.getValue();
            if (wall - entry[1] > 3_000) {
                continue;
            }
            live++;
            two += wall - entry[0] > 120_000 ? 1 : 0;
            if (wall - entry[0] > 240_000) {
                four++;
                if (four <= 16) {
                    ids.append(four == 1 ? " (" : " ").append(Long.toHexString(e.getKey()));
                }
            }
        }
        return live + " on route, " + two + " still for 2 min, " + four + " for 4 min" + (four > 0 ? ids + ")" : "");
    }

    private static final Points[] NO_POINTS = new Points[0];
    private static final Map<String, Map<Long, Machine>> MACHINES = new ConcurrentHashMap<>();
    private static final Map<String, Dim> DIMS = new ConcurrentHashMap<>();
    private static final Map<String, java.util.Queue<long[]>> HAND = new ConcurrentHashMap<>();
    private static final Map<String, List<View>> VIEWS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> VERSIONS = new ConcurrentHashMap<>();

    private PointsEngine() {
    }

    // ------------------------------------------------------------ server thread

    public static Machine touch(String dimension, long pos, Config config) {
        Map<Long, Machine> map = MACHINES.computeIfAbsent(dimension, key -> new ConcurrentHashMap<>());
        Machine machine = map.get(pos);
        if (machine == null) {
            machine = new Machine(pos, config);
            map.put(pos, machine);
        } else if (!config.equals(machine.config)) {
            machine.config = config;
        }
        machine.seenAt = System.currentTimeMillis();
        return machine;
    }

    /**
     * Settings saved for one switch (no block): keeps them applied. Call at least every few seconds while they exist;
     * a block point machine bound to the same switch wins.
     */
    public static Machine touchSwitch(String dimension, long[] node, long[] end, int throwSeconds, int priority, int normal) {
        long key = switchKey(node, end);
        Map<Long, Machine> map = MACHINES.computeIfAbsent(dimension, k -> new ConcurrentHashMap<>());
        Config config = new Config(node[0] + 0.5, node[1], node[2] + 0.5, throwSeconds, priority, normal);
        Machine machine = map.get(key);
        if (machine == null || machine.node == null) {
            machine = new Machine(key, config, new Position(node[0], node[1], node[2]), new Position(end[0], end[1], end[2]));
            map.put(key, machine);
        } else if (!config.equals(machine.config)) {
            machine.config = config;
        }
        machine.seenAt = System.currentTimeMillis();
        return machine;
    }

    /** Map key for a switch's saved settings; never a block position in practice (top bit set, mixed). */
    public static long switchKey(long[] node, long[] end) {
        long h = 1125899906842597L;
        for (long v : node) {
            h = 31 * h + v;
        }
        for (long v : end) {
            h = 31 * h + v;
        }
        return h | Long.MIN_VALUE;
    }

    public static void remove(String dimension, long pos) {
        Map<Long, Machine> map = MACHINES.get(dimension);
        if (map != null) {
            map.remove(pos);
        }
    }

    /** Hand lever / redstone: ask for a position ({@code -2} = the next one round). */
    public static void request(Machine machine, int position) {
        if (machine == null) {
            return;
        }
        int result = machine.result;
        int count = Math.max(1, branches(result));
        if (position == -2) {
            int base = machine.request >= 0 ? machine.request : target(result);
            position = (base + 1) % count;
        }
        machine.request = Math.max(0, Math.min(count - 1, position));
    }

    /** A player asked to throw these points: the next position round, when free. */
    public static void requestAt(String dimension, long x, long y, long z, long ex, long ey, long ez) {
        requestAt(dimension, x, y, z, ex, ey, ez, -1);
    }

    /** A player asked for these points set to {@code position} ({@code -1} = the next one round), when free. */
    public static void requestAt(String dimension, long x, long y, long z, long ex, long ey, long ez, int position) {
        java.util.Queue<long[]> queue = HAND.computeIfAbsent(dimension, key -> new java.util.concurrent.ConcurrentLinkedQueue<>());
        if (queue.size() < 64) {
            queue.add(new long[]{x, y, z, ex, ey, ez, System.currentTimeMillis(), position});
        }
    }

    public static List<View> views(String dimension) {
        List<View> list = VIEWS.get(dimension);
        return list == null ? List.of() : list;
    }

    /** Changes whenever {@link #views} would draw differently. */
    public static int version(String dimension) {
        return VERSIONS.getOrDefault(dimension, 0);
    }

    public static void clear() {
        MACHINES.clear();
        DIMS.clear();
        VIEWS.clear();
        VERSIONS.clear();
    }

    public static int pack(boolean bound, int branches, int position, int target, boolean locked) {
        return (bound ? 1 : 0) | branches << 1 | position << 3 | target << 5 | (locked ? 1 << 7 : 0);
    }

    public static boolean bound(int result) {
        return (result & 1) != 0;
    }

    public static int branches(int result) {
        return result >> 1 & 3;
    }

    public static int position(int result) {
        return result >> 3 & 3;
    }

    public static int target(int result) {
        return result >> 5 & 3;
    }

    public static boolean locked(int result) {
        return (result >> 7 & 1) != 0;
    }

    /** For {@code /pointsinfo}. Read without locking; debug only. */
    public static String describe(String dimension) {
        Dim dim = DIMS.get(dimension);
        if (dim == null) {
            return "points are not running in this dimension; " + stuck();
        }
        StringBuilder line = new StringBuilder();
        int count = 0;
        try {
            for (Points[] list : new ArrayList<>(dim.nodes.values())) {
                for (Points points : list) {
                    count++;
                    if (count <= 12) {
                        line.append(String.format(" | %d,%d,%d %d-way pos %d%s%s%s", points.node.getX(), points.node.getY(),
                                points.node.getZ(), points.branches.length, points.position,
                                points.moving() ? " -> " + points.target : "",
                                points.holder != NONE ? " held by " + Long.toHexString(points.holder) : "",
                                points.machine != null ? " +machine" : ""));
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // torn read from another thread
        }
        try {
            List<Points> all = new ArrayList<>();
            for (Points[] list : new ArrayList<>(dim.nodes.values())) {
                all.addAll(java.util.Arrays.asList(list));
            }
            all.sort((p, q) -> q.waitCount - p.waitCount);
            line.setLength(0);
            for (int i = 0; i < Math.min(10, all.size()); i++) {
                Points points = all.get(i);
                line.append(String.format("\n%d,%d,%d waits %d throws %d %d-way: %s", points.node.getX(), points.node.getY(),
                        points.node.getZ(), points.waitCount, points.throwCount, points.branches.length, points.lastWhy));
            }
        } catch (RuntimeException ignored) {
            // debug only
        }
        return stuck() + "; " + count + " points known, " + dim.recs.size() + " trains followed, " + throwsStarted + " throws, "
                + waitTicks + " wait ticks, " + forcedThrough + " forced through" + line;
    }

    /**
     * For {@code /trainwhy}: the train whose front is nearest the given spot (within 64 blocks) and, in words, what
     * it is doing or waiting for. Read from the server thread without locking: a torn read costs one answer.
     */
    public static String whyNearest(String dimension, double x, double y, double z) {
        Dim dim = DIMS.get(dimension);
        if (dim == null) {
            return "no trains are being followed here (switches off, or no train has run yet)";
        }
        try {
            Rec best = null;
            double bestDistance = 64 * 64;
            long now = System.currentTimeMillis();
            for (Rec rec : new ArrayList<>(dim.recs.values())) {
                ObjectImmutableList<PathData> path = rec.path;
                if (path == null || rec.index < 0 || rec.index >= path.size() || now - rec.seenAt > 2_000) {
                    continue;
                }
                PathData pathData = path.get(rec.index);
                Rail rail = pathData.getRail();
                if (rail == null) {
                    continue;
                }
                Vector front = SignalEngine.point(rail, SignalEngine.entry(pathData),
                        Math.max(0, rec.head - pathData.getStartDistance()));
                double d = (front.x - x) * (front.x - x) + (front.y - y) * (front.y - y) + (front.z - z) * (front.z - z);
                if (d < bestDistance) {
                    bestDistance = d;
                    best = rec;
                }
            }
            if (best == null) {
                return "no train's front within 64 blocks";
            }
            PathData pathData = best.path.get(best.index);
            String id = Long.toHexString(best.id);
            int kmh = (int) Math.round(best.speed * 3600);
            int curve = CurveSpeed.limitKmh(pathData.getRail(), null,
                    CurveSpeed.Settings.of(AddonServerConfig.get().curves));
            if (kmh > 0) {
                return id + " is moving at " + kmh + " km/h (rail limit " + pathData.getSpeedLimitKilometersPerHour()
                        + (curve > 0 ? ", curve limit " + curve : "") + " km/h)";
            }
            double red = SignalEngine.redAhead(dimension, best.id);
            if (red >= 0 && red < 20) {
                return id + " is stopped at a red signal " + (int) Math.round(red) + " m ahead (a train is in the block beyond it)";
            }
            if (best.waitSince != 0) {
                return id + " is waiting for a switch (" + best.why + ")";
            }
            if (pathData.getDwellTime() > 0 && pathData.getEndDistance() - best.head < 2) {
                return id + " is standing at its platform (dwell, or waiting for its departure time)";
            }
            return id + " is stopped by MTR itself: a train close ahead, or its schedule"
                    + (red >= 0 ? " (next red signal " + (int) Math.round(red) + " m ahead)" : "");
        } catch (RuntimeException e) {
            return "could not read the trains just now, try again";
        }
    }

    /** Debug: this train's last points wait reason and its locks (simulator thread). */
    static String why(String dimension, long id) {
        Dim dim = DIMS.get(dimension);
        Rec rec = dim == null ? null : dim.recs.get(id);
        if (rec == null) {
            return "";
        }
        return ", points: holds " + rec.holds.size() + (rec.waitSince != 0 ? ", waiting: " + rec.why : "");
    }

    // --------------------------------------------------------- simulator thread

    /**
     * Every vehicle on its route, every simulation tick, before it moves: keeps its locks alive and lets go of
     * points its tail has cleared. Returns the record the mixin keeps, or null while points are switched off.
     */
    public static Rec track(Rec rec, long id, VehicleExtraData extra, double railProgress, double speed, Data data, int index) {
        if (DEBUG_STUCK) {
            long wall = System.currentTimeMillis();
            long[] entry = STOPPED.computeIfAbsent(id, key -> new long[]{wall, 0});
            if (speed > 0) {
                entry[0] = wall;
            }
            entry[1] = wall;
        }
        if (!(data instanceof Simulator simulator) || !AddonServerConfig.get().points.enabled) {
            if (rec != null) {
                releaseAll(rec);
            }
            return null;
        }
        Dim dim = DIMS.computeIfAbsent(simulator.dimension, key -> new Dim());
        if (rec == null) {
            rec = new Rec(id);
        }
        if (rec.dim != dim || dim.recs.get(id) != rec) {
            releaseAll(rec);
            rec.dim = dim;
            dim.recs.put(id, rec);
        }
        long now = data.getCurrentMillis();
        ObjectImmutableList<PathData> path = extra.immutablePath;
        rec.path = path;
        rec.index = index;
        rec.head = railProgress;
        rec.length = extra.getTotalVehicleLength();
        rec.speed = speed;
        rec.seenAt = now;

        if (!rec.holds.isEmpty()) {
            double tail = railProgress - rec.length;
            Iterator<Hold> iterator = rec.holds.iterator();
            while (iterator.hasNext()) {
                Hold hold = iterator.next();
                Points points = hold.points;
                if (points.holder != id) {
                    iterator.remove();
                    continue;
                }
                boolean done;
                if (hold.path == path) {
                    done = tail > hold.clearAt - 0.5; // a train that just fits its platform stops with its tail AT the node
                } else {
                    // The path was swapped (reroute, loop): distances no longer compare. Let go shortly.
                    if (hold.expire == 0) {
                        hold.expire = now + 8_000;
                    }
                    done = now >= hold.expire || hold.expire - now > 8_000 + FUTURE_SLACK;
                }
                if (done) {
                    points.holder = NONE;
                    iterator.remove();
                } else {
                    points.holderSeen = now;
                    points.holderDistance = hold.path == path ? Math.max(0, hold.clearAt - railProgress) : 0;
                    double stop = speed * speed / (2 * Math.max(1.0e-7, extra.getDeceleration()));
                    points.holderCommitted |= points.holderDistance < stop;
                }
            }
        }
        return rec;
    }

    /**
     * Wraps MTR's "how far ahead is the track blocked" answer ({@code < 0} = clear): asks for the points ahead,
     * and reports the track blocked just short of the first set that is not yet set and locked for this train.
     *
     * @param atNode the train stands at the start of path segment {@code index} and is about to leave
     */
    public static double gate(Rec rec, VehicleExtraData extra, Data data, boolean atNode, double original) {
        if (rec == null || !(data instanceof Simulator simulator)) {
            return original;
        }
        ObjectImmutableList<PathData> path = rec.path;
        int index = rec.index;
        if (path == null || index < 0 || index >= path.size()) {
            return original;
        }
        AddonServerConfig.Points settings = AddonServerConfig.get().points;
        long now = data.getCurrentMillis();
        double deceleration = Math.max(1.0e-7, extra.getDeceleration());
        double braking = rec.speed * rec.speed / (2 * deceleration);
        double defaultThrow = Math.max(0, Math.min(MAX_THROW_SECONDS, settings.throwSeconds)) * 1000.0;

        int next = index;
        double base = rec.head;
        if (atNode) {
            int repeat2 = ((com.stationannouncer.mixin.VehicleExtraDataCrewInvoker) (Object) extra).stationAnnouncer$repeatIndex2();
            if (repeat2 > 0 && index >= repeat2) {
                next = ((com.stationannouncer.mixin.VehicleExtraDataCrewInvoker) (Object) extra).stationAnnouncer$repeatIndex1();
            }
            if (next < 0 || next >= path.size()) {
                return original;
            }
            base = path.get(next).getStartDistance();
        }

        if (rec.bypassUntil != 0) {
            if (now < rec.bypassUntil && rec.bypassUntil - now <= BYPASS) {
                return original;
            }
            rec.bypassUntil = 0;
        }
        // 1. Every set of points the train is about to run over, nearest first.
        List<Want> wants = rec.wants;
        wants.clear();
        // The pair (previous segment, segment j) meets at the node at the start of j.
        for (int j = atNode ? next : index + 1; j < path.size() && wants.size() < 8; j++) {
            int previous = atNode && j == next ? index - 1 : j - 1;
            if (previous < 0) {
                continue;
            }
            PathData before = path.get(previous);
            PathData after = path.get(j);
            if (!(atNode && j == next) && before.getDwellTime() > 0) {
                break; // it stops there first
            }
            double distance = Math.max(0, after.getStartDistance() - base);
            if (distance > braking + rec.speed * (MAX_THROW_SECONDS * 1000.0 + 2_000) + 20) {
                break;
            }
            if (original >= 0 && distance >= original - 1) {
                break; // MTR already stops it short of these (a train, a red section): no claim on what it cannot reach
            }
            Rail from = before.getRail();
            Rail to = after.getRail();
            if (from == to) {
                if (atNode && j == next) {
                    continue;
                }
                break; // it stops there to reverse; what lies beyond is asked for when it leaves
            }
            for (Points points : at(simulator, rec.dim, SignalEngine.entry(after))) {
                int need = points.indexOf(to);
                if (need < 0) {
                    need = points.indexOf(from);
                }
                if (need < 0) {
                    continue;
                }
                double throwMillis = throwMillis(points, defaultThrow);
                if (distance > braking + rec.speed * (throwMillis + 2_000) + 20) {
                    continue;
                }
                boolean twice = false;
                for (int k = 0; k < wants.size(); k++) {
                    twice |= wants.get(k).points == points;
                }
                if (!twice) { // a path that crosses the same points twice: the first pass decides
                    wants.add(new Want(points, need, distance, after.getStartDistance(), throwMillis));
                }
            }
        }
        // Locks on points ahead that it is not about to use after all (stopped by MTR, slowed down): let go.
        for (int h = rec.holds.size() - 1; h >= 0; h--) {
            Hold hold = rec.holds.get(h);
            if (hold.path != path || hold.clearAt <= rec.head + Math.max(braking, 0.5) || hold.points.holder != rec.id) {
                continue;
            }
            boolean wanted = false;
            for (int k = 0; k < wants.size(); k++) {
                wanted |= wants.get(k).points == hold.points;
            }
            if (!wanted && !(atNode && next != index)) {
                hold.points.holder = NONE;
                rec.holds.remove(h);
            }
        }
        if (wants.isEmpty()) {
            return original;
        }

        // 2. Can it have ALL of them? Taking some and waiting for the rest is how two trains at a
        //    crossover end up each holding the switch the other needs.
        boolean all = true;
        for (int k = 0; k < wants.size() && all; k++) {
            Want want = wants.get(k);
            Points points = want.points;
            points.settle(now);
            if (points.heldByOther(rec.id, now) && yields(points, want.need, want.distance)) {
                points.holder = NONE;
            }
            if (points.heldByOther(rec.id, now)) {
                all = false;
                rec.why = "want " + k + " at " + points.node.getX() + "," + points.node.getZ() + " dist " + (int) want.distance
                        + " held: " + debugHolder(rec.dim, points);
            } else if (points.holder != rec.id && (points.position != want.need || points.moving())
                    && occupied(rec.dim, points, rec.id, now)) {
                all = false; // a train stands on them
                rec.why = "want " + k + " at " + points.node.getX() + "," + points.node.getZ() + " dist " + (int) want.distance
                        + " need " + want.need + " is " + points.position + " occupied by " + occupier;
            }
        }

        // 3. Take them (or let go of what it can still stop short of) and report the first not ready.
        for (int k = 0; k < wants.size(); k++) {
            Want want = wants.get(k);
            Points points = want.points;
            boolean committed = want.distance < braking;
            if (all) {
                if (points.position != want.need || points.target != want.need) {
                    start(points, want.need, now, want.throwMillis);
                }
                hold(rec, points, path, want.clearAt, now, want.need, committed);
            } else if (points.holder == rec.id && !committed) {
                points.holder = NONE;
            }
            boolean ready = points.holder == rec.id && points.position == want.need && !points.moving();
            if (!ready) {
                if (original < 0 && !quiet) {
                    waitTicks++;
                    points.waitCount++;
                    points.lastWhy = Long.toHexString(rec.id) + " needs " + want.need + ", is " + points.position + ">" + points.target
                            + (points.holder == NONE ? "" : " held by " + Long.toHexString(points.holder))
                            + " dist " + (int) want.distance + (atNode ? " at node" : "") + " v " + (int) (rec.speed * 3600)
                            + " wants " + wants.size() + " | " + (all ? debugHolder(rec.dim, points) : rec.why);
                }
                if (original < 0 && !quiet) {
                    // Backstop: whatever went wrong with the locks, no train stands at a switch for longer than
                    // this when MTR itself would let it go. It then runs as if points were off for a while.
                    if (rec.waitSince == 0 || rec.waitSince - now > FUTURE_SLACK) {
                        rec.waitSince = now;
                    } else if (now - rec.waitSince > WAIT_MAX) {
                        rec.waitSince = 0;
                        rec.bypassUntil = now + BYPASS;
                        releaseAll(rec);
                        forcedThrough++;
                        return original;
                    }
                }
                double blocked = Math.max(0, want.distance - 1.5);
                return original < 0 ? blocked : Math.min(original, blocked);
            }
        }
        if (!quiet) {
            rec.waitSince = 0;
        }
        return original;
    }

    /**
     * Does the train holding these points give them up to one that needs {@code need} from {@code distance}
     * away? Not once it can no longer stop short of them. Otherwise the switch's priority track wins; with
     * none set (or both on the same footing) the nearer train does.
     */
    private static boolean yields(Points points, int need, double distance) {
        if (points.holderCommitted || points.holderDistance <= 0) {
            return false;
        }
        Machine machine = points.machine;
        int priority = machine == null ? -1 : machine.config.priority();
        if (priority >= 0 && priority < points.branches.length && (points.holderNeed == priority) != (need == priority)) {
            return need == priority;
        }
        return points.holderDistance > distance + 5;
    }

    private static String debugHolder(Dim dim, Points points) {
        Rec holder = dim.recs.get(points.holder);
        if (holder == null) {
            return "holder unknown";
        }
        StringBuilder text = new StringBuilder("holder v " + (int) (holder.speed * 3600) + " head " + (int) holder.head
                + " len " + (int) holder.length + " idx " + holder.index + " hdist " + (int) points.holderDistance
                + " need " + points.holderNeed + " commit " + points.holderCommitted);
        for (Hold hold : holder.holds) {
            text.append(" [").append(hold.points.node.getX()).append(',').append(hold.points.node.getZ()).append(" clearAt ")
                    .append((int) hold.clearAt).append(hold.path == holder.path ? "" : " oldpath").append(']');
        }
        if (holder.path != null && holder.index < holder.path.size()) {
            PathData at = holder.path.get(holder.index);
            text.append(" seg ").append((int) at.getStartDistance()).append("..").append((int) at.getEndDistance())
                    .append(" dwell ").append(at.getDwellTime());
        }
        return text.toString();
    }

    private static String occupier = "";
    private static boolean quiet;

    /** A dwelling train asks for its route ahead of time; the answer does not matter yet. */
    public static void early(Rec rec, VehicleExtraData extra, Data data) {
        quiet = true;
        try {
            // Not past a red block signal: a train that must wait there would lock points another train needs
            // (single track: the train coming the other way, which keeps the signal red - a deadlock).
            double red = data instanceof Simulator simulator ? SignalEngine.redAhead(simulator.dimension, rec.id) : -1;
            gate(rec, extra, data, true, red < 0 ? -1 : Math.max(0, red - 1));
        } finally {
            quiet = false;
        }
    }

    private static double throwMillis(Points points, double defaultThrow) {
        Machine machine = points.machine;
        if (machine != null && machine.config.throwSeconds() >= 0) {
            return Math.min(MAX_THROW_SECONDS, machine.config.throwSeconds()) * 1000.0;
        }
        return defaultThrow;
    }

    private static void start(Points points, int need, long now, double throwMillis) {
        if (points.fresh || throwMillis <= 0) {
            // Never used since the server started: nobody saw where they lay.
            points.position = need;
            points.target = need;
        } else if (points.target != need) {
            long total = Math.round(throwMillis);
            long back = total;
            if (points.moving() && need == points.position) {
                // Called back mid-throw: it returns from where the blades are now.
                back = Math.max(0, Math.min(total, total - (points.movingUntil - now)));
                points.position = points.target;
            }
            points.target = need;
            points.throwMillis = total;
            points.movingUntil = now + back;
            throwsStarted++;
            points.throwCount++;
        }
        points.fresh = false;
    }

    private static void hold(Rec rec, Points points, ObjectImmutableList<PathData> path, double clearAt, long now,
                             int need, boolean committed) {
        if (points.holder != rec.id) {
            points.holder = rec.id;
            points.heldSince = now;
        }
        points.holderSeen = now;
        points.holderDistance = Math.max(0, clearAt - rec.head);
        points.holderNeed = need;
        points.holderCommitted = committed;
        for (int i = 0; i < rec.holds.size(); i++) {
            Hold hold = rec.holds.get(i);
            if (hold.points == points) {
                hold.path = path;
                hold.clearAt = clearAt;
                hold.expire = 0;
                return;
            }
        }
        Hold hold = new Hold(points);
        hold.path = path;
        hold.clearAt = clearAt;
        rec.holds.add(hold);
    }

    private static void releaseAll(Rec rec) {
        for (Hold hold : rec.holds) {
            if (hold.points.holder == rec.id) {
                hold.points.holder = NONE;
            }
        }
        rec.holds.clear();
    }

    /** Is some other train's body over these points? */
    private static boolean occupied(Dim dim, Points points, long id, long now) {
        for (Rec rec : dim.recs.values()) {
            if (rec.id == id || rec.path == null) {
                continue;
            }
            long age = now - rec.seenAt;
            if (age > HOLDER_STALE || age < -FUTURE_SLACK) {
                continue;
            }
            double tail = rec.head - rec.length;
            for (int i = Math.min(rec.index, rec.path.size() - 1); i >= 1; i--) {
                PathData pathData = rec.path.get(i);
                double start = pathData.getStartDistance();
                if (start < tail + 0.5) {
                    break;
                }
                // A nose standing AT the node (a platform that ends at the switch) is not on it yet.
                if (start < rec.head - 0.5 && SignalEngine.entry(pathData).equals(points.node)) {
                    occupier = Long.toHexString(rec.id) + " v " + (int) (rec.speed * 3600) + " head " + (int) rec.head + " len "
                            + (int) rec.length + " node at " + (int) start + " idx " + rec.index + "/" + i;
                    return true;
                }
            }
        }
        return false;
    }

    /** The points at a node, working them out from the rails on first use. */
    static Points[] at(Simulator simulator, Dim dim, Position node) {
        Points[] list = dim.nodes.get(node);
        if (list == null) {
            list = build(simulator, node, NO_POINTS);
            dim.nodes.put(node, list);
        }
        return list;
    }

    /** For a signal linked to a switch by hand: the (first) points at {@code node}, null when none or points are off. */
    static Points first(Simulator simulator, Position node) {
        if (!AddonServerConfig.get().points.enabled) {
            return null;
        }
        Dim dim = DIMS.computeIfAbsent(simulator.dimension, key -> new Dim());
        Points[] list = at(simulator, dim, node);
        if (list.length == 0) {
            return null;
        }
        list[0].settle(simulator.getCurrentMillis());
        return list[0];
    }

    /** For the signals: the points at {@code node} that have {@code rail} as a branch (a facing move onto it). */
    static Points facing(Simulator simulator, Position node, Rail rail) {
        if (!AddonServerConfig.get().points.enabled) {
            return null;
        }
        Dim dim = DIMS.computeIfAbsent(simulator.dimension, key -> new Dim());
        for (Points points : at(simulator, dim, node)) {
            if (points.indexOf(rail) >= 0) {
                points.settle(simulator.getCurrentMillis());
                return points;
            }
        }
        return null;
    }

    private record Arm(Position end, Rail rail, double dx, double dz) {
    }

    /**
     * Points exist where two or three rails leave a node within ~80 degrees of each other and at least one rail
     * leaves the other way. Branch 0 is the one most in line with the rails on the other side.
     */
    private static Points[] build(Simulator simulator, Position node, Points[] old) {
        Object2ObjectOpenHashMap<Position, Rail> exits = simulator.positionsToRail.get(node);
        if (exits == null || exits.size() < 3) {
            return NO_POINTS;
        }
        List<Arm> arms = new ArrayList<>(exits.size());
        Vector origin = null;
        for (Map.Entry<Position, Rail> exit : exits.entrySet()) {
            Rail rail = exit.getValue();
            double length = rail.railMath.getLength();
            if (length < 0.5) {
                continue;
            }
            Vector at = SignalEngine.point(rail, node, 0);
            Vector out = SignalEngine.point(rail, node, Math.min(1, length));
            double dx = out.x - at.x;
            double dz = out.z - at.z;
            double norm = Math.sqrt(dx * dx + dz * dz);
            if (norm < 1.0e-6) {
                continue;
            }
            origin = at;
            arms.add(new Arm(exit.getKey(), rail, dx / norm, dz / norm));
        }
        if (arms.size() < 3) {
            return NO_POINTS;
        }
        // Two sides: the first arm's, and the one against it.
        Arm first = arms.get(0);
        List<Arm> sideA = new ArrayList<>(3);
        List<Arm> sideB = new ArrayList<>(3);
        for (Arm arm : arms) {
            double dot = arm.dx * first.dx + arm.dz * first.dz;
            if (dot > 0.17) {
                sideA.add(arm);
            } else if (dot < -0.17) {
                sideB.add(arm);
            }
        }
        List<Points> result = new ArrayList<>(2);
        addPoints(result, node, origin, sideA, sideB, old);
        addPoints(result, node, origin, sideB, sideA, old);
        return result.isEmpty() ? NO_POINTS : result.toArray(new Points[0]);
    }

    /** Bigger = straighter: a straight rail is the straightest, else its tightest radius. */
    private static double straightness(Rail rail) {
        var radii = rail.railMath.getHorizontalRadii();
        double a = radii.leftDouble();
        double b = radii.rightDouble();
        double radius = a <= 0 ? b : b <= 0 ? a : Math.min(a, b);
        return radius <= 0 ? Double.MAX_VALUE : radius;
    }

    private static void addPoints(List<Points> result, Position node, Vector origin, List<Arm> branches, List<Arm> stems, Points[] old) {
        if (branches.size() < 2 || branches.size() > MAX_BRANCHES || stems.isEmpty()) {
            return;
        }
        double sx = 0;
        double sz = 0;
        for (Arm stem : stems) {
            sx -= stem.dx;
            sz -= stem.dz;
        }
        double norm = Math.sqrt(sx * sx + sz * sz);
        if (norm < 1.0e-6) {
            return;
        }
        final double inX = sx / norm;
        final double inZ = sz / norm;
        List<Arm> sorted = new ArrayList<>(branches);
        sorted.sort((a, b) -> {
            int byLine = Double.compare(b.dx * inX + b.dz * inZ, a.dx * inX + a.dz * inZ);
            if (Math.abs((b.dx - a.dx) * inX + (b.dz - a.dz) * inZ) > 1.0e-4) {
                return byLine;
            }
            // Both leave the node along the same line (MTR rails are tangent there): the one that bends least is
            // the straight one. It used to fall to the end's X, so "straight" was a coin toss at such a switch.
            int byBend = Double.compare(straightness(b.rail), straightness(a.rail));
            if (byBend != 0) {
                return byBend;
            }
            int byX = Long.compare(a.end.getX(), b.end.getX());
            return byX != 0 ? byX : byY(a, b);
        });
        Rail[] rails = new Rail[sorted.size()];
        Position[] ends = new Position[sorted.size()];
        float[] geometry = new float[sorted.size() * SAMPLES * 3];
        for (int i = 0; i < sorted.size(); i++) {
            Arm arm = sorted.get(i);
            rails[i] = arm.rail;
            ends[i] = arm.end;
            double length = arm.rail.railMath.getLength();
            for (int k = 0; k < SAMPLES; k++) {
                Vector point = SignalEngine.point(arm.rail, node, Math.min(length, BLADE * (k + 1) / SAMPLES));
                int at = (i * SAMPLES + k) * 3;
                geometry[at] = (float) (point.x - origin.x);
                geometry[at + 1] = (float) (point.y - origin.y);
                geometry[at + 2] = (float) (point.z - origin.z);
            }
        }
        Points points = null;
        for (Points candidate : old) {
            if (candidate.ends != null && candidate.ends.length == ends.length && candidate.ends[0].equals(ends[0])) {
                boolean same = true;
                for (int i = 0; i < ends.length; i++) {
                    same &= candidate.ends[i].equals(ends[i]);
                }
                if (same) {
                    points = candidate;
                }
            }
        }
        if (points == null) {
            points = new Points(node);
        }
        points.branches = rails;
        points.ends = ends;
        points.geometry = geometry;
        points.x = origin.x;
        points.y = origin.y;
        points.z = origin.z;
        result.add(points);
    }

    private static int byY(Arm a, Arm b) {
        int byZ = Long.compare(a.end.getZ(), b.end.getZ());
        return byZ != 0 ? byZ : Long.compare(a.end.getY(), b.end.getY());
    }

    /** Machines, due throws, what clients see. A few times a second, inside {@code simulator.run}. */
    public static void tick(Simulator simulator) {
        String dimension = simulator.dimension;
        if (!AddonServerConfig.get().points.enabled) {
            if (DIMS.remove(dimension) != null) {
                VIEWS.remove(dimension);
                VERSIONS.merge(dimension, 1, Integer::sum);
            }
            return;
        }
        Dim dim = DIMS.computeIfAbsent(dimension, key -> new Dim());
        long now = simulator.getCurrentMillis();
        long wall = System.currentTimeMillis();
        double defaultThrow = Math.max(0, Math.min(MAX_THROW_SECONDS, AddonServerConfig.get().points.throwSeconds)) * 1000.0;

        // Rails get edited: look at every known node again now and then (state is kept where the branches match).
        if (dim.calls++ % REBUILD_EVERY == REBUILD_EVERY - 1) {
            Iterator<Map.Entry<Position, Points[]>> iterator = dim.nodes.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<Position, Points[]> entry = iterator.next();
                Points[] rebuilt = build(simulator, entry.getKey(), entry.getValue());
                if (rebuilt.length == 0 && entry.getValue().length == 0) {
                    continue;
                }
                entry.setValue(rebuilt);
            }
        }

        Iterator<Rec> recs = dim.recs.values().iterator();
        while (recs.hasNext()) {
            Rec rec = recs.next();
            long age = now - rec.seenAt;
            if (age > HOLDER_STALE || age < -FUTURE_SLACK) {
                releaseAll(rec);
                recs.remove();
            }
        }

        // Machines: bind to the nearest points, carry out hand requests.
        Map<Long, Machine> machines = MACHINES.get(dimension);
        for (Points[] list : dim.nodes.values()) {
            for (Points points : list) {
                points.machine = null;
            }
        }
        if (machines != null) {
            Iterator<Machine> iterator = machines.values().iterator();
            while (iterator.hasNext()) {
                Machine machine = iterator.next();
                if (wall - machine.seenAt > STALE_MACHINE_MILLIS) {
                    iterator.remove();
                    continue;
                }
                Points points = bind(simulator, dim, machine);
                machine.points = points;
                if (points == null) {
                    machine.result = pack(false, 0, 0, 0, false);
                    continue;
                }
                // A block point machine beats the switch's own saved settings.
                if (machine.node == null || points.machine == null || points.machine.node != null) {
                    points.machine = machine;
                }
                points.settle(now);
                boolean held = points.heldByOther(NONE, now);
                int request = machine.request;
                if (request >= 0) {
                    request = Math.min(request, points.branches.length - 1);
                    if (request == points.target) {
                        machine.request = -1;
                    } else if (!held && !points.moving() && !occupied(dim, points, NONE, now)) {
                        points.fresh = false;
                        start(points, request, now, throwMillis(points, defaultThrow));
                        machine.request = -1;
                    }
                }
                machine.result = pack(true, points.branches.length, points.position, points.target, held);
            }
        }

        java.util.Queue<long[]> hand = HAND.get(dimension);
        for (int n = hand == null ? 0 : hand.size(); n > 0; n--) {
            long[] ask = hand.poll();
            if (ask == null || wall - ask[6] > 20_000) {
                continue;
            }
            Position node = new Position(ask[0], ask[1], ask[2]);
            Position end = new Position(ask[3], ask[4], ask[5]);
            boolean done = false;
            for (Points points : at(simulator, dim, node)) {
                if (!points.ends[0].equals(end)) {
                    continue;
                }
                points.settle(now);
                int want = ask.length > 7 && ask[7] >= 0 ? (int) Math.min(ask[7], points.branches.length - 1)
                        : (points.position + 1) % points.branches.length;
                if (want == points.target) {
                    done = true;
                } else if (!points.heldByOther(NONE, now) && !points.moving() && !occupied(dim, points, NONE, now)) {
                    points.fresh = false;
                    start(points, want, now, throwMillis(points, defaultThrow));
                    done = true;
                }
            }
            if (!done) {
                hand.add(ask); // locked by a train: goes when it is clear (or is forgotten after 20 s)
            }
        }

        // What clients draw.
        List<View> views = new ArrayList<>();
        int signature = 17;
        for (Points[] list : dim.nodes.values()) {
            for (Points points : list) {
                points.settle(now);
                boolean locked = points.heldByOther(NONE, now);
                int remaining = points.moving() ? (int) Math.max(0, Math.min(points.throwMillis, points.movingUntil - now)) : 0;
                Machine machine = points.machine;
                Config config = machine == null ? null : machine.config;
                views.add(new View(points.x, points.y, points.z, points.branches.length, points.geometry,
                        points.position, points.target, remaining, (int) points.throwMillis, locked,
                        config != null, config == null ? 0 : config.x(), config == null ? 0 : config.y(),
                        config == null ? 0 : config.z(),
                        new long[]{points.node.getX(), points.node.getY(), points.node.getZ()}, endsOf(points),
                        config == null ? -1 : config.throwSeconds(), config == null ? -1 : config.priority(),
                        machine != null && machine.node == null, config == null ? -1 : config.normal()));
                signature = signature * 31 + (config == null ? 0 : config.normal() + 1);
                signature = signature * 31 + points.node.hashCode();
                signature = signature * 31 + points.position * 16 + points.target * 4 + (locked ? 2 : 0) + (config != null ? 1 : 0);
                signature = signature * 31 + (config == null ? 0 : config.throwSeconds() * 8 + config.priority() + 1);
                signature = signature * 31 + java.util.Arrays.hashCode(points.geometry);
            }
        }
        VIEWS.put(dimension, views);
        if (signature != dim.signature) {
            dim.signature = signature;
            VERSIONS.merge(dimension, 1, Integer::sum);
        }
    }

    private static long[] endsOf(Points points) {
        long[] ends = new long[points.ends.length * 3];
        for (int i = 0; i < points.ends.length; i++) {
            ends[i * 3] = points.ends[i].getX();
            ends[i * 3 + 1] = points.ends[i].getY();
            ends[i * 3 + 2] = points.ends[i].getZ();
        }
        return ends;
    }

    private static Points bind(Simulator simulator, Dim dim, Machine machine) {
        if (machine.node != null) {
            for (Points candidate : at(simulator, dim, machine.node)) {
                if (candidate.ends[0].equals(machine.end)) {
                    return candidate;
                }
            }
            // Saved before the branch order changed (3.4.47: the straighter rail is branch 0): any of its ends will do.
            for (Points candidate : at(simulator, dim, machine.node)) {
                for (Position end : candidate.ends) {
                    if (end.equals(machine.end)) {
                        return candidate;
                    }
                }
            }
            return null;
        }
        Config config = machine.config;
        Points points = machine.points;
        if (points != null && dim.calls % 20 != 0) {
            Points[] list = dim.nodes.get(points.node);
            if (list != null) {
                for (Points candidate : list) {
                    if (candidate == points) {
                        return points;
                    }
                }
            }
        }
        Points best = null;
        double bestDistance = BIND_RADIUS * BIND_RADIUS;
        for (Position node : simulator.positionsToRail.keySet()) {
            double dx = node.getX() + 0.5 - config.x();
            double dy = node.getY() - config.y();
            double dz = node.getZ() + 0.5 - config.z();
            double distance = dx * dx + dz * dz;
            if (distance >= bestDistance || Math.abs(dy) > 4) {
                continue;
            }
            Points[] list = at(simulator, dim, node);
            if (list.length > 0) {
                best = list[0];
                bestDistance = distance;
            }
        }
        return best;
    }
}
