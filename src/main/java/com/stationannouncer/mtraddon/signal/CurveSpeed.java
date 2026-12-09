package com.stationannouncer.mtraddon.signal;

import com.stationannouncer.mtr.track.TrackRails;
import com.stationannouncer.mtraddon.AddonServerConfig;
import com.stationannouncer.track.TrackKey;
import com.stationannouncer.track.TrackProfile;
import com.stationannouncer.track.TrackRegistry;
import org.mtr.core.data.Data;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.tool.Angle;
import org.mtr.libraries.it.unimi.dsi.fastutil.doubles.DoubleDoubleImmutablePair;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * <b>Curve and switch speeds.</b> Every rail gets a limit from its own tightest radius,
 * {@code v = sqrt(a × r)} with {@code a} = the allowed sideways acceleration plus what the rail's cant (tilt, from the
 * track editor) takes up, rounded down to 5 km/h and never below {@code curves.minKmh}. A switch's diverging track is
 * a curve like any other (plus an optional cap). Automatic trains brake for a limit ahead in time and, with
 * {@code holdUntilClear}, keep the lowest limit under ANY part of the train until the tail is past it, the rail's own
 * MTR speed limit included. Manual drivers are held to it by MTR's own max-manual-speed brake (VehicleCurveSpeedMixin).
 *
 * <p><b>Threads:</b> the limit cache is shared (simulator threads and the client HUD) and synchronized; it is
 * dropped every 30 s and whenever the settings change, so edited rails pick up new limits.</p>
 */
public final class CurveSpeed {
    /** No limit. */
    public static final double NONE = Double.MAX_VALUE;
    private static final double G = 9.81;
    /** m/ms per km/h. */
    private static final double KMH = 1 / 3600.0;

    /** Per vehicle, recomputed every tick (simulator thread). */
    public static final class Rec {
        /** Speed to run at now (m/ms): the lowest limit under the train. */
        public double capNow = NONE;
        /** Speed to brake to for a curve ahead (m/ms), -1 = none. */
        public double capAhead = -1;
        /** Fastest speed from which every curve ahead can still be reached at its limit by braking (m/ms). */
        public double allowed = NONE;
    }

    /** Settings a client uses for its HUD (sent by the server; these defaults until then). */
    public record Settings(boolean enabled, double lateralAccel, int minKmh, int divergingKmh) {
        public static Settings of(AddonServerConfig.Curves curves) {
            return new Settings(curves.enabled, curves.lateralAccel, curves.minKmh, curves.divergingKmh);
        }
    }

    private static final Map<Rail, Double> CACHE = new IdentityHashMap<>();
    private static long cachedAt;
    private static Settings cachedFor;

    private CurveSpeed() {
    }

    /** Every simulation tick, before the vehicle moves. Null when curve speeds are off. */
    /** For /signalinfo: train-ticks held to a curve limit, and the worst speed over it seen (km/h x 10). */
    private static final java.util.concurrent.atomic.AtomicLong LIMITED = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong WORST_OVER = new java.util.concurrent.atomic.AtomicLong();

    private static final java.util.concurrent.atomic.AtomicLong OVER5 = new java.util.concurrent.atomic.AtomicLong();

    public static String summary() {
        return "curve-limited ticks " + LIMITED.get() + " (" + OVER5.get() + " over by 5+ km/h), worst over "
                + WORST_OVER.get() / 10.0 + " km/h";
    }

    public static Rec track(Rec rec, VehicleExtraData extra, double railProgress, double speed, Data data, int index) {
        AddonServerConfig.Curves curves = AddonServerConfig.get().curves;
        if (!curves.enabled || index < 0) {
            return null;
        }
        Settings settings = Settings.of(curves);
        if (rec == null) {
            rec = new Rec();
        }
        ObjectImmutableList<PathData> path = extra.immutablePath;
        rec.capNow = NONE;
        rec.capAhead = -1;
        rec.allowed = NONE;
        if (index >= path.size()) {
            return rec;
        }

        // Under the train: from the head back to the tail (or the head's own segment alone).
        double tail = railProgress - (curves.holdUntilClear ? extra.getTotalVehicleLength() : 0);
        for (int i = index; i >= 0; i--) {
            PathData pathData = path.get(i);
            if (i < index && pathData.getEndDistance() <= tail) {
                break;
            }
            double limit = limit(pathData.getRail(), data, settings);
            if (i < index) {
                // The rail's own limit is held until the tail has left it too.
                double own = pathData.getSpeedLimitMetersPerMillisecond();
                if (own > 0) {
                    limit = Math.min(limit, own);
                }
            }
            rec.capNow = Math.min(rec.capNow, limit);
        }
        if (rec.capNow < NONE && !extra.getIsCurrentlyManual()) {
            LIMITED.incrementAndGet();
            // A train is allowed a tick or two to brake down onto a limit that has just appeared under it.
            long over = Math.round((speed - rec.capNow) * 36_000);
            if (over > 0) {
                WORST_OVER.accumulateAndGet(over, Math::max);
            }
            if (over > 50) {
                OVER5.incrementAndGet();
            }
        }

        // Ahead: brake in time for a slower curve.
        double deceleration = Math.max(1.0e-7, extra.getDeceleration());
        double reach = 0.5 * speed * speed / deceleration + speed * 200 + 1;
        for (int i = index + 1; i < path.size(); i++) {
            PathData pathData = path.get(i);
            double distance = pathData.getStartDistance() - railProgress;
            if (distance > reach) {
                break;
            }
            double limit = limit(pathData.getRail(), data, settings);
            if (limit < NONE) {
                // The fastest speed from which the train can still brake to that limit by the curve.
                rec.allowed = Math.min(rec.allowed, Math.sqrt(limit * limit + 2 * deceleration * Math.max(0, distance)));
            }
            if (limit < speed && distance <= 0.5 * (speed * speed - limit * limit) / deceleration + speed * 100) {
                rec.capAhead = rec.capAhead < 0 ? limit : Math.min(rec.capAhead, limit);
            }
        }
        return rec;
    }

    /** This rail's curve limit in m/ms, {@link #NONE} for a straight (or gentle) one. */
    public static double limit(Rail rail, Data data, Settings settings) {
        if (rail == null || !settings.enabled()) {
            return NONE;
        }
        synchronized (CACHE) {
            long now = System.currentTimeMillis();
            if (now - cachedAt > 30_000 || !settings.equals(cachedFor) || CACHE.size() > 100_000) {
                CACHE.clear();
                cachedAt = now;
                cachedFor = settings;
            }
            Double cached = CACHE.get(rail);
            if (cached != null) {
                return cached;
            }
        }
        double limit = compute(rail, data, settings);
        synchronized (CACHE) {
            CACHE.put(rail, limit);
        }
        return limit;
    }

    /** km/h for display, 0 = no limit. */
    public static int limitKmh(Rail rail, Data data, Settings settings) {
        double limit = limit(rail, data, settings);
        return limit >= NONE ? 0 : (int) Math.round(limit / KMH);
    }

    private static double compute(Rail rail, Data data, Settings settings) {
        double kmh = Double.MAX_VALUE;
        DoubleDoubleImmutablePair radii = rail.railMath.getHorizontalRadii();
        double radius = smallest(radii.leftDouble(), radii.rightDouble());
        if (radius > 0) {
            double accel = Math.max(0.05, settings.lateralAccel()) + G * Math.sin(Math.toRadians(cant(rail)));
            kmh = Math.sqrt(accel * radius) * 3.6;
        }
        if (settings.divergingKmh() > 0 && isDiverging(rail, data)) {
            kmh = Math.min(kmh, settings.divergingKmh());
        }
        if (kmh >= 1000) {
            return NONE;
        }
        kmh = Math.max(settings.minKmh(), Math.floor(kmh / 5) * 5);
        return kmh * KMH;
    }

    private static double smallest(double a, double b) {
        if (a <= 0) {
            return b;
        }
        return b <= 0 ? a : Math.min(a, b);
    }

    /** The smallest cant on the rail (degrees, from the track editor's tilt), 0 for none. */
    private static double cant(Rail rail) {
        try {
            Position[] nodes = TrackRails.canonicalNodes(rail);
            TrackProfile profile = TrackRegistry.lookup(TrackKey.of(nodes[0].getX(), nodes[0].getY(), nodes[0].getZ(),
                    nodes[1].getX(), nodes[1].getY(), nodes[1].getZ()), false);
            if (profile == null) {
                profile = TrackRegistry.lookup(TrackKey.of(nodes[0].getX(), nodes[0].getY(), nodes[0].getZ(),
                        nodes[1].getX(), nodes[1].getY(), nodes[1].getZ()), true);
            }
            if (profile == null || !profile.hasTilt()) {
                return 0;
            }
            double least = Math.min(Math.abs(profile.tiltA), Math.abs(profile.tiltB));
            for (TrackProfile.TiltPoint point : profile.tilts) {
                least = Math.min(least, Math.abs(point.degrees));
            }
            return Math.min(least, 15);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Whether this rail leaves a switch (at either end) as one of its NOT-straightest ways. */
    private static boolean isDiverging(Rail rail, Data data) {
        if (data == null) {
            return false;
        }
        Position[] nodes = TrackRails.canonicalNodes(rail);
        for (Position node : nodes) {
            Object2ObjectOpenHashMap<Position, Rail> exits = data.positionsToRail.get(node);
            if (exits == null || exits.size() < 3) {
                continue;
            }
            Angle angle = rail.getStartAngle(node);
            double mine = straightness(rail);
            int same = 0;
            boolean straighterExists = false;
            for (Rail other : exits.values()) {
                if (other.getStartAngle(node) == angle) {
                    same++;
                    if (other != rail && straightness(other) > mine + 1.0e-6) {
                        straighterExists = true;
                    }
                }
            }
            if (same >= 2 && straighterExists) {
                return true;
            }
        }
        return false;
    }

    /** Bigger = straighter: a straight rail is infinitely straight, else its tightest radius. */
    private static double straightness(Rail rail) {
        DoubleDoubleImmutablePair radii = rail.railMath.getHorizontalRadii();
        double radius = smallest(radii.leftDouble(), radii.rightDouble());
        return radius <= 0 ? Double.MAX_VALUE : radius;
    }
}
