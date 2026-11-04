package com.stationannouncer.mtraddon.nav;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.stationannouncer.mtraddon.disruption.MtrSimulators;
import com.stationannouncer.wayfinding.layout.LayoutScanner;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Station;
import org.mtr.core.simulation.Simulator;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * "Board near the FRONT — for Exit A": where on the train to ride so the doors open
 * closest to the next step (Thomas, 2026-10-27: front / middle / rear TEXT, the same
 * zones as the PA {access} token).
 *
 * <p>For every ride of a journey: the ALIGHT platform's stretch along the direction of
 * travel is split into thirds, and the walk the rider takes next is projected onto it —
 * the transfer link to the next platform (its end in the alight platform's zone), or the
 * shortest exit link when the ride is the last one. Both come from the station layout
 * scan; an unscanned station gives no advice, never a guess.</p>
 *
 * <p>Thread safety: {@link #advise} runs on any thread. It reads only the layout JSON
 * ({@link LayoutScanner#layoutJson} is any-thread) and a platform snapshot that the
 * simulator threads refresh every 30 s ({@link #register}).</p>
 */
public final class BoardingAdvice {
    public static final int ZONE_REAR = 0;
    public static final int ZONE_MIDDLE = 1;
    public static final int ZONE_FRONT = 2;

    /** One ride's tip: {@code legIndex} into the journey's legs. */
    public record Advice(int legIndex, int zone, String reason) {
    }

    private record Plat(long stationId, double[] a, double[] b) {
    }

    /** dimension → platform id → ends + station, rebuilt on each simulator thread. */
    private static final Map<String, Map<Long, Plat>> PLATFORMS = new ConcurrentHashMap<>();
    private static final int REFRESH_TICKS = 600;
    private static int ticks;

    private BoardingAdvice() {
    }

    /** Server: keep the platform snapshot fresh (cheap — one pass over each dimension's platforms). */
    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % REFRESH_TICKS != 1) {
                return;
            }
            ObjectImmutableList<Simulator> simulators = MtrSimulators.get();
            if (simulators == null) {
                return;
            }
            for (Simulator simulator : simulators) {
                if (simulator != null) {
                    simulator.run(() -> refresh(simulator));
                }
            }
        });
    }

    /** SIMULATOR THREAD: snapshot this dimension's platform ends. */
    public static void refresh(Simulator simulator) {
        try {
            Map<Long, Plat> out = new ConcurrentHashMap<>();
            for (Platform platform : simulator.platforms) {
                if (platform == null) {
                    continue;
                }
                Station station = platform.area;
                Position p1 = platform.getRandomPosition();
                Position p2 = platform.getOtherPosition(p1);
                out.put(platform.getId(), new Plat(station == null ? 0 : station.getId(), vec(p1), vec(p2)));
            }
            PLATFORMS.put(simulator.dimension, out);
        } catch (Throwable ignored) {
            // advice is a nicety; a half-built world must never break a tick
        }
    }

    /** Any thread: the tips for every ride of {@code journey} we can answer for. */
    public static List<Advice> advise(NavPlanner.Journey journey) {
        List<Advice> out = new ArrayList<>();
        if (journey == null || journey.legs() == null) {
            return out;
        }
        List<NavPlanner.Leg> legs = journey.legs();
        for (int i = 0; i < legs.size(); i++) {
            if (!(legs.get(i) instanceof NavPlanner.RideLeg ride)) {
                continue;
            }
            try {
                Advice advice = forRide(legs, i, ride);
                if (advice != null) {
                    out.add(advice);
                }
            } catch (Throwable ignored) {
                // one odd leg never costs the rest of the trip its tips
            }
        }
        return out;
    }

    @Nullable
    private static Advice forRide(List<NavPlanner.Leg> legs, int index, NavPlanner.RideLeg ride) {
        long alightId = ride.alightPlatformId();
        Plat plat = platform(alightId);
        if (plat == null || plat.stationId == 0) {
            return null;
        }
        String json = LayoutScanner.layoutJson(plat.stationId);
        if (json == null) {
            return null;
        }
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();

        // what the rider does next: a transfer to another platform, else leave the station
        long nextPlatform = 0;
        String nextLabel = "";
        for (int j = index + 1; j < legs.size(); j++) {
            NavPlanner.Leg next = legs.get(j);
            if (next instanceof NavPlanner.TransferLeg transfer) {
                nextPlatform = transfer.to() == null ? 0 : transfer.to().platformId();
                continue;
            }
            if (next instanceof NavPlanner.RideLeg nextRide) {
                if (nextPlatform == 0) {
                    nextPlatform = nextRide.boardPlatformId();
                }
                nextLabel = nextRide.routeLabel() == null || nextRide.routeLabel().isEmpty()
                        ? NavPlanner.displayName(nextRide.routeName()) : nextRide.routeLabel();
            }
            break;
        }
        if (nextPlatform == alightId) {
            return null; // cross-platform change: any door works
        }

        double[] landing = null;
        String reason;
        if (nextPlatform != 0) {
            landing = transferLanding(root, alightId, nextPlatform);
            reason = nextLabel.isEmpty() ? "for your change" : "for the change to the " + nextLabel;
        } else {
            Exit exit = nearestExit(root, alightId);
            if (exit != null) {
                landing = exit.landing;
            }
            reason = exit == null || exit.name.isEmpty() ? "for the exit" : "for " + exit.name;
        }
        if (landing == null) {
            return null;
        }

        // travel direction into the alight platform: from the stop before it
        double[] from = previousStop(ride);
        if (from == null) {
            return null;
        }
        double[] alightPos = {ride.alight().x(), ride.alight().y(), ride.alight().z()};
        double tx = alightPos[0] - from[0];
        double tz = alightPos[2] - from[2];
        double dotA = (plat.a[0] - alightPos[0]) * tx + (plat.a[2] - alightPos[2]) * tz;
        double dotB = (plat.b[0] - alightPos[0]) * tx + (plat.b[2] - alightPos[2]) * tz;
        double[] front = dotA >= dotB ? plat.a : plat.b;
        double[] rear = dotA >= dotB ? plat.b : plat.a;
        return new Advice(index, zone(landing, rear, front), reason);
    }

    /** Thirds of the platform along rear → front (horizontal), like {@code AccessPhrase.zone}. */
    static int zone(double[] point, double[] rear, double[] front) {
        double dx = front[0] - rear[0];
        double dz = front[2] - rear[2];
        double lengthSq = dx * dx + dz * dz;
        double t = lengthSq < 1e-6 ? 0.5 : ((point[0] - rear[0]) * dx + (point[2] - rear[2]) * dz) / lengthSq;
        return t > 2.0 / 3.0 ? ZONE_FRONT : t < 1.0 / 3.0 ? ZONE_REAR : ZONE_MIDDLE;
    }

    @Nullable
    private static double[] previousStop(NavPlanner.RideLeg ride) {
        List<NavPlanner.Stop> stops = ride.stopList();
        if (stops != null && stops.size() >= 2) {
            NavPlanner.Stop s = stops.get(stops.size() - 2);
            if (s != null && (s.x() != 0 || s.z() != 0)) {
                return new double[]{s.x(), s.y(), s.z()};
            }
        }
        NavPlanner.Point board = ride.board();
        if (board != null && (board.x() != 0 || board.z() != 0)) {
            return new double[]{board.x(), board.y(), board.z()};
        }
        return null;
    }

    /** The point where the walk to {@code to} leaves {@code from}'s platform zone. */
    @Nullable
    private static double[] transferLanding(JsonObject root, long from, long to) {
        String a = "platform:" + from;
        String b = "platform:" + to;
        JsonArray links = root.has("links") ? root.getAsJsonArray("links") : null;
        if (links == null) {
            return null;
        }
        for (JsonElement element : links) {
            JsonObject link = element.getAsJsonObject();
            String lf = str(link, "from");
            String lt = str(link, "to");
            JsonArray path = link.has("path") ? link.getAsJsonArray("path") : null;
            if (path == null || path.isEmpty()) {
                continue;
            }
            // path[0] is in the FROM zone, path[last] where the walk reaches the TO zone
            if (a.equals(lf) && b.equals(lt)) {
                return point(path.get(0));
            }
            if (b.equals(lf) && a.equals(lt)) {
                return point(path.get(path.size() - 1));
            }
        }
        return null;
    }

    private record Exit(String name, double[] landing) {
    }

    /** The exit with the shortest walk from this platform (links are stored exit → platform). */
    @Nullable
    private static Exit nearestExit(JsonObject root, long platformId) {
        String target = "platform:" + platformId;
        JsonArray links = root.has("links") ? root.getAsJsonArray("links") : null;
        if (links == null) {
            return null;
        }
        Exit best = null;
        double bestMeters = Double.MAX_VALUE;
        for (JsonElement element : links) {
            JsonObject link = element.getAsJsonObject();
            String lf = str(link, "from");
            if (!target.equals(str(link, "to")) || !lf.startsWith("exit:")) {
                continue;
            }
            JsonArray path = link.has("path") ? link.getAsJsonArray("path") : null;
            if (path == null || path.isEmpty()) {
                continue;
            }
            double meters = link.has("meters") ? link.get("meters").getAsDouble() : 0;
            if (meters < bestMeters) {
                bestMeters = meters;
                best = new Exit(exitName(root, lf), point(path.get(path.size() - 1)));
            }
        }
        return best;
    }

    /** "Exit A" / "the Main St exit" from the anchor's name. */
    private static String exitName(JsonObject root, String anchorId) {
        String name = "";
        JsonArray anchors = root.has("anchors") ? root.getAsJsonArray("anchors") : null;
        if (anchors != null) {
            for (JsonElement element : anchors) {
                JsonObject anchor = element.getAsJsonObject();
                if (anchorId.equals(str(anchor, "id"))) {
                    name = NavPlanner.displayName(str(anchor, "name"));
                    break;
                }
            }
        }
        if (name.isEmpty()) {
            return "";
        }
        if (name.length() <= 2) {
            return "Exit " + name;
        }
        return name.toLowerCase(java.util.Locale.ROOT).contains("exit") ? name : "the " + name + " exit";
    }

    @Nullable
    private static Plat platform(long id) {
        for (Map<Long, Plat> map : PLATFORMS.values()) {
            Plat plat = map.get(id);
            if (plat != null) {
                return plat;
            }
        }
        return null;
    }

    private static String str(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value == null || value.isJsonNull() ? "" : value.getAsString();
    }

    private static double[] point(JsonElement element) {
        JsonArray p = element.getAsJsonArray();
        return new double[]{p.get(0).getAsDouble(), p.size() > 1 ? p.get(1).getAsDouble() : 0,
                p.size() > 2 ? p.get(2).getAsDouble() : 0};
    }

    private static double[] vec(Position p) {
        return new double[]{p.getX() + 0.5, p.getY(), p.getZ() + 0.5};
    }
}
