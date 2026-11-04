package com.stationannouncer.client.mtraddon.nav;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.mtraddon.AddonClientConfig;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.sound.PositionedSoundInstance;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.text.TextColor;
import net.minecraft.util.Formatting;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Vec3d;
import org.jetbrains.annotations.Nullable;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.SimplifiedRoute;
import org.mtr.core.data.SimplifiedRoutePlatform;
import org.mtr.core.data.Station;
import org.mtr.core.operation.ArrivalResponse;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongArrayList;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.data.ArrivalsCacheClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;

/**
 * Client half of in-game journey directions: the received itinerary, the
 * progress tracker, and the derived instruction the HUD / waypoint / alerts
 * all read.
 *
 * <p><b>Performance contract</b> — the same one {@code DrivingHud} keeps: the
 * instruction is a {@link Snapshot} recomputed in a {@link ClientTickEvents}
 * handler at {@value #UPDATE_INTERVAL_MILLIS} ms (4 Hz), never per frame.
 * {@link NavHud} and {@link NavWaypointRenderer} only draw the cached
 * snapshot; the only per-frame work they do is text measuring, fills and a
 * blink-phase colour choice.</p>
 *
 * <p><b>MTR client lookups, and why they are not enough.</b> Every id is
 * resolved through the cheap hash maps MTR syncs to clients —
 * {@code platformIdMap} for platform positions and (through
 * {@code Platform.area}) station names, {@code simplifiedRouteIdMap} for route
 * names/colours. But MTR syncs those AROUND THE PLAYER, so nothing outside that
 * area resolves at all: before the v2 packet the itinerary printed "Unknown
 * stop" and "?" for every distant leg, and — silently — the waypoint had no
 * target and the stop countdown could not advance, because both need platform
 * POSITIONS. The packet now carries the server's own resolved name and position
 * beside every id, and this class prefers the live lookup ONLY WHEN IT
 * SUCCEEDS: see {@link #resolve}, {@link #endpointName}, {@link #routeName},
 * {@link #routeColor}, {@link #headsign} and {@code StopRef.position()}, which
 * are the six places that fallback lives. The one genuinely expensive call, {@code
 * ArrivalsCacheClient.requestArrivals}, is wrapped in the same
 * fetched-at/TTL guard {@code DrivingHud} uses ({@value #ARRIVALS_TTL_MILLIS}
 * ms for one platform), which is exactly the discipline {@code MtrDataCache}
 * enforces for the block renderers — that class is package-private in
 * {@code client.mtr} and not ours to touch, so the guard is reproduced here
 * rather than shared. {@code InitClient.findStation} (a full station scan) is
 * never called at all: a platform already knows its station through
 * {@code area}, which is what {@code DrivingHud.stopName} relies on too.</p>
 *
 * <p>All state is static, touched only on the client thread (the packet
 * receiver hops with {@code client.execute}), and cleared on disconnect.</p>
 */
@Environment(EnvType.CLIENT)
public final class ClientNav {
    /** Server → client itinerary. {@code legCount == 0} clears navigation. */
    public static final Identifier NAVIGATE_S2C = StationAnnouncer.id("addon_navigate");

    // ------------------------------------------------------------ protocol caps
    private static final int MAX_DESTINATION_LENGTH = 64;
    private static final int MAX_LEGS = 24;
    private static final int MAX_VIA = 4;
    private static final int MAX_METRES = 1_000_000;
    private static final int MAX_STOPS = 4_096;
    private static final int MAX_STOP_LIST = 48;
    private static final int MAX_NAME_LENGTH = 64;
    private static final int MAX_ROUTE_NAME_LENGTH = 48;
    private static final int MAX_ROUTE_LABEL_LENGTH = 8;
    private static final int MAX_HEADSIGN_LENGTH = 64;

    private static final int LEG_WALK = 0;
    private static final int LEG_RIDE = 1;
    private static final int LEG_TRANSFER = 2;

    // ------------------------------------------------------------- tuning
    /** Snapshot rate — 4 Hz, matching the driving HUD. */
    private static final long UPDATE_INTERVAL_MILLIS = 250;

    /** Minimum age before the board-platform arrivals fetch is repeated. */
    private static final long ARRIVALS_TTL_MILLIS = 1000;

    /** Within this many blocks of a leg's end target, the leg is done. */
    private static final double ARRIVE_RADIUS = 24;

    /** Within this many blocks of a ride's platform, that stop counts as passed. */
    private static final double PASSED_RADIUS = 40;

    /** Above this ground speed (blocks per second) the player is treated as aboard. */
    private static final double ABOARD_SPEED = 8.0;

    /** Hard cap on a ride's resolved platform sequence. */
    private static final int MAX_SEQUENCE = 256;

    /** How long "You have arrived" lingers before navigation clears itself. */
    private static final long ARRIVED_LINGER_MILLIS = 30_000;

    /** A departure this close counts as the "departs in 1 min" moment. */
    private static final long DEPARTURE_ALERT_MILLIS = 60_000;

    /** Chat itinerary budget (header + legs + footer). */
    private static final int MAX_CHAT_LINES = 12;

    // ------------------------------------------------------------- state
    @Nullable
    private static Journey journey;
    private static int legIndex;
    private static int passedIndex;
    private static boolean arrived;
    private static long arrivedAt;

    @Nullable
    private static Snapshot snapshot;
    private static long nextUpdateMillis;

    /** Ride sequence cache, keyed by journey stamp + leg index. */
    @Nullable
    private static Ride cachedRide;
    private static long cachedRideKey = Long.MIN_VALUE;

    // Cached arrivals fetch for the boarding countdown (client thread only).
    private static long arrivalsFetchedAt;
    private static long arrivalsPlatformId;
    private static ObjectArrayList<ArrivalResponse> arrivals = new ObjectArrayList<>();
    private static final LongArrayList ARRIVALS_REQUEST_IDS = new LongArrayList();

    // Speed sampling (aboard detection) between snapshots.
    @Nullable
    private static Vec3d lastSamplePos;
    private static long lastSampleMillis;
    private static double lastSpeed;

    // Once-per-occurrence alert guards.
    private static int alightAlertLeg = -1;
    private static int departureAlertLeg = -1;

    private static long journeyStamp;

    private ClientNav() {
    }

    // ----------------------------------------------------------- lifecycle

    /** Registers the packet receiver, the 4 Hz tracker, the HUD and the waypoint marker. */
    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(NAVIGATE_S2C,
                (client, handler, buf, responseSender) -> {
                    Journey parsed;
                    try {
                        parsed = read(buf);
                    } catch (Exception e) {
                        // A malformed packet is dropped, never fatal.
                        StationAnnouncer.LOGGER.warn("Ignoring a malformed navigation packet", e);
                        return;
                    }
                    client.execute(() -> apply(parsed));
                });
        ClientTickEvents.END_CLIENT_TICK.register(ClientNav::tick);
        TransitGuideScreen.register();  // the Transit Guide item's planner screen
        NavHud.register();
        NavWaypointRenderer.register();
    }

    /** Drops every piece of navigation state; called on disconnect and by Stop. */
    public static void stop() {
        journey = null;
        legIndex = 0;
        passedIndex = 0;
        arrived = false;
        arrivedAt = 0;
        snapshot = null;
        nextUpdateMillis = 0;
        cachedRide = null;
        cachedRideKey = Long.MIN_VALUE;
        arrivalsFetchedAt = 0;
        arrivalsPlatformId = 0;
        arrivals = new ObjectArrayList<>();
        ARRIVALS_REQUEST_IDS.clear();
        lastSamplePos = null;
        lastSampleMillis = 0;
        lastSpeed = 0;
        alightAlertLeg = -1;
        departureAlertLeg = -1;
    }

    /** The cached instruction, or null when no navigation is active. */
    @Nullable
    public static Snapshot snapshot() {
        return snapshot;
    }

    /** True while an itinerary is loaded (even if the instruction is momentarily unresolvable). */
    public static boolean isActive() {
        return journey != null;
    }

    // ------------------------------------------------------------- packet

    /**
     * Reads the itinerary off the wire in exactly the order
     * {@code NavNetworking}'s javadoc documents (v2 — every id is followed by
     * the server's own resolved position and display name). Every count and
     * length is bounded; anything out of range throws, and the caller drops the
     * packet.
     */
    private static Journey read(PacketByteBuf buf) {
        String destination = buf.readString(MAX_DESTINATION_LENGTH);
        int legCount = buf.readVarInt();
        if (legCount < 0 || legCount > MAX_LEGS) {
            throw new IllegalArgumentException("leg count " + legCount);
        }
        List<Leg> legs = new ArrayList<>(legCount);
        for (int i = 0; i < legCount; i++) {
            int type = buf.readByte();
            switch (type) {
                case LEG_WALK -> {
                    Endpoint from = readEndpoint(buf);
                    Endpoint to = readEndpoint(buf);
                    int metres = clampCount(buf.readVarInt(), MAX_METRES);
                    legs.add(Leg.walk(from, to, metres));
                }
                case LEG_RIDE -> {
                    long routeId = buf.readLong();
                    String routeName = buf.readString(MAX_ROUTE_NAME_LENGTH);
                    String routeLabel = buf.readString(MAX_ROUTE_LABEL_LENGTH);
                    int routeColor = readColor(buf);
                    String headsign = buf.readString(MAX_HEADSIGN_LENGTH);
                    Endpoint board = readPlatform(buf);
                    Endpoint alight = readPlatform(buf);
                    int stops = clampCount(buf.readVarInt(), MAX_STOPS);
                    int viaCount = buf.readVarInt();
                    if (viaCount < 0 || viaCount > MAX_VIA) {
                        throw new IllegalArgumentException("via count " + viaCount);
                    }
                    List<Via> vias = new ArrayList<>(viaCount);
                    for (int j = 0; j < viaCount; j++) {
                        long viaRouteId = buf.readLong();
                        long atPlatformId = buf.readLong();
                        String viaName = buf.readString(MAX_ROUTE_NAME_LENGTH);
                        String viaLabel = buf.readString(MAX_ROUTE_LABEL_LENGTH);
                        int viaColor = readColor(buf);
                        String viaHeadsign = buf.readString(MAX_HEADSIGN_LENGTH);
                        vias.add(new Via(viaRouteId, atPlatformId, viaName, viaLabel, viaColor, viaHeadsign));
                    }
                    int stopCount = buf.readVarInt();
                    if (stopCount < 0 || stopCount > MAX_STOP_LIST) {
                        throw new IllegalArgumentException("stop list count " + stopCount);
                    }
                    List<PacketStop> stopList = new ArrayList<>(stopCount);
                    for (int s = 0; s < stopCount; s++) {
                        String name = buf.readString(MAX_NAME_LENGTH);
                        double x = buf.readDouble();
                        double y = buf.readDouble();
                        double z = buf.readDouble();
                        requireFinite(x, y, z);
                        stopList.add(new PacketStop(name, x, y, z));
                    }
                    legs.add(Leg.ride(routeId, routeName, routeLabel, routeColor, headsign,
                            board, alight, stops, List.copyOf(vias), List.copyOf(stopList)));
                }
                case LEG_TRANSFER -> {
                    Endpoint from = readPlatform(buf);
                    Endpoint to = readPlatform(buf);
                    int metres = clampCount(buf.readVarInt(), MAX_METRES);
                    legs.add(Leg.transfer(from, to, metres));
                }
                default -> throw new IllegalArgumentException("leg type " + type);
            }
        }
        long plannedArriveMs = buf.readLong();
        // optional trailer: boarding tips (front / middle / rear), see NavNetworking
        Map<Integer, Tip> tips = new HashMap<>();
        if (buf.isReadable()) {
            int tipCount = buf.readVarInt();
            if (tipCount < 0 || tipCount > MAX_LEGS) {
                throw new IllegalArgumentException("tip count " + tipCount);
            }
            for (int t = 0; t < tipCount; t++) {
                int leg = buf.readVarInt();
                int zone = buf.readByte();
                String reason = buf.readString(MAX_NAME_LENGTH);
                if (leg >= 0 && leg < legCount && zone >= 0 && zone <= 2) {
                    tips.put(leg, new Tip(zone, reason));
                }
            }
        }
        return new Journey(destination, List.copyOf(legs), plannedArriveMs, Map.copyOf(tips));
    }

    /** A walk endpoint: kind byte, optional platform id, position, name. */
    private static Endpoint readEndpoint(PacketByteBuf buf) {
        int kind = buf.readByte();
        if (kind != 0 && kind != 1) {
            throw new IllegalArgumentException("endpoint kind " + kind);
        }
        long platformId = kind == 1 ? buf.readLong() : 0;
        double x = buf.readDouble();
        double y = buf.readDouble();
        double z = buf.readDouble();
        requireFinite(x, y, z);
        return new Endpoint(kind == 1, platformId, x, y, z, buf.readString(MAX_NAME_LENGTH));
    }

    /** A ride/transfer endpoint, always a platform: id, position, name. */
    private static Endpoint readPlatform(PacketByteBuf buf) {
        long platformId = buf.readLong();
        double x = buf.readDouble();
        double y = buf.readDouble();
        double z = buf.readDouble();
        requireFinite(x, y, z);
        return new Endpoint(true, platformId, x, y, z, buf.readString(MAX_NAME_LENGTH));
    }

    /** 0xRRGGBB, or −1 for "the server did not know either". */
    private static int readColor(PacketByteBuf buf) {
        int color = buf.readInt();
        return color < 0 ? -1 : color & 0xFFFFFF;
    }

    private static void requireFinite(double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            throw new IllegalArgumentException("non-finite coordinate");
        }
    }

    private static int clampCount(int value, int max) {
        if (value < 0 || value > max) {
            throw new IllegalArgumentException("count " + value);
        }
        return value;
    }

    /** Installs (or clears) a freshly received itinerary. Client thread. */
    private static void apply(Journey incoming) {
        boolean hadJourney = journey != null;
        stop();
        if (incoming.legs().isEmpty()) {
            if (hadJourney && AddonClientConfig.get().navChatEnabled) {
                chat(Text.translatable("msg.station_announcer.nav.cleared").formatted(Formatting.GRAY));
            }
            return;
        }
        journey = incoming;
        journeyStamp++;
        if (AddonClientConfig.get().navChatEnabled) {
            printItinerary(incoming);
        }
        // Draw something immediately rather than waiting up to 250 ms.
        nextUpdateMillis = 0;
    }

    // --------------------------------------------------------------- tick

    private static void tick(MinecraftClient client) {
        if (journey == null || client.player == null) {
            if (snapshot != null) {
                snapshot = null;
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextUpdateMillis) {
            return;
        }
        nextUpdateMillis = now + UPDATE_INTERVAL_MILLIS;
        try {
            sampleSpeed(client.player.getPos(), now);
            snapshot = compute(client, now);
        } catch (Exception e) {
            // MTR's client data can be swapped underneath us mid-sync; one
            // blank update beats a crash loop.
            snapshot = null;
        }
    }

    /** Ground speed in blocks per second, sampled between snapshots. */
    private static void sampleSpeed(Vec3d pos, long now) {
        if (lastSamplePos != null && now > lastSampleMillis) {
            double dx = pos.x - lastSamplePos.x;
            double dz = pos.z - lastSamplePos.z;
            lastSpeed = Math.sqrt(dx * dx + dz * dz) * 1000.0 / (now - lastSampleMillis);
        }
        lastSamplePos = pos;
        lastSampleMillis = now;
    }

    // ------------------------------------------------------------ compute

    @Nullable
    private static Snapshot compute(MinecraftClient client, long now) {
        Journey current = journey;
        if (current == null) {
            return null;
        }
        Vec3d player = client.player == null ? Vec3d.ZERO : client.player.getPos();

        if (arrived) {
            if (now - arrivedAt > ARRIVED_LINGER_MILLIS) {
                stop();
                return null;
            }
            return Snapshot.arrivedAt(firstLang(current.destination()));
        }

        if (legIndex >= current.legs().size()) {
            markArrived(client, now, firstLang(current.destination()));
            return Snapshot.arrivedAt(firstLang(current.destination()));
        }
        Leg leg = current.legs().get(legIndex);
        Ride ride = leg.type() == LEG_RIDE ? ride(current, leg) : null;

        if (ride != null) {
            advanceRideProgress(ride, player);
        }

        // resolve() is live-position-then-packet-position, so this test works for a
        // destination the client has never had synced — which is what made the leg
        // advance (and with it the whole itinerary) stall before.
        Vec3d endTarget = resolve(leg.to());
        boolean reached = endTarget != null && player.squaredDistanceTo(endTarget) <= ARRIVE_RADIUS * ARRIVE_RADIUS;
        if (ride != null) {
            // A ride ends only once the alight platform is both reached and the
            // last in the passed sequence — otherwise a route that loops back
            // past its own boarding platform would end the leg early.
            reached = reached && passedIndex >= ride.stops().size() - 1;
        }
        if (reached) {
            legIndex++;
            passedIndex = 0;
            cachedRide = null;
            cachedRideKey = Long.MIN_VALUE;
            if (legIndex >= current.legs().size()) {
                markArrived(client, now, firstLang(current.destination()));
                return Snapshot.arrivedAt(firstLang(current.destination()));
            }
            leg = current.legs().get(legIndex);
            ride = leg.type() == LEG_RIDE ? ride(current, leg) : null;
        }

        Snapshot base = switch (leg.type()) {
            case LEG_RIDE -> rideSnapshot(client, current, leg, ride, player, now);
            case LEG_TRANSFER -> transferSnapshot(leg, player);
            default -> walkSnapshot(leg, player);
        };
        Tip tip = leg.type() == LEG_RIDE ? current.tips().get(legIndex) : null;
        return base.withExtras(tip == null ? "" : tip.text(), thenText(current, legIndex));
    }

    /** "Then: change to the 2 at Albany" — the step after {@code index}, for the HUD's preview line. */
    private static String thenText(Journey current, int index) {
        int next = index + 1;
        if (next >= current.legs().size()) {
            return Text.translatable("gui.station_announcer.nav.then_arrive", firstLang(current.destination())).getString();
        }
        Leg leg = current.legs().get(next);
        if (leg.type() == LEG_TRANSFER && next + 1 < current.legs().size()
                && current.legs().get(next + 1).type() == LEG_RIDE) {
            leg = current.legs().get(next + 1); // "change to the 2", not "walk to platform 3"
        }
        return switch (leg.type()) {
            case LEG_RIDE -> {
                String name = routeName(leg.routeId(), leg.routeName());
                String label = bulletLabel(leg.routeLabel(), name);
                String head = headsign(leg.routeId(), leg.headsign());
                yield Text.translatable("gui.station_announcer.nav.then_ride",
                        label.isEmpty() ? displayRoute(label, name) : label, head.isEmpty() ? "?" : head).getString();
            }
            case LEG_TRANSFER -> Text.translatable("gui.station_announcer.nav.then_transfer",
                    endpointNameOrUnknown(leg.to())).getString();
            default -> Text.translatable("gui.station_announcer.nav.then_walk",
                    endpointNameOrUnknown(leg.to())).getString();
        };
    }

    // ------------------------------------------------------- guide screen view

    /** One row of the Transit Guide's trip list. */
    public record StepView(int color, String label, String title, String detail, String tip, boolean done,
                           boolean current) {
    }

    /** The whole itinerary as plain rows (client thread), or an empty list. */
    public static List<StepView> steps() {
        Journey current = journey;
        List<StepView> out = new ArrayList<>();
        if (current == null) {
            return out;
        }
        for (int i = 0; i < current.legs().size(); i++) {
            Leg leg = current.legs().get(i);
            boolean done = arrived || i < legIndex;
            boolean now = !arrived && i == legIndex;
            switch (leg.type()) {
                case LEG_RIDE -> {
                    String name = routeName(leg.routeId(), leg.routeName());
                    String label = bulletLabel(leg.routeLabel(), name);
                    int color = routeColor(leg.routeId(), leg.routeColor());
                    String head = headsign(leg.routeId(), leg.headsign());
                    Tip tip = current.tips().get(i);
                    out.add(new StepView(color, label,
                            Text.translatable("gui.station_announcer.nav.board",
                                    displayRoute(label, name), head.isEmpty() ? "?" : head).getString(),
                            Text.translatable("gui.station_announcer.nav.guide_ride",
                                    endpointNameOrUnknown(leg.from()), leg.stops(),
                                    endpointNameOrUnknown(leg.to())).getString(),
                            tip == null ? "" : tip.text(), done, now));
                }
                case LEG_TRANSFER -> out.add(new StepView(0, "",
                        Text.translatable("gui.station_announcer.nav.transfer", endpointNameOrUnknown(leg.to())).getString(),
                        Text.translatable("gui.station_announcer.nav.distance", leg.metres()).getString(), "", done, now));
                default -> out.add(new StepView(0, "",
                        endpointName(leg.to()).isEmpty()
                                ? Text.translatable("gui.station_announcer.nav.walk").getString()
                                : Text.translatable("gui.station_announcer.nav.walk_to", endpointName(leg.to())).getString(),
                        Text.translatable("gui.station_announcer.nav.distance", leg.metres()).getString(), "", done, now));
            }
        }
        return out;
    }

    /** The trip's destination, "" when none is loaded. */
    public static String destination() {
        Journey current = journey;
        return current == null ? "" : firstLang(current.destination());
    }

    private static void markArrived(MinecraftClient client, long now, String destination) {
        if (arrived) {
            return;
        }
        arrived = true;
        arrivedAt = now;
        if (AddonClientConfig.get().navChatEnabled) {
            chat(Text.translatable("msg.station_announcer.nav.arrived", destination)
                    .formatted(Formatting.GREEN));
        }
    }

    // --------------------------------------------------------- walk / transfer

    private static Snapshot walkSnapshot(Leg leg, Vec3d player) {
        Vec3d target = resolve(leg.to());
        String where = endpointName(leg.to());
        String title = where.isEmpty()
                ? Text.translatable("gui.station_announcer.nav.walk").getString()
                : Text.translatable("gui.station_announcer.nav.walk_to", where).getString();
        String detail = detailDistance(target, player, leg.metres());
        return new Snapshot(true, 0, "", title, detail, 0, 0, false, NavHud.COLOR_TEXT,
                target, where, distance(target, player), "", "");
    }

    private static Snapshot transferSnapshot(Leg leg, Vec3d player) {
        Vec3d target = resolve(leg.to());
        String where = endpointNameOrUnknown(leg.to());
        String title = Text.translatable("gui.station_announcer.nav.transfer", where).getString();
        String detail = detailDistance(target, player, leg.metres());
        return new Snapshot(true, 0, "", title, detail, 0, 0, false, NavHud.COLOR_TEXT,
                target, where, distance(target, player), "", "");
    }

    private static String detailDistance(@Nullable Vec3d target, Vec3d player, int metres) {
        double live = distance(target, player);
        long shown = live >= 0 ? Math.round(live) : metres;
        return Text.translatable("gui.station_announcer.nav.distance", shown).getString();
    }

    // ------------------------------------------------------------- ride

    private static Snapshot rideSnapshot(MinecraftClient client, Journey current, Leg leg,
                                         @Nullable Ride ride, Vec3d player, long now) {
        Segment segment = ride == null ? null : ride.segmentAt(passedIndex);
        long routeId = segment != null ? segment.routeId() : leg.routeId();
        // Live MTR data first, the packet's server-resolved values second — which is
        // the only reason any of this reads correctly outside the synced area.
        int color = routeColor(routeId, segment != null ? segment.routeColor() : leg.routeColor());
        String routeName = routeName(routeId, segment != null ? segment.routeName() : leg.routeName());
        String label = bulletLabel(segment != null ? segment.routeLabel() : leg.routeLabel(), routeName);

        boolean aboard = lastSpeed > ABOARD_SPEED || (client.player != null && client.player.hasVehicle());
        String alightName = endpointNameOrUnknown(leg.to());
        // A ride whose stop sequence could not be resolved at all still knows how many
        // stops it is, from the planner: trust the larger of the two so a degraded
        // sequence never counts down from 1 and fires the alight alert straight away.
        int total = ride == null ? leg.stops() : Math.max(ride.stops().size() - 1, leg.stops());
        int done = ride == null ? 0 : Math.min(passedIndex, total);
        int remaining = Math.max(0, total - done);

        boolean alert = false;
        int alertColor = NavHud.COLOR_TEXT;
        String title;
        String detail;
        Vec3d target;
        String targetLabel;

        if (!aboard && passedIndex == 0) {
            // Still boarding: the target is the boarding platform and the
            // detail line is the live countdown for this route there.
            String destination = headsign(routeId, segment != null ? segment.headsign() : leg.headsign());
            if (destination.isEmpty()) {
                destination = firstLang(current.destination());
            }
            title = Text.translatable("gui.station_announcer.nav.board",
                    displayRoute(label, routeName), destination).getString();
            target = resolve(leg.from());
            targetLabel = endpointNameOrUnknown(leg.from());
            long departure = departureMillis(leg.boardPlatformId(), routeId, now);
            if (departure > Long.MIN_VALUE) {
                long untilMillis = departure - now;
                if (untilMillis <= 0) {
                    detail = Text.translatable("gui.station_announcer.nav.departing_now").getString();
                    alert = true;
                    alertColor = NavHud.COLOR_RED;
                } else {
                    detail = Text.translatable("gui.station_announcer.nav.departs_in",
                            formatSeconds(untilMillis / 1000)).getString();
                    if (untilMillis <= DEPARTURE_ALERT_MILLIS) {
                        alert = true;
                        alertColor = NavHud.COLOR_AMBER;
                        fireDepartureAlert(client, targetLabel);
                    }
                }
            } else {
                String platformName = platformName(leg.boardPlatformId());
                detail = platformName.isEmpty()
                        ? Text.translatable("gui.station_announcer.nav.distance",
                                Math.round(Math.max(0, distance(target, player)))).getString()
                        : Text.translatable("gui.station_announcer.nav.platform", platformName).getString();
            }
        } else {
            target = resolve(leg.to());
            targetLabel = alightName;
            if (remaining <= 1) {
                title = Text.translatable("gui.station_announcer.nav.alight", alightName).getString();
                detail = Text.translatable("gui.station_announcer.nav.next_stop_alight", alightName).getString();
                alert = true;
                alertColor = NavHud.COLOR_RED;
                fireAlightAlert(client, alightName);
            } else if (segment != null && segment.index() > 0) {
                // Through-run: the vehicle carries on as a different route.
                title = Text.translatable("gui.station_announcer.nav.continues_as",
                        displayRoute(label, routeName), headsign(routeId, segment.headsign())).getString();
                detail = stopsDetail(remaining, alightName);
            } else {
                title = Text.translatable("gui.station_announcer.nav.stay_on",
                        displayRoute(label, routeName)).getString();
                detail = stopsDetail(remaining, alightName);
            }
        }

        return new Snapshot(true, color, label, title, detail, total, done, alert, alertColor,
                target, targetLabel, distance(target, player), "", "");
    }

    private static String stopsDetail(int remaining, String alightName) {
        return remaining == 1
                ? Text.translatable("gui.station_announcer.nav.one_stop_to", alightName).getString()
                : Text.translatable("gui.station_announcer.nav.stops_to", remaining, alightName).getString();
    }

    private static String displayRoute(String label, String routeName) {
        return routeName.isEmpty() ? label : routeName;
    }

    /**
     * Walks the ride's resolved platform sequence and moves {@link #passedIndex}
     * forward to the nearest platform the player is actually beside. Monotonic:
     * a player who wanders (or a route that doubles back past an earlier stop)
     * never rewinds the instruction.
     */
    private static void advanceRideProgress(Ride ride, Vec3d player) {
        List<StopRef> stops = ride.stops();
        int best = -1;
        double bestSquared = PASSED_RADIUS * PASSED_RADIUS;
        for (int i = passedIndex; i < stops.size(); i++) {
            // StopRef.position() is live-then-packet, so a stop this client has never
            // synced still has coordinates to be measured against.
            Vec3d pos = stops.get(i).position();
            if (pos == null) {
                continue;
            }
            double squared = player.squaredDistanceTo(pos);
            if (squared <= bestSquared) {
                bestSquared = squared;
                best = i;
            }
        }
        if (best > passedIndex) {
            passedIndex = best;
        }
    }

    // ------------------------------------------------------- ride sequence

    /**
     * The resolved ride for this leg, cached until the journey or the leg changes
     * — EXCEPT while it is degraded, because the routes it wanted may sync at any
     * moment and a rebuild is only a handful of map lookups.
     */
    @Nullable
    private static Ride ride(Journey current, Leg leg) {
        long key = journeyStamp * 1_000L + legIndex;
        if (cachedRide != null && cachedRideKey == key) {
            return cachedRide;
        }
        Ride built = buildRide(leg);
        if (built.degraded()) {
            cachedRide = null;
            cachedRideKey = Long.MIN_VALUE;
        } else {
            cachedRide = built;
            cachedRideKey = key;
        }
        return built;
    }

    /**
     * Expands the ride into one stop sequence plus the segment boundaries of any
     * through-run.
     *
     * <p>MTR's {@code SimplifiedRoute} is preferred because it is live and carries
     * platform IDS, which keep working as the player rides into range. When ANY
     * segment cannot be resolved from it, the SERVER's stop list takes over whole:
     * it is complete, ordered and positioned, so "3 stops to …" keeps counting down
     * far outside the synced area. Only when neither exists does a segment fall back
     * to its two endpoints.</p>
     */
    private static Ride buildRide(Leg leg) {
        List<Via> vias = leg.vias();
        List<Segment> segments = new ArrayList<>(vias.size() + 1);
        List<StopRef> sequence = new ArrayList<>();
        boolean degraded = false;

        for (int i = 0; i <= vias.size(); i++) {
            long routeId = i == 0 ? leg.routeId() : vias.get(i - 1).routeId();
            long from = i == 0 ? leg.boardPlatformId() : vias.get(i - 1).atPlatformId();
            long to = i < vias.size() ? vias.get(i).atPlatformId() : leg.alightPlatformId();

            List<Long> part = platformsBetween(routeId, from, to);
            if (part == null) {
                degraded = true;
                part = from == to ? List.of(from) : List.of(from, to);
            }
            int begin = sequence.size();
            for (Long id : part) {
                if (sequence.isEmpty() || sequence.get(sequence.size() - 1).platformId() != id) {
                    if (sequence.size() >= MAX_SEQUENCE) {
                        break;
                    }
                    sequence.add(new StopRef(id, "", 0, 0, 0));
                }
            }
            int end = Math.max(begin, sequence.size() - 1);
            segments.add(i == 0
                    ? new Segment(0, routeId, leg.routeName(), leg.routeLabel(), leg.routeColor(),
                            leg.headsign(), begin, end)
                    : new Segment(i, routeId, vias.get(i - 1).routeName(), vias.get(i - 1).routeLabel(),
                            vias.get(i - 1).routeColor(), vias.get(i - 1).headsign(), begin, end));
        }

        if (degraded && leg.stopList().size() >= 2) {
            return packetRide(leg);
        }
        return new Ride(List.copyOf(sequence), List.copyOf(segments), degraded);
    }

    /**
     * The ride rebuilt from the server's stop list. The two ends keep their platform
     * ids (so they still upgrade to live positions the moment MTR syncs them); the
     * stops in between are packet-only, which is exactly what makes the countdown
     * work before the player has ever been near them.
     *
     * <p>It collapses to ONE segment: the wire carries no id per stop, so a
     * through-run's handover cannot be located inside the list. The "continues as"
     * title therefore waits for route data to sync; the {@code via} lines in the
     * chat itinerary are unaffected, since those read the leg directly.</p>
     */
    private static Ride packetRide(Leg leg) {
        List<PacketStop> packet = leg.stopList();
        int count = Math.min(packet.size(), MAX_SEQUENCE);
        List<StopRef> stops = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            PacketStop stop = packet.get(i);
            long id = i == 0 ? leg.boardPlatformId() : i == count - 1 ? leg.alightPlatformId() : 0;
            stops.add(new StopRef(id, stop.name(), stop.x(), stop.y(), stop.z()));
        }
        Segment only = new Segment(0, leg.routeId(), leg.routeName(), leg.routeLabel(), leg.routeColor(),
                leg.headsign(), 0, Math.max(0, count - 1));
        return new Ride(List.copyOf(stops), List.of(only), true);
    }

    /**
     * The route's platforms from {@code from} to {@code to} inclusive, or NULL when
     * MTR has not synced enough of that route to say — the caller then decides
     * whether to use the server's list or just the two endpoints.
     */
    @Nullable
    private static List<Long> platformsBetween(long routeId, long from, long to) {
        SimplifiedRoute route = MinecraftClientData.getInstance().simplifiedRouteIdMap.get(routeId);
        if (route == null) {
            return null;
        }
        int start = route.getPlatformIndex(from);
        int end = route.getPlatformIndex(to);
        ObjectArrayList<SimplifiedRoutePlatform> platforms = route.getPlatforms();
        if (start < 0 || end <= start || end >= platforms.size()) {
            return from == to ? List.of(from) : null;
        }
        List<Long> ids = new ArrayList<>(end - start + 1);
        for (int i = start; i <= end && ids.size() < MAX_SEQUENCE; i++) {
            ids.add(platforms.get(i).getPlatformId());
        }
        return ids;
    }

    // ----------------------------------------------------------- arrivals

    /**
     * When the next train of this route leaves that platform, on the client
     * clock, or {@link Long#MIN_VALUE} when MTR has nothing published. Guarded
     * by the same fetched-at/TTL pair the driving HUD uses — this is the one
     * expensive MTR call in the whole feature.
     */
    private static long departureMillis(long platformId, long routeId, long now) {
        if (platformId == 0) {
            return Long.MIN_VALUE;
        }
        if (platformId != arrivalsPlatformId || now - arrivalsFetchedAt >= ARRIVALS_TTL_MILLIS) {
            arrivalsPlatformId = platformId;
            arrivalsFetchedAt = now;
            ARRIVALS_REQUEST_IDS.clear();
            ARRIVALS_REQUEST_IDS.add(platformId);
            arrivals = ArrivalsCacheClient.INSTANCE.requestArrivals(ARRIVALS_REQUEST_IDS);
        }
        long offset = ArrivalsCacheClient.INSTANCE.getMillisOffset();
        long best = Long.MIN_VALUE;
        for (ArrivalResponse arrival : arrivals) {
            if (arrival.getRouteId() != routeId || arrival.getPlatformId() != platformId) {
                continue;
            }
            long departure = arrival.getDeparture() - offset;
            if (departure < now - 2000) {
                continue;
            }
            if (best == Long.MIN_VALUE || departure < best) {
                best = departure;
            }
        }
        return best;
    }

    // ------------------------------------------------------------- alerts

    private static void fireAlightAlert(MinecraftClient client, String stationName) {
        if (alightAlertLeg == legIndex) {
            return;
        }
        alightAlertLeg = legIndex;
        alert(client, Text.translatable("msg.station_announcer.nav.alert_alight"),
                Text.literal(stationName));
    }

    private static void fireDepartureAlert(MinecraftClient client, String stationName) {
        if (departureAlertLeg == legIndex) {
            return;
        }
        departureAlertLeg = legIndex;
        alert(client, Text.translatable("msg.station_announcer.nav.alert_departure"),
                Text.literal(stationName));
    }

    /** Title + subtitle + one chime, each firing once per occurrence. */
    private static void alert(MinecraftClient client, Text title, Text subtitle) {
        AddonClientConfig config = AddonClientConfig.get();
        if (config.navAlertsEnabled && client.inGameHud != null) {
            client.inGameHud.setTitleTicks(5, 45, 10);
            client.inGameHud.setSubtitle(subtitle);
            client.inGameHud.setTitle(title);
        }
        if (config.navSoundEnabled) {
            // Reuses the base mod's PA chime rather than shipping a new asset.
            client.getSoundManager().play(PositionedSoundInstance.master(ModContent.CHIME, 1.2f));
        }
    }

    // --------------------------------------------------------------- chat

    /** Prints the whole itinerary once, capped at {@value #MAX_CHAT_LINES} lines. */
    private static void printItinerary(Journey current) {
        List<Leg> legs = current.legs();
        chat(Text.translatable("msg.station_announcer.nav.header", firstLang(current.destination()))
                .formatted(Formatting.GOLD, Formatting.BOLD));

        // Header + footer(s) take their share of the budget; the rest is legs.
        int footerLines = current.plannedArriveMs() > 0 ? 1 : 0;
        int budget = MAX_CHAT_LINES - 1 - footerLines;
        boolean truncated = legs.size() > budget;
        int shown = truncated ? Math.max(1, budget - 1) : legs.size();

        for (int i = 0; i < shown; i++) {
            chat(legLine(legs.get(i)));
        }
        if (truncated) {
            chat(Text.translatable("msg.station_announcer.nav.more", legs.size() - shown)
                    .formatted(Formatting.DARK_GRAY));
        }
        if (current.plannedArriveMs() > 0) {
            chat(Text.translatable("msg.station_announcer.nav.arrive_at",
                    formatClock(current.plannedArriveMs())).formatted(Formatting.GRAY));
        }
    }

    private static Text legLine(Leg leg) {
        if (leg.type() == LEG_WALK) {
            String where = endpointName(leg.to());
            MutableText line = where.isEmpty()
                    ? Text.translatable("msg.station_announcer.nav.leg_walk_plain", leg.metres())
                    : Text.translatable("msg.station_announcer.nav.leg_walk", leg.metres(), where);
            return bullet(0, "").append(line.formatted(Formatting.WHITE));
        }
        if (leg.type() == LEG_TRANSFER) {
            return bullet(0, "").append(Text.translatable("msg.station_announcer.nav.leg_transfer",
                    endpointNameOrUnknown(leg.to()), leg.metres()).formatted(Formatting.WHITE));
        }
        // Live route data first, the server's resolved values second: this line is
        // exactly where "? ? from Unknown stop to Unknown stop" used to appear for
        // anything beyond MTR's sync radius.
        int color = routeColor(leg.routeId(), leg.routeColor());
        String routeName = routeName(leg.routeId(), leg.routeName());
        String shortLabel = bulletLabel(leg.routeLabel(), routeName);
        String label = displayRoute(shortLabel, routeName);
        MutableText line = Text.translatable(
                leg.stops() == 1
                        ? "msg.station_announcer.nav.leg_ride_one"
                        : "msg.station_announcer.nav.leg_ride",
                label,
                endpointNameOrUnknown(leg.from()),
                endpointNameOrUnknown(leg.to()),
                leg.stops()).formatted(Formatting.WHITE);
        MutableText out = bullet(color, shortLabel).append(line);
        for (Via via : leg.vias()) {
            String viaName = routeName(via.routeId(), via.routeName());
            String viaLabel = bulletLabel(via.routeLabel(), viaName);
            // The one name the wire format has no slot for: a via carries the handover
            // PLATFORM id but no name for it (the strings it does carry describe the
            // route the train becomes). Live lookup or the placeholder, therefore.
            String viaAt = livePlatformStationName(via.atPlatformId());
            if (viaAt.isEmpty()) {
                viaAt = Text.translatable("gui.station_announcer.nav.unknown").getString();
            }
            out.append(Text.literal("\n")).append(
                    Text.translatable("msg.station_announcer.nav.leg_via",
                                    displayRoute(viaLabel, viaName), viaAt)
                            .formatted(Formatting.GRAY));
        }
        return out;
    }

    /** A coloured square plus the route letter, or a plain dash for a walking step. */
    private static MutableText bullet(int color, String label) {
        if (color == 0) {
            return Text.literal("• ").formatted(Formatting.DARK_GRAY);
        }
        MutableText text = Text.literal("■" + (label.isEmpty() ? "" : " " + label) + " ");
        int rgb = color & 0xFFFFFF;
        return text.styled(style -> style.withColor(TextColor.fromRgb(rgb)));
    }

    private static void chat(Text text) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(text, false);
        }
    }

    // ------------------------------------------------------------ resolving

    /**
     * The world position a leg's endpoint points at. Loose coordinates are used as
     * given; a platform prefers MTR's live entry and falls back to the position the
     * SERVER resolved, which is what lets the waypoint and the leg-advance test
     * work for a platform this client has never been near. Null only when neither
     * side knew.
     */
    @Nullable
    private static Vec3d resolve(@Nullable Endpoint endpoint) {
        if (endpoint == null) {
            return null;
        }
        if (!endpoint.isPlatform()) {
            return endpoint.packetPosition();
        }
        Vec3d live = platformPosition(endpoint.platformId());
        if (live != null) {
            return live;
        }
        return endpoint.hasPosition() ? endpoint.packetPosition() : null;
    }

    /** The middle of a platform, in world coordinates, or null when it is not synced. */
    @Nullable
    private static Vec3d platformPosition(long platformId) {
        if (platformId == 0) {
            return null;
        }
        Platform platform = MinecraftClientData.getInstance().platformIdMap.get(platformId);
        if (platform == null) {
            return null;
        }
        Position position = platform.getMidPosition();
        return new Vec3d(position.getX() + 0.5, position.getY() + 0.5, position.getZ() + 0.5);
    }

    /**
     * The station a platform belongs to (else the platform's own name) from MTR's
     * LIVE client data, or "" when that platform is not synced. Never returns a
     * placeholder — the callers layer the packet's name in first.
     */
    private static String livePlatformStationName(long platformId) {
        if (platformId == 0) {
            return "";
        }
        Platform platform = MinecraftClientData.getInstance().platformIdMap.get(platformId);
        if (platform == null) {
            return "";
        }
        Station station = platform.area;
        if (station != null && !station.getName().isEmpty()) {
            return firstLang(station.getName());
        }
        return firstLang(platform.getName());
    }

    /**
     * The name to show for an endpoint: MTR's live lookup, then the name the server
     * put in the packet, then "" — the caller decides whether an empty name means
     * "omit the phrase" or "say Unknown".
     */
    private static String endpointName(@Nullable Endpoint endpoint) {
        if (endpoint == null) {
            return "";
        }
        if (endpoint.isPlatform()) {
            String live = livePlatformStationName(endpoint.platformId());
            if (!live.isEmpty()) {
                return live;
            }
        }
        return endpoint.name();
    }

    /** {@link #endpointName} with the "Unknown stop" placeholder as the LAST resort. */
    private static String endpointNameOrUnknown(@Nullable Endpoint endpoint) {
        String name = endpointName(endpoint);
        return name.isEmpty() ? Text.translatable("gui.station_announcer.nav.unknown").getString() : name;
    }

    /** The platform's own name/number, live only — it is a nicety, never a fallback chain. */
    private static String platformName(long platformId) {
        Platform platform = MinecraftClientData.getInstance().platformIdMap.get(platformId);
        return platform == null ? "" : firstLang(platform.getName());
    }

    // ------------------------------------------------------------ route resolving

    /** The route's display name: live {@code SimplifiedRoute} first, packet second, "" last. */
    private static String routeName(long routeId, String packetName) {
        SimplifiedRoute route = MinecraftClientData.getInstance().simplifiedRouteIdMap.get(routeId);
        String live = route == null ? "" : firstLang(route.getName());
        return live.isEmpty() ? packetName : live;
    }

    /** The route's bullet colour as ARGB: live first, packet second, the grey fallback last. */
    private static int routeColor(long routeId, int packetColor) {
        SimplifiedRoute route = MinecraftClientData.getInstance().simplifiedRouteIdMap.get(routeId);
        if (route != null) {
            return 0xFF000000 | route.getColor();
        }
        return packetColor >= 0 ? 0xFF000000 | packetColor : NavHud.COLOR_FALLBACK_BULLET;
    }

    /**
     * The bullet label. The PACKET value wins here when it exists, because the server
     * reads MTR's real {@code Route.routeNumber} while the client can only guess from
     * the name — and a bullet that changed text as the player rode into sync range
     * would read as a different line.
     */
    private static String bulletLabel(String packetLabel, String resolvedRouteName) {
        if (!packetLabel.isEmpty()) {
            return packetLabel;
        }
        return routeLabel(resolvedRouteName);
    }

    /**
     * Where a train on this route finishes: the live route's last stop, then the
     * headsign the server resolved, then "".
     */
    private static String headsign(long routeId, String packetHeadsign) {
        SimplifiedRoute route = MinecraftClientData.getInstance().simplifiedRouteIdMap.get(routeId);
        if (route != null) {
            ObjectArrayList<SimplifiedRoutePlatform> platforms = route.getPlatforms();
            if (!platforms.isEmpty()) {
                String live = firstLang(platforms.get(platforms.size() - 1).getStationName());
                if (!live.isEmpty()) {
                    return live;
                }
            }
        }
        return packetHeadsign;
    }

    private static double distance(@Nullable Vec3d target, Vec3d player) {
        return target == null ? -1 : target.distanceTo(player);
    }

    // ---------------------------------------------------------- formatting

    /** MTR names are "English|Other Language" — display the first part. */
    static String firstLang(String raw) {
        if (raw == null) {
            return "";
        }
        int split = raw.indexOf('|');
        return (split >= 0 ? raw.substring(0, split) : raw).trim();
    }

    /**
     * The short bullet label for a route: its first digit run, else its first
     * letter. Same heuristic the NYC PIDS uses — the synced client route data
     * carries no route number field.
     */
    static String routeLabel(String routeName) {
        String name = firstLang(routeName);
        for (int i = 0; i < name.length(); i++) {
            if (Character.isDigit(name.charAt(i))) {
                int end = i;
                while (end < name.length() && Character.isDigit(name.charAt(end))) {
                    end++;
                }
                return name.substring(i, Math.min(end, i + 2));
            }
        }
        return name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase();
    }

    static String formatSeconds(long seconds) {
        if (seconds < 60) {
            return Text.translatable("gui.station_announcer.nav.seconds", seconds).getString();
        }
        return Text.translatable("gui.station_announcer.nav.minutes", seconds / 60).getString();
    }

    private static String formatClock(long epochMillis) {
        java.time.LocalTime time = java.time.Instant.ofEpochMilli(epochMillis)
                .atZone(java.time.ZoneId.systemDefault()).toLocalTime();
        return String.format("%02d:%02d", time.getHour(), time.getMinute());
    }

    // ----------------------------------------------------------------- types

    /**
     * What the HUD, the waypoint and the chat pieces all read: one fully
     * resolved instruction, rebuilt at 4 Hz and then only drawn.
     *
     * @param bulletColor 0 = no route bullet
     * @param stopsTotal  0 = no progress pips
     * @param target      null when the platform is not synced yet
     * @param distance    blocks to {@code target}, negative when unknown
     */
    public record Snapshot(boolean active, int bulletColor, String bulletLabel, String title,
                           String detail, int stopsTotal, int stopsDone, boolean alert, int alertColor,
                           @Nullable Vec3d target, String targetLabel, double distance,
                           String tip, String then) {
        static Snapshot arrivedAt(String destination) {
            return new Snapshot(true, 0, "",
                    Text.translatable("gui.station_announcer.nav.arrived").getString(),
                    destination, 0, 0, false, NavHud.COLOR_GREEN, null, destination, -1, "", "");
        }

        /** The same instruction with the tip / "then" lines filled in. */
        Snapshot withExtras(String tip, String then) {
            return new Snapshot(active, bulletColor, bulletLabel, title, detail, stopsTotal, stopsDone, alert,
                    alertColor, target, targetLabel, distance, tip == null ? "" : tip, then == null ? "" : then);
        }
    }

    /**
     * One endpoint of a leg: world coordinates, or a platform carrying the id AND
     * the position and name the SERVER resolved for it. The packet values are the
     * fallback for everything MTR has not synced to this client — which is every
     * platform outside the player's own area, i.e. most of any real journey.
     *
     * <p>A platform position of exactly (0, 0, 0) means "the server did not know
     * either"; likewise an empty name.</p>
     */
    private record Endpoint(boolean isPlatform, long platformId, double x, double y, double z, String name) {
        boolean hasPosition() {
            return x != 0 || y != 0 || z != 0;
        }

        Vec3d packetPosition() {
            return new Vec3d(x, y, z);
        }
    }

    /** A through-run handover: the vehicle continues as {@code routeId} at {@code atPlatformId}. */
    private record Via(long routeId, long atPlatformId, String routeName, String routeLabel,
                       int routeColor, String headsign) {
    }

    /** One server-resolved stop of a ride: what it is called and where it is. */
    private record PacketStop(String name, double x, double y, double z) {
    }

    /**
     * One itinerary step. Unused fields are zero/empty for the type in question;
     * for rides and transfers {@code from}/{@code to} are the board and alight
     * platforms.
     */
    private record Leg(int type, @Nullable Endpoint from, @Nullable Endpoint to,
                       int metres, long routeId, String routeName, String routeLabel, int routeColor,
                       String headsign, int stops, List<Via> vias, List<PacketStop> stopList) {
        static Leg walk(Endpoint from, Endpoint to, int metres) {
            return new Leg(LEG_WALK, from, to, metres, 0, "", "", -1, "", 0, List.of(), List.of());
        }

        static Leg ride(long routeId, String routeName, String routeLabel, int routeColor, String headsign,
                        Endpoint board, Endpoint alight, int stops, List<Via> vias, List<PacketStop> stopList) {
            return new Leg(LEG_RIDE, board, alight, 0, routeId, routeName, routeLabel, routeColor,
                    headsign, stops, vias, stopList);
        }

        static Leg transfer(Endpoint from, Endpoint to, int metres) {
            return new Leg(LEG_TRANSFER, from, to, metres, 0, "", "", -1, "", 0, List.of(), List.of());
        }

        long boardPlatformId() {
            return from == null ? 0 : from.platformId();
        }

        long alightPlatformId() {
            return to == null ? 0 : to.platformId();
        }
    }

    private record Journey(String destination, List<Leg> legs, long plannedArriveMs, Map<Integer, Tip> tips) {
    }

    /** Where to stand on the train for one ride: zone 0 rear, 1 middle, 2 front. */
    private record Tip(int zone, String reason) {
        String text() {
            String where = zone == 2 ? "FRONT" : zone == 0 ? "REAR" : "MIDDLE";
            return Text.translatable("gui.station_announcer.nav.tip", where, reason).getString();
        }
    }

    /**
     * One stretch of a ride under a single route; {@code index} 0 is the boarded
     * route. The route fields are the PACKET's values — the live lookup is redone
     * every snapshot, so a route that syncs mid-journey starts winning immediately.
     */
    private record Segment(int index, long routeId, String routeName, String routeLabel, int routeColor,
                           String headsign, int firstStop, int lastStop) {
    }

    /**
     * One stop of the ride's resolved sequence. {@link #position()} is the whole
     * fallback chain in one place: MTR's live entry when this client has it, the
     * position the server resolved when it does not — which is what keeps the stop
     * countdown advancing outside the synced area. {@code name} is the server's, kept
     * for the intermediate stops the wire carries no id for.
     */
    private record StopRef(long platformId, String name, double x, double y, double z) {
        @Nullable
        Vec3d position() {
            Vec3d live = platformPosition(platformId);
            if (live != null) {
                return live;
            }
            return x != 0 || y != 0 || z != 0 ? new Vec3d(x, y, z) : null;
        }
    }

    /**
     * A ride leg expanded into its stop sequence plus the through-run segments.
     *
     * @param degraded true when MTR could not supply the route's platform order, so
     *                 the sequence came from the packet (or, with no packet stop
     *                 list, is just the two endpoints)
     */
    private record Ride(List<StopRef> stops, List<Segment> segments, boolean degraded) {
        @Nullable
        Segment segmentAt(int stopIndex) {
            Segment found = null;
            for (Segment segment : segments) {
                if (stopIndex >= segment.firstStop()) {
                    found = segment;
                }
            }
            return found == null && !segments.isEmpty() ? segments.get(0) : found;
        }
    }
}
