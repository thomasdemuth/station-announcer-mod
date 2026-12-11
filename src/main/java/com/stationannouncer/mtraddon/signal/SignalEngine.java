package com.stationannouncer.mtraddon.signal;

import com.stationannouncer.mtraddon.AddonServerConfig;
import org.mtr.core.data.Data;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Trackside signals: what each one shows, and the timers.
 *
 * <p><b>Binding.</b> A signal block belongs to the nearest rail within
 * {@link #BIND_RADIUS} blocks whose direction of travel points away from its
 * lenses; its place on that rail (distance from the node the train enters by)
 * is where trains meet it. It does not have to stand at a rail node.</p>
 *
 * <p><b>Block aspect.</b> The block ahead runs to the next signal of ours
 * facing the same way (or {@link #MAX_BLOCK} metres). A train body anywhere in
 * it = red; the next signal red = yellow; else green. A red block signal
 * HOLDS automatic trains a metre short of it ({@link #stopAtRed}, config
 * {@code signals.enforceBlocks}) and trips a manual driver who passes it.
 * MTR's own coloured signal sections and its close-following rule still
 * apply on top.</p>
 *
 * <p><b>Timers.</b> A grade timer (GT) times every train over the stretch
 * before it: it clears {@code length / posted speed} after the train's front
 * entered the stretch, less a short lead, so a train running at the posted
 * speed sees it clear in the last seconds. Automatic trains are held to the
 * posted speed over the stretch (and brake for it beforehand); a manual
 * driver who passes it red is tripped. A station timer (ST) times every
 * train the same way (it rests at red; Thomas, 2026-12-07: "it never
 * triggered a red signal" when it only timed with the station occupied), but
 * clears to yellow when the block ahead is occupied, and the train that timed
 * it then holds a close-in permit: it may run past MTR's own block into
 * the occupied stretch, at the posted speed, up to {@link #CLOSE_IN_GAP} metres
 * behind the train ahead or the next signal of ours, whichever comes first
 * ({@link #closeIn}, called on MTR's blocked-track answer).</p>
 *
 * <p><b>Manual links</b> (brush screen; each is automatic until set): the rail
 * the signal governs (any distance; travel still follows the lenses), the
 * signal its block runs to (signals in between are passed over, so a block
 * can span several), and the switch its home route head reads (anywhere on
 * the line ahead, or that switch's own position when the line never reaches
 * it). A link that no longer resolves leaves the signal unbound (red).</p>
 *
 * <p><b>Threads.</b> Block entities (server thread) only call {@link #touch},
 * {@link #remove} and read {@link Signal#result}. Everything else runs on the
 * simulator thread: {@link #track} from the vehicle mixin, {@link #tick} from
 * {@code simulator.run}. Timer clocks are WALL time: the simulator clock is
 * rewound by Instant Deploy.</p>
 */
public final class SignalEngine {
    public static final int RED = 0;
    public static final int YELLOW = 1;
    public static final int GREEN = 2;
    /** Lower-head value of a signal that has no lower head. */
    public static final int NONE = 3;

    public static final int KIND_AUTOMATIC = 0;
    public static final int KIND_HOME = 1;
    public static final int KIND_DWARF = 2;

    public static final int MODE_NONE = 0;
    public static final int MODE_GT = 1;
    public static final int MODE_ST = 2;

    public static final int MAX_SPEED_KMH = 160;
    public static final int MAX_SECTION = 400;
    /** A manual link that is not set ({@code BlockPos.asLong} of real coordinates never reaches it). */
    public static final long NO_LINK = Long.MIN_VALUE;
    /** How far a block may run when its end signal is linked by hand. */
    private static final double MAX_LINKED_BLOCK = 2_000.0;
    /** A station-timed train closes in to this far behind the tail of the train ahead. */
    private static final double CLOSE_IN_GAP = 8.0;
    /** A stopped train only creeps forward for at least this much room. */
    private static final double CLOSE_IN_MIN_STEP = 5.0;
    /** Debug counters for {@code /signalinfo}: station-timer permits granted, blocked-track answers loosened. */
    private static final java.util.concurrent.atomic.AtomicInteger PERMITS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger LOOSENED = new java.util.concurrent.atomic.AtomicInteger();
    /** Debug: vehicle ticks an automatic train was held short of a red block signal. */
    private static final java.util.concurrent.atomic.AtomicLong HELD = new java.util.concurrent.atomic.AtomicLong();

    /** A standing train (dwelling, or already waiting) is held by a red block signal this close ahead, metres. */
    private static final double STOPPED_HOLD = 15.0;
    public static final int PROBLEM_NO_TRACK = 1;
    public static final int PROBLEM_LINK_GONE = 2;
    public static final int PROBLEM_SAME_SPOT = 3;
    public static final int PROBLEM_NO_SIGNAL_AHEAD = 4;
    /**
     * A signal with no signal of ours ahead (and no linked block end) guards only this far: left to the full
     * search distance it would hold trains for anything within 1.5 km, which reads as "stuck at red".
     * {@code signals.openBlockMeters}, 400 by default. Track with no signals at all is never held by signals.
     */
    private static double openBlock() {
        return Math.max(50, Math.min(MAX_BLOCK, AddonServerConfig.get().signals.openBlockMeters));
    }

    private static final double BIND_RADIUS = 5.0;
    private static final double MAX_BLOCK = 1_500.0;
    private static final double LOOKAHEAD = MAX_SECTION + 350.0;
    /** A home signal only reports a switch this close ahead. */
    private static final double ROUTE_REACH = 150.0;
    private static final long TIMER_YELLOW_MILLIS = 2_500;
    /** Assumed braking rate for the automatic timed length, m/ms² (1 m/s²). */
    private static final double AUTO_DECELERATION = 1.0e-6;
    private static final long STALE_SIGNAL_MILLIS = 5_000;
    private static final long STALE_VEHICLE_MILLIS = 1_000;
    private static final long CLEAR_HOLD_MILLIS = 1_500;
    /**
     * Full re-bind of every signal (catches a NEW rail laid closer than the bound one): every 120 ticks of
     * {@link #tick} = 30 s. A signal whose own rail is gone (node or rail deleted) re-binds on the next tick.
     */
    private static final int REBIND_EVERY = 120;

    /** What a signal block asks for; immutable, swapped whole. */
    public record Config(int kind, int mode, int speedKmh, int sectionMeters,
                         double x, double y, double z, double travelX, double travelZ,
                         long trackA, long trackB, long endSignal, long switchNode) {
    }

    /** One signal block. */
    public static final class Signal {
        final long pos;
        volatile Config config;
        volatile boolean dirty = true;
        volatile long seenAt;
        /** Packed for the client, see {@link #pack}. */
        public volatile int result;
        /**
         * The block as walked last tick, for the brush overlay: node block positions (packed) from the bound rail's
         * entry node on, metres from that node where the block starts, and metres along the last rail where it ends.
         */
        public volatile long[] route = new long[0];
        public volatile double routeFrom;
        public volatile double routeTo;
        /** What is wrong with how the signal stands, for the overlay: one of the {@code PROBLEM_} codes, 0 = nothing. */
        public volatile int problem;

        // --- simulator thread only ---
        Rail rail;
        Position start;
        Position end;
        double along;
        /** Automatic binding: squared distance to the bound rail, and whether another track lies on its other side. */
        double bindDistance;
        boolean hasOtherSide;
        boolean sideKnown;
        /** Posted speed in m/ms and timed length in metres, resolved. */
        double speed;
        double section;
        long clearAfter;
        boolean occupied;
        /** A train in the block (the first found) and whether there is another one too. */
        long occupant;
        boolean occupantMany;
        boolean diverging;
        /** The switch ahead is still moving, or not yet set for the train that is coming. */
        boolean routeUnset;
        Signal next;
        long clearedAt;
        /** When the timer last went from held to cleared (0 = held): it steps up through yellow first. */
        long clearStart;
        /** The train that last cleared the timer: once it is in the block, the signal is red behind it. */
        long clearedBy;
        ObjectImmutableList<PathData> approachPath;
        int approachIndex;
        double approachDistance;
        long approachAt;

        Signal(long pos, Config config) {
            this.pos = pos;
            this.config = config;
        }
    }

    /** One vehicle as the signals see it; owned by its vehicle mixin. */
    public static final class Rec {
        final long id;
        Dim dim;
        ObjectImmutableList<PathData> path;
        int index;
        double head;
        double length;
        long seenAt;
        final List<Timing> timings = new ArrayList<>(2);
        long scan;
        /** Speed to hold right now (m/ms), {@code Double.MAX_VALUE} = none. */
        public double capNow = Double.MAX_VALUE;
        /** Speed to brake to for a timed stretch ahead (m/ms), -1 = none. */
        public double capAhead = -1;
        /** A manual driver passed a timer at red: emergency brake until stopped. */
        public boolean trip;
        /** Distance from the front to the nearest red block signal ahead that holds this train, -1 = none. */
        double redAt = -1;
        /** That signal, and how far ahead it was, last tick (passing it red trips a manual driver). */
        Signal redSignal;
        double redDistance;
        /** Station-timer close-in permit: on this path, up to this path distance, at this speed (m/ms); none if null. */
        ObjectImmutableList<PathData> permitPath;
        double permitTo;
        double permitSpeed;

        Rec(long id) {
            this.id = id;
        }
    }

    private static final class Timing {
        final Signal signal;
        final long entered;
        double distance;
        long scan;

        Timing(Signal signal, long entered) {
            this.signal = signal;
            this.entered = entered;
        }
    }

    private static final class Dim {
        volatile boolean active;
        IdentityHashMap<Rail, List<Signal>> byRail = new IdentityHashMap<>();
        final HashMap<Long, Rec> recs = new HashMap<>();
        /** Where the trains were at the last {@link #tick} (simulator thread only). */
        IdentityHashMap<Rail, List<Occ>> occupied = new IdentityHashMap<>();
        int calls;
    }

    private record Occ(Position start, double from, double to, long id) {
    }

    private static final Map<String, Map<Long, Signal>> SIGNALS = new ConcurrentHashMap<>();
    private static final Map<String, Dim> DIMS = new ConcurrentHashMap<>();

    private SignalEngine() {
    }

    // ------------------------------------------------------------ server thread

    /** Registers the signal block (or refreshes it) and returns its live record. */
    public static Signal touch(String dimension, long pos, Config config) {
        Map<Long, Signal> map = SIGNALS.computeIfAbsent(dimension, key -> new ConcurrentHashMap<>());
        Signal signal = map.get(pos);
        if (signal == null) {
            signal = new Signal(pos, config);
            map.put(pos, signal);
        } else if (!config.equals(signal.config)) {
            signal.config = config;
            signal.dirty = true;
        }
        signal.seenAt = System.currentTimeMillis();
        return signal;
    }

    public static void remove(String dimension, long pos) {
        Map<Long, Signal> map = SIGNALS.get(dimension);
        if (map != null) {
            map.remove(pos);
        }
    }

    public static boolean hasSignals(String dimension) {
        Map<Long, Signal> map = SIGNALS.get(dimension);
        return map != null && !map.isEmpty() || DIMS.containsKey(dimension);
    }

    public static void clear() {
        SIGNALS.clear();
        DIMS.clear();
    }

    /** One line for {@code /signalinfo}: binding, timing and aspect (read without locking; debug only). */
    public static String describe(String dimension, long pos) {
        Map<Long, Signal> map = SIGNALS.get(dimension);
        Signal signal = map == null ? null : map.get(pos);
        if (signal == null) {
            return "not registered";
        }
        Config config = signal.config;
        String links = (config.trackA() != NO_LINK ? " [track linked]" : "")
                + (config.endSignal() != NO_LINK ? " [block end linked]" : "")
                + (config.switchNode() != NO_LINK ? " [switch linked]" : "");
        if (signal.rail == null) {
            return config.trackA() != NO_LINK ? "linked track not found (rail removed?)" + links
                    : "no rail within " + (int) BIND_RADIUS + " blocks in its direction" + links;
        }
        int result = signal.result;
        String[] names = {"red", "yellow", "green", "-"};
        return String.format("rail %s at %.1f m, %s%s%s, block %s%s, timer %.0f km/h over %.0f m clears after %.1f s",
                signal.rail.getHexId(), signal.along, names[top(result)],
                bottom(result) == NONE ? "" : " over " + names[bottom(result)], lunar(result) ? " +lunar" : "",
                signal.occupied ? "occupied" : "clear", signal.diverging ? " (diverging)" : "",
                signal.speed * 3600, signal.section, signal.clearAfter / 1000.0) + links;
    }

    /** For {@code /signalinfo} with no position: how many trains the signals are following, and where a few are. */
    public static String describeTrains(String dimension) {
        Dim dim = DIMS.get(dimension);
        if (dim == null) {
            return "no signals bound in this dimension";
        }
        StringBuilder line = new StringBuilder(dim.recs.size() + " trains followed, ST permits " + PERMITS.get()
                + ", close-in " + LOOSENED.get() + ", red holds " + HELD.get() + ", " + CurveSpeed.summary());
        int shown = 0;
        try {
            for (Rec rec : new ArrayList<>(dim.recs.values())) {
                ObjectImmutableList<PathData> path = rec.path;
                if (path == null || rec.index < 0 || rec.index >= path.size() || shown >= 6) {
                    continue;
                }
                PathData pathData = path.get(rec.index);
                Position at = entry(pathData);
                Position to = exit(pathData);
                line.append(String.format(" | %d,%d,%d -> %d,%d,%d", at.getX(), at.getY(), at.getZ(), to.getX(), to.getY(), to.getZ()));
                shown++;
            }
        } catch (RuntimeException ignored) {
            // read from another thread; a torn read only costs this debug line
        }
        return line.toString();
    }

    /** Debug: is this train held by a red block signal, and how far ahead (simulator thread). */
    /** How far ahead the vehicle's nearest red block signal is (-1 = none), as of its last tick. */
    public static double redAhead(String dimension, long id) {
        Dim dim = DIMS.get(dimension);
        Rec rec = dim == null ? null : dim.recs.get(id);
        return rec == null || rec.redAt < 0 || !AddonServerConfig.get().signals.enforceBlocks ? -1 : rec.redAt;
    }

    static String why(String dimension, long id) {
        Dim dim = DIMS.get(dimension);
        Rec rec = dim == null ? null : dim.recs.get(id);
        return rec == null || rec.redAt < 0 ? "" : String.format(", red signal %.0f m ahead", rec.redAt);
    }

    public static int pack(int top, int bottom, boolean lunar, boolean bound, int speedKmh) {
        return top | bottom << 2 | (lunar ? 1 << 4 : 0) | (bound ? 1 << 5 : 0) | speedKmh << 8;
    }

    public static int top(int result) {
        return result & 3;
    }

    public static int bottom(int result) {
        return result >> 2 & 3;
    }

    public static boolean lunar(int result) {
        return (result >> 4 & 1) != 0;
    }

    public static boolean bound(int result) {
        return (result >> 5 & 1) != 0;
    }

    public static int speedKmh(int result) {
        return result >> 8 & 0xFFF;
    }

    // --------------------------------------------------------- simulator thread

    /**
     * Called for every vehicle on its route, every simulation tick, before it
     * moves. Returns the vehicle's record (kept by the mixin), or null when the
     * dimension has no signals.
     */
    public static Rec track(Rec rec, long id, VehicleExtraData extra, double railProgress, double speed,
                            Data data, int index) {
        if (!(data instanceof Simulator simulator)) {
            return null;
        }
        Dim dim = DIMS.get(simulator.dimension);
        if (dim == null || !dim.active) {
            return null;
        }
        if (rec == null) {
            rec = new Rec(id);
        }
        if (rec.dim != dim || dim.recs.get(id) != rec) {
            rec.dim = dim;
            dim.recs.put(id, rec);
            rec.timings.clear();
        }
        long now = System.currentTimeMillis();
        ObjectImmutableList<PathData> path = extra.immutablePath;
        rec.path = path;
        rec.index = index;
        rec.head = railProgress;
        rec.length = extra.getTotalVehicleLength();
        rec.seenAt = now;
        rec.capNow = Double.MAX_VALUE;
        rec.capAhead = -1;
        rec.redAt = -1;
        rec.scan++;

        AddonServerConfig.Signals settings = AddonServerConfig.get().signals;
        boolean manual = extra.getIsCurrentlyManual();
        boolean enforce = settings.enforceTimers && !manual;
        boolean blocks = settings.enforceBlocks;
        double deceleration = Math.max(1.0e-7, extra.getDeceleration());
        Signal lastRed = rec.redSignal;
        boolean lastRedAhead = false;
        Signal nearestRed = null;

        for (int i = Math.max(0, index); i < path.size(); i++) {
            PathData pathData = path.get(i);
            double startDistance = pathData.getStartDistance();
            if (startDistance - railProgress > LOOKAHEAD) {
                break;
            }
            List<Signal> list = dim.byRail.get(pathData.getRail());
            if (list == null) {
                continue;
            }
            Position entry = entry(pathData);
            for (int k = 0; k < list.size(); k++) {
                Signal signal = list.get(k);
                if (!signal.start.equals(entry)) {
                    continue;
                }
                double distance = startDistance + signal.along - railProgress;
                if (distance <= 0) {
                    continue;
                }
                if (signal == lastRed) {
                    lastRedAhead = true;
                }
                if (blocks && holds(signal, rec.id) && (rec.redAt < 0 || distance < rec.redAt)) {
                    rec.redAt = distance;
                    nearestRed = signal;
                }
                if (now - signal.approachAt > 500 || distance <= signal.approachDistance + 1) {
                    signal.approachPath = path;
                    signal.approachIndex = i;
                    signal.approachDistance = distance;
                    signal.approachAt = now;
                }
                int mode = signal.config.mode();
                if (mode == MODE_NONE || signal.speed <= 0) {
                    continue;
                }
                if (distance <= signal.section) {
                    Timing timing = timing(rec, signal, now);
                    timing.distance = distance;
                    timing.scan = rec.scan;
                    if (now - timing.entered >= signal.clearAfter) {
                        signal.clearedAt = now;
                        signal.clearedBy = rec.id;
                        if (mode == MODE_ST && signal.occupied && rec.permitPath != path) {
                            grantPermit(rec, dim, path, i, startDistance + signal.along, signal.speed);
                        }
                    }
                    if (enforce) {
                        rec.capNow = Math.min(rec.capNow, signal.speed);
                    }
                } else if (enforce && speed > signal.speed) {
                    double braking = (speed * speed - signal.speed * signal.speed) / (2 * deceleration);
                    if (distance - signal.section <= braking + speed * 150) {
                        rec.capAhead = rec.capAhead < 0 ? signal.speed : Math.min(rec.capAhead, signal.speed);
                    }
                }
            }
        }

        // Passing a red block signal: a manual driver is tripped (an automatic train never gets there).
        if (lastRed != null && !lastRedAhead && rec.redDistance < 15 && manual && settings.tripManual && speed > 0) {
            rec.trip = true;
        }
        rec.redSignal = nearestRed;
        rec.redDistance = rec.redAt;

        // A close-in permit lasts until the front reaches its end (or the train gets a new path).
        if (rec.permitPath != null) {
            if (rec.permitPath != path || railProgress >= rec.permitTo) {
                rec.permitPath = null;
            } else if (enforce) {
                rec.capNow = Math.min(rec.capNow, rec.permitSpeed);
            }
        }

        // A timing that was not seen this tick is a signal the front has passed.
        if (!rec.timings.isEmpty()) {
            Iterator<Timing> iterator = rec.timings.iterator();
            while (iterator.hasNext()) {
                Timing timing = iterator.next();
                if (timing.scan == rec.scan) {
                    continue;
                }
                iterator.remove();
                boolean passed = timing.distance < 15;
                if (passed && manual && settings.tripManual && now - timing.entered < timing.signal.clearAfter) {
                    rec.trip = true;
                }
            }
        }
        return rec;
    }

    /** The permit runs from the station timer to the next signal of ours on the path (or a block's length). */
    private static void grantPermit(Rec rec, Dim dim, ObjectImmutableList<PathData> path, int index, double at, double speed) {
        double to = at + MAX_BLOCK;
        for (int i = index; i < path.size(); i++) {
            PathData pathData = path.get(i);
            double startDistance = pathData.getStartDistance();
            if (startDistance > to) {
                break;
            }
            List<Signal> list = dim.byRail.get(pathData.getRail());
            if (list == null) {
                continue;
            }
            Position entry = entry(pathData);
            for (int k = 0; k < list.size(); k++) {
                Signal other = list.get(k);
                double abs = startDistance + other.along;
                if (other.start.equals(entry) && abs > at + 0.5 && abs < to) {
                    to = abs;
                }
            }
        }
        PERMITS.incrementAndGet();
        rec.permitPath = path;
        rec.permitTo = to;
        rec.permitSpeed = speed;
    }

    /**
     * MTR's "track blocked {@code original} metres ahead" ({@code < 0} = clear) for a train holding a
     * station-timer permit: further, up to {@link #CLOSE_IN_GAP} behind the train ahead or the permit's end.
     * Only ever loosens a block that is a TRAIN inside the permit; a red MTR section with no train in it, or
     * no permit, is left alone. Stopped trains get "clear" only when there is real room to creep.
     */
    public static double closeIn(Rec rec, double head, boolean stopped, double original) {
        if (rec == null || original < 0 || rec.permitPath == null || rec.path != rec.permitPath || rec.dim == null) {
            return original;
        }
        ObjectImmutableList<PathData> path = rec.path;
        IdentityHashMap<Rail, List<Occ>> occupied = rec.dim.occupied;
        double leader = Double.MAX_VALUE;
        for (int i = Math.max(0, rec.index); i < path.size() && leader == Double.MAX_VALUE; i++) {
            PathData pathData = path.get(i);
            double startDistance = pathData.getStartDistance();
            if (startDistance > rec.permitTo) {
                break;
            }
            List<Occ> trains = occupied.get(pathData.getRail());
            if (trains == null) {
                continue;
            }
            Position entry = entry(pathData);
            double length = pathData.getEndDistance() - startDistance;
            for (int k = 0; k < trains.size(); k++) {
                Occ occ = trains.get(k);
                if (occ.id() == rec.id) {
                    continue;
                }
                double tail = startDistance + (occ.start().equals(entry) ? occ.from() : length - occ.to());
                if (tail > head + 0.5) {
                    leader = Math.min(leader, tail);
                }
            }
        }
        if (leader == Double.MAX_VALUE || leader > rec.permitTo + 50) {
            return original; // whatever MTR stops it for is not a train it may close in on
        }
        double target = Math.min(leader - CLOSE_IN_GAP, rec.permitTo) - head;
        if (target <= original) {
            return original;
        }
        if (stopped) {
            if (target < CLOSE_IN_MIN_STEP) {
                return original;
            }
            LOOSENED.incrementAndGet();
            return -1;
        }
        LOOSENED.incrementAndGet();
        return Math.max(0, target);
    }

    /**
     * Does this signal hold the train {@code id} as a red BLOCK signal: bound, another train in its block,
     * and not a station timer (that one lets a timed train in on a close-in permit)? Timer reds are speed
     * checks (the train is held to the posted speed instead) and a home signal whose switch is not set yet
     * is left to the switch lock, which stops the train at the points.
     */
    private static boolean holds(Signal signal, long id) {
        if (signal.rail == null || signal.config.mode() == MODE_ST) {
            return false;
        }
        return signal.occupied && (signal.occupant != id || signal.occupantMany) || roomTaken(signal, id);
    }

    /** {@code signals.clearBlocks} clamped to 0..3. */
    public static int clearBlocks() {
        return Math.max(0, Math.min(3, AddonServerConfig.get().signals.clearBlocks));
    }

    /**
     * Is a train (other than {@code id}; 0 = any) in one of the blocks that must stay empty beyond this signal's
     * own block: the next {@code signals.clearBlocks} blocks down the line?
     */
    private static boolean roomTaken(Signal signal, long id) {
        Signal ahead = signal.next;
        for (int i = clearBlocks(); i > 0 && ahead != null && ahead != signal; i--) {
            if (ahead.rail != null && ahead.occupied && (id == 0 || ahead.occupant != id || ahead.occupantMany)) {
                return true;
            }
            ahead = ahead.next;
        }
        return false;
    }

    /**
     * MTR's "track blocked {@code original} metres ahead" ({@code < 0} = clear), tightened so an automatic
     * train stops a metre short of a red block signal ({@link #holds}). Manual trains are not held (they are
     * tripped when they pass one, {@link #track}). A standing train is only kept standing by a red right in
     * front of it ({@link #STOPPED_HOLD}).
     */
    public static double stopAtRed(Rec rec, boolean manual, boolean stopped, double original) {
        if (rec == null || rec.redAt < 0 || manual) {
            return original;
        }
        // MTR asks a STOPPED train "is anything blocked ahead at all" and keeps it standing on any answer but
        // clear. A red further off must not do that (the train would wait a whole clear block short of it, at a
        // signal showing green or yellow): it starts, runs up to the red and stops there.
        if (stopped && rec.redAt > STOPPED_HOLD) {
            return original;
        }
        double blocked = Math.max(0, rec.redAt - 1);
        if (original < 0 || blocked < original) {
            HELD.incrementAndGet();
        }
        return original < 0 ? blocked : Math.min(original, blocked);
    }

    private static Timing timing(Rec rec, Signal signal, long now) {
        for (int i = 0; i < rec.timings.size(); i++) {
            Timing timing = rec.timings.get(i);
            if (timing.signal == signal) {
                return timing;
            }
        }
        Timing timing = new Timing(signal, now);
        rec.timings.add(timing);
        return timing;
    }

    /** Binds signals to rails and works out every aspect. A few times a second, inside {@code simulator.run}. */
    public static void tick(Simulator simulator) {
        Map<Long, Signal> signals = SIGNALS.get(simulator.dimension);
        if (signals == null || signals.isEmpty() || !AddonServerConfig.get().signals.enabled) {
            Dim gone = DIMS.remove(simulator.dimension);
            if (gone != null) {
                gone.active = false;
            }
            return;
        }
        Dim dim = DIMS.computeIfAbsent(simulator.dimension, key -> new Dim());
        long now = System.currentTimeMillis();
        boolean rebindAll = dim.calls++ % REBIND_EVERY == 0;
        boolean changed = false;

        Iterator<Signal> iterator = signals.values().iterator();
        while (iterator.hasNext()) {
            Signal signal = iterator.next();
            if (now - signal.seenAt > STALE_SIGNAL_MILLIS) {
                iterator.remove();
                changed = true;
                continue;
            }
            if (signal.dirty || rebindAll || signal.rail != null && !stillThere(simulator, signal)) {
                signal.dirty = false;
                Rail before = signal.rail;
                Position startBefore = signal.start;
                bind(simulator, signal, signals.values());
                changed |= before != signal.rail || startBefore != signal.start
                        && (startBefore == null || !startBefore.equals(signal.start));
                changed |= rebindAll;
            }
        }
        if (changed) {
            IdentityHashMap<Rail, List<Signal>> byRail = new IdentityHashMap<>();
            for (Signal signal : signals.values()) {
                if (signal.rail != null) {
                    byRail.computeIfAbsent(signal.rail, key -> new ArrayList<>(2)).add(signal);
                }
            }
            dim.byRail = byRail;
        }
        dim.active = !dim.byRail.isEmpty();

        // Where the trains are.
        IdentityHashMap<Rail, List<Occ>> occupied = new IdentityHashMap<>();
        Iterator<Rec> recs = dim.recs.values().iterator();
        while (recs.hasNext()) {
            Rec rec = recs.next();
            if (now - rec.seenAt > STALE_VEHICLE_MILLIS || rec.path == null) {
                recs.remove();
                continue;
            }
            double tail = rec.head - rec.length;
            for (int i = Math.min(rec.index, rec.path.size() - 1); i >= 0; i--) {
                PathData pathData = rec.path.get(i);
                double startDistance = pathData.getStartDistance();
                double endDistance = pathData.getEndDistance();
                if (endDistance < tail) {
                    break;
                }
                if (startDistance > rec.head) {
                    continue;
                }
                occupied.computeIfAbsent(pathData.getRail(), key -> new ArrayList<>(2)).add(new Occ(
                        entry(pathData),
                        Math.max(tail, startDistance) - startDistance,
                        Math.min(rec.head, endDistance) - startDistance, rec.id));
            }
        }

        dim.occupied = occupied;
        for (Signal signal : signals.values()) {
            if (signal.rail != null) {
                walk(simulator, dim, signal, occupied, now);
            }
        }
        for (Signal signal : signals.values()) {
            signal.result = aspect(signal, now);
            signal.problem = problem(dim, signal);
        }
    }

    /** What the overlay should warn about (the signal still works as well as it can). */
    private static int problem(Dim dim, Signal signal) {
        Config config = signal.config;
        if (signal.rail == null) {
            return config.trackA() != NO_LINK && config.trackB() != NO_LINK ? PROBLEM_LINK_GONE : PROBLEM_NO_TRACK;
        }
        List<Signal> here = dim.byRail.get(signal.rail);
        if (here != null) {
            for (int i = 0; i < here.size(); i++) {
                Signal other = here.get(i);
                if (other != signal && other.start != null && other.start.equals(signal.start)
                        && Math.abs(other.along - signal.along) < 1.0) {
                    return PROBLEM_SAME_SPOT;
                }
            }
        }
        return signal.next == null && config.endSignal() == NO_LINK ? PROBLEM_NO_SIGNAL_AHEAD : 0;
    }

    private static int aspect(Signal signal, long now) {
        Config config = signal.config;
        if (signal.rail == null) {
            return pack(RED, config.kind() == KIND_HOME ? RED : NONE, false, false, 0);
        }
        // Yellow = the next signal shows red (a train in its block, a timer still timing, points not set).
        Signal next = signal.next;
        int block = signal.occupied || roomTaken(signal, 0) ? RED : next != null && (next.occupied || bound(next.result) && top(next.result) == RED) ? YELLOW : GREEN;
        boolean cleared = now - signal.clearedAt < CLEAR_HOLD_MILLIS;
        if (cleared && signal.occupied && !signal.occupantMany && signal.occupant == signal.clearedBy) {
            // The train it cleared for has passed: red behind it straight away.
            cleared = false;
        }
        if (!cleared) {
            signal.clearStart = 0;
        } else if (signal.clearStart == 0) {
            signal.clearStart = now;
        }
        // A timer that has just cleared shows yellow before green: red, yellow, green - never straight to green.
        int stepped = cleared && now - signal.clearStart < TIMER_YELLOW_MILLIS ? Math.min(block, YELLOW) : block;
        int top = block;
        boolean lunar = false;
        if (config.mode() == MODE_GT) {
            top = cleared ? stepped : RED;
            lunar = cleared && block != RED;
        } else if (config.mode() == MODE_ST) {
            top = !cleared ? RED : block == RED ? YELLOW : stepped;
            lunar = cleared;
        }
        int bottom = NONE;
        if (signal.routeUnset) {
            // The points ahead hold the train coming until they are set for it: show that, whatever the kind.
            top = RED;
            lunar = false;
        }
        if (config.kind() == KIND_HOME) {
            bottom = top == RED ? RED : signal.diverging ? YELLOW : GREEN;
        }
        int shown = config.mode() == MODE_NONE ? 0
                : (int) Math.round(signal.speed * 3_600_000.0 / 1000.0);
        return pack(top, bottom, lunar, true, Math.min(0xFFF, shown));
    }

    /** False once the signal's rail was removed (or replaced) in MTR: one map lookup, cheap enough every tick. */
    private static boolean stillThere(Simulator simulator, Signal signal) {
        Object2ObjectOpenHashMap<Position, Rail> exits = simulator.positionsToRail.get(signal.start);
        return exits != null && exits.get(signal.end) == signal.rail;
    }

    /** Finds the signal's rail and its place on it: the linked rail if there is one, else the nearest. */
    private static void bind(Simulator simulator, Signal signal, java.util.Collection<Signal> all) {
        Config config = signal.config;
        Best best = new Best();
        if (config.trackA() != NO_LINK && config.trackB() != NO_LINK) {
            // Linked by hand: only that rail, any distance; the travel test still picks which way it runs.
            Position a = position(config.trackA());
            Position b = position(config.trackB());
            best.distance = Double.MAX_VALUE;
            Rail rail = railBetween(simulator, a, b);
            if (rail != null) {
                consider(best, config, rail, a, b, Double.MAX_VALUE, false);
                consider(best, config, rail, b, a, Double.MAX_VALUE, false);
                if (best.rail == null) {
                    // The lenses look along neither way of the rail (a crossing, a signal far off): trust the link.
                    consider(best, config, rail, a, b, Double.MAX_VALUE, true);
                }
            }
        } else {
            // Every rail in reach (its nearest point each), nearest first.
            List<Best> found = new ArrayList<>(4);
            Position near = new Position((long) Math.floor(config.x()), (long) Math.floor(config.y()),
                    (long) Math.floor(config.z()));
            for (Map.Entry<Position, Object2ObjectOpenHashMap<Position, Rail>> from : simulator.positionsToRail.entrySet()) {
                for (Map.Entry<Position, Rail> to : from.getValue().entrySet()) {
                    Rail rail = to.getValue();
                    if (rail.closeTo(near, BIND_RADIUS + 1)) {
                        Best one = new Best();
                        one.distance = BIND_RADIUS * BIND_RADIUS;
                        consider(one, config, rail, from.getKey(), to.getKey(), 6, false);
                        if (one.rail != null) {
                            found.add(one);
                        }
                    }
                }
            }
            found.sort(java.util.Comparator.comparingDouble(one -> one.distance));
            best = found.isEmpty() ? best : found.get(0);
            // Two signals side by side (one each side of a track, between two tracks) would both take the track
            // between them. The one that has another track on its OTHER side takes that one instead; when both
            // have, the one standing further from the shared track does.
            Best other = null;
            if (best.rail != null) {
                Vector mine = point(best.rail, best.start, best.along);
                for (int i = 1; i < found.size() && other == null; i++) {
                    Best candidate = found.get(i);
                    Vector theirs = point(candidate.rail, candidate.start, candidate.along);
                    double ax = mine.x - config.x();
                    double az = mine.z - config.z();
                    double bx = theirs.x - config.x();
                    double bz = theirs.z - config.z();
                    if (ax * bx + az * bz < 0 && Math.hypot(theirs.x - mine.x, theirs.z - mine.z) > 1.5) {
                        other = candidate;
                    }
                }
            }
            signal.hasOtherSide = other != null;
            signal.sideKnown = true;
            signal.bindDistance = best.distance;
            if (best.rail != null) {
                for (Signal rival : all) {
                    if (rival == signal || rival.rail != best.rail || rival.start == null || !rival.start.equals(best.start)
                            || Math.abs(rival.along - best.along) > 4
                            || rival.config.trackA() != NO_LINK && rival.config.trackB() != NO_LINK) {
                        continue;
                    }
                    boolean rivalYields = rival.hasOtherSide && (!signal.hasOtherSide
                            || rival.bindDistance > signal.bindDistance + 0.01
                            || Math.abs(rival.bindDistance - signal.bindDistance) <= 0.01 && rival.pos > signal.pos);
                    if (!rival.sideKnown || rivalYields) {
                        rival.dirty = true; // it binds again next tick and moves over (or learns its sides)
                    } else if (other != null) {
                        best = other;
                        break;
                    }
                }
            }
        }
        Rail bestRail = best.rail;
        Position bestStart = best.start;
        Position bestEnd = best.end;
        double bestAlong = best.along;

        signal.rail = bestRail;
        signal.start = bestStart;
        signal.end = bestEnd;
        signal.along = bestAlong;
        if (bestRail == null) {
            signal.speed = 0;
            return;
        }
        double limit = bestRail.getSpeedLimitMetersPerMillisecond(bestStart);
        double posted = config.speedKmh() > 0 ? config.speedKmh() / 3600.0 : limit;
        signal.speed = limit > 0 ? Math.min(posted, limit) : posted;
        double automatic = limit * limit / (2 * AUTO_DECELERATION);
        signal.section = config.sectionMeters() > 0 ? config.sectionMeters()
                : Math.max(25, Math.min(200, automatic));
        long lead = Math.round(AddonServerConfig.get().signals.clearLeadSeconds * 1000.0);
        signal.clearAfter = signal.speed <= 0 ? 0 : Math.max(0, Math.round(signal.section / signal.speed) - lead);
    }

    /** The best binding found so far. */
    private static final class Best {
        Rail rail;
        Position start;
        Position end;
        double along;
        double distance;
    }

    /**
     * Samples a rail run from {@code start} and keeps the point nearest the signal where travel leaves its
     * lenses ({@code anyWay}: wherever it runs).
     */
    private static void consider(Best best, Config config, Rail rail, Position start, Position end, double maxDy,
                                 boolean anyWay) {
        RailMath math = rail.railMath;
        double length = math.getLength();
        boolean fromZero = fromZero(math, start);
        Vector previous = null;
        for (double s = 0; s <= length; s += 0.5) {
            Vector point = math.getPosition(fromZero ? s : length - s, false);
            double dx = point.x - config.x();
            double dy = point.y - config.y();
            double dz = point.z - config.z();
            double distance = dx * dx + dz * dz;
            if (distance < best.distance && Math.abs(dy) <= maxDy) {
                Vector ahead = math.getPosition(fromZero ? Math.min(length, s + 0.5) : Math.max(0, length - s - 0.5), false);
                Vector behind = previous == null ? point : previous;
                double tx = ahead.x - behind.x;
                double tz = ahead.z - behind.z;
                if (anyWay || tx * config.travelX() + tz * config.travelZ() > 0) {
                    best.distance = distance;
                    best.rail = rail;
                    best.start = start;
                    best.end = end;
                    best.along = s;
                }
            }
            previous = point;
        }
    }

    static Position position(long blockPos) {
        return new Position(net.minecraft.util.math.BlockPos.unpackLongX(blockPos),
                net.minecraft.util.math.BlockPos.unpackLongY(blockPos), net.minecraft.util.math.BlockPos.unpackLongZ(blockPos));
    }

    private static Rail railBetween(Simulator simulator, Position a, Position b) {
        Object2ObjectOpenHashMap<Position, Rail> exits = simulator.positionsToRail.get(a);
        return exits == null ? null : exits.get(b);
    }

    /**
     * The node a path segment is entered by. {@code getOrderedPosition1/2} are the two ends SORTED
     * (javap 4.0.1: position1 = reversePositions ? end : start), not in travel order.
     */
    static Position entry(PathData pathData) {
        return pathData.reversePositions ? pathData.getOrderedPosition2() : pathData.getOrderedPosition1();
    }

    static Position exit(PathData pathData) {
        return pathData.reversePositions ? pathData.getOrderedPosition1() : pathData.getOrderedPosition2();
    }

    static boolean fromZero(RailMath math, Position start) {
        Vector zero = math.getPosition(0, false);
        Vector far = math.getPosition(math.getLength(), false);
        double x = start.getX() + 0.5;
        double z = start.getZ() + 0.5;
        double a = (zero.x - x) * (zero.x - x) + (zero.z - z) * (zero.z - z) + (zero.y - start.getY()) * (zero.y - start.getY());
        double b = (far.x - x) * (far.x - x) + (far.z - z) * (far.z - z) + (far.y - start.getY()) * (far.y - start.getY());
        return a <= b;
    }

    /** Follows the track ahead of the signal to the next signal: occupied? which way are the points set? */
    private static void walk(Simulator simulator, Dim dim, Signal signal, IdentityHashMap<Rail, List<Occ>> occupied, long now) {
        boolean isOccupied = false;
        long occupant = 0;
        boolean occupantMany = false;
        boolean diverging = false;
        boolean switchSeen = false;
        boolean unset = false;
        Signal next = null;
        double openBlock = openBlock();
        boolean nearOccupied = false;
        long nearOccupant = 0;
        boolean nearMany = false;

        Config config = signal.config;
        long endLink = config.endSignal();
        Position switchLink = config.switchNode() == NO_LINK ? null : position(config.switchNode());
        double maxBlock = endLink == NO_LINK ? MAX_BLOCK : MAX_LINKED_BLOCK;
        ObjectImmutableList<PathData> path = now - signal.approachAt < 1_000 ? signal.approachPath : null;
        int pathIndex = signal.approachIndex;

        Rail rail = signal.rail;
        Position a = signal.start;
        Position b = signal.end;
        double from = signal.along;
        double walked = 0;
        List<Position> nodes = new ArrayList<>(8);
        nodes.add(a);
        double lastTo = from;

        for (int step = 0; step < (endLink == NO_LINK ? 120 : 160) && rail != null; step++) {
            double length = rail.railMath.getLength();
            double to = length;
            nodes.add(b);
            List<Signal> here = dim.byRail.get(rail);
            if (here != null) {
                for (int i = 0; i < here.size(); i++) {
                    Signal other = here.get(i);
                    if (other != signal && (endLink == NO_LINK || other.pos == endLink)
                            && other.start.equals(a) && other.along > from + 0.5 && other.along < to) {
                        to = other.along;
                        next = other;
                    }
                }
            }
            List<Occ> trains = occupied.get(rail);
            if (trains != null) {
                for (int i = 0; i < trains.size(); i++) {
                    Occ occ = trains.get(i);
                    double f = occ.start().equals(a) ? occ.from() : length - occ.to();
                    double t = occ.start().equals(a) ? occ.to() : length - occ.from();
                    if (t > from && f < to) {
                        if (!isOccupied) {
                            occupant = occ.id();
                        } else if (occ.id() != occupant) {
                            occupantMany = true;
                        }
                        isOccupied = true;
                        if (walked + Math.max(f, from) - from <= openBlock) {
                            if (!nearOccupied) {
                                nearOccupant = occ.id();
                            } else if (occ.id() != nearOccupant) {
                                nearMany = true;
                            }
                            nearOccupied = true;
                        }
                    }
                }
            }
            lastTo = to;
            if (next != null) {
                break;
            }
            walked += to - from;
            if (walked > maxBlock) {
                break;
            }

            Object2ObjectOpenHashMap<Position, Rail> exits = simulator.positionsToRail.get(b);
            if (exits == null) {
                break;
            }
            Vector node = point(rail, a, length);
            Vector before = point(rail, a, Math.max(0, length - 1));
            double inX = node.x - before.x;
            double inZ = node.z - before.z;

            Position straightKey = null;
            double straightDot = 0.2;
            int forward = 0;
            for (Map.Entry<Position, Rail> exit : exits.entrySet()) {
                if (exit.getKey().equals(a)) {
                    continue;
                }
                Rail candidate = exit.getValue();
                Vector out = point(candidate, b, Math.min(1, candidate.railMath.getLength()));
                double ox = out.x - node.x;
                double oz = out.z - node.z;
                double norm = Math.sqrt((ox * ox + oz * oz) * (inX * inX + inZ * inZ));
                double dot = norm < 1.0e-9 ? 0 : (ox * inX + oz * inZ) / norm;
                if (dot > 0.2) {
                    forward++;
                }
                if (dot > straightDot) {
                    straightDot = dot;
                    straightKey = exit.getKey();
                }
            }
            if (straightKey == null) {
                break;
            }
            Position chosen = straightKey;
            if (path != null && pathIndex + 1 < path.size()) {
                PathData following = path.get(pathIndex + 1);
                Position target = exit(following);
                if (entry(following).equals(b) && exits.get(target) == following.getRail()) {
                    chosen = target;
                    pathIndex++;
                } else {
                    path = null;
                }
            }
            if (forward >= 2 && !switchSeen && (switchLink == null ? walked <= ROUTE_REACH : switchLink.equals(b))) {
                switchSeen = true;
                diverging = !chosen.equals(straightKey);
                // With points running, the lower head shows where the switch really lies: red until it is
                // set (for the train coming, when there is one), then green = normal, yellow = diverging.
                PointsEngine.Points points = PointsEngine.facing(simulator, b, exits.get(chosen));
                if (points != null) {
                    if (path != null) {
                        unset = points.isMoving() || points.set() != exits.get(chosen);
                        diverging = points.diverging(exits.get(chosen));
                    } else {
                        unset = points.isMoving();
                        chosen = points.setEnd();
                        diverging = points.diverging();
                    }
                }
            }
            rail = exits.get(chosen);
            a = b;
            b = chosen;
            from = 0;
        }

        if (switchLink != null && !switchSeen) {
            // The linked switch is not on the line ahead (or past where the walk stopped): show how it lies.
            PointsEngine.Points points = PointsEngine.first(simulator, switchLink);
            if (points != null) {
                diverging = points.diverging();
                unset = points.isMoving();
            }
        }
        if (next == null && endLink == NO_LINK) {
            // No signal ahead: only what is close counts (fail-safe, flagged by the overlay).
            isOccupied = nearOccupied;
            occupant = nearOccupant;
            occupantMany = nearMany;
        }
        long[] route = new long[nodes.size()];
        for (int i = 0; i < route.length; i++) {
            Position node = nodes.get(i);
            route[i] = net.minecraft.util.math.BlockPos.asLong((int) node.getX(), (int) node.getY(), (int) node.getZ());
        }
        signal.routeFrom = signal.along;
        signal.routeTo = lastTo;
        signal.route = route;
        signal.occupied = isOccupied;
        signal.occupant = occupant;
        signal.occupantMany = occupantMany;
        signal.diverging = diverging;
        signal.routeUnset = unset;
        signal.next = next;
    }

    /** The point {@code s} metres along the rail, measured from the node {@code start}. */
    public static Vector point(Rail rail, Position start, double s) {
        RailMath math = rail.railMath;
        return math.getPosition(fromZero(math, start) ? s : math.getLength() - s, false);
    }
}
