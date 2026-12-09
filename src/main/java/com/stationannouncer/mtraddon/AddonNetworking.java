package com.stationannouncer.mtraddon;

import com.stationannouncer.StationAnnouncer;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import java.util.Map;

/**
 * Addon networking, following {@link com.stationannouncer.net.AnnouncerNetworking}'s
 * patterns: read everything on the netty thread, act on the server thread, validate
 * before applying, cap every length.
 *
 * <ul>
 *   <li>{@code station_announcer:addon_hold_rules} (S2C) — the full hold-rule map,
 *       sent on join and re-broadcast after every change. Tiny (a handful of longs
 *       per configured platform), and it lets the GUI open with current data and
 *       future HUDs read rules without a round trip.</li>
 *   <li>{@code station_announcer:addon_update_hold_rule} (C2S) — the hold-rule GUI's
 *       Save/Clear. {@code seconds == 0} or an empty watched list clears the rule.
 *       Gated by {@code AddonServerConfig.canEdit} (MTR's rule by default) — these are
 *       dashboard-style dispatch settings, not block edits, so there is no
 *       block-distance check.</li>
 *   <li>{@code station_announcer:addon_hold_state} (S2C) — which platforms are
 *       holding a train right now, so yellow holding lights can show it. Sent on
 *       join and thereafter only when the set actually CHANGES (usually never:
 *       holds are rare and short), a handful of longs each time.</li>
 *   <li>{@code station_announcer:addon_dwell_overrides} (S2C) — the full
 *       per-route dwell override map (Feature 2), sent on join and re-broadcast
 *       after every change so the GUI opens with current data.</li>
 *   <li>{@code station_announcer:addon_update_dwell_overrides} (C2S) — the
 *       per-route dwell GUI's Save. Always carries the FULL set of overridden
 *       routes for one platform (an empty list clears the platform). Same
 *       permission model as the hold-rule packet; route count capped, dwell
 *       clamped to MTR's own platform dwell range (1 s – 600 s).</li>
 *   <li>{@code station_announcer:addon_lift_doors} (S2C) — the full lift door-side
 *       map (Feature 3), sent on join and re-broadcast after every change. One
 *       long + one byte per configured lift. Sent EMPTY when
 *       {@code multiDoorLifts.enabled} is off, which is what keeps the client's
 *       lift-render mixin on the stock path.</li>
 *   <li>{@code station_announcer:addon_update_lift_doors} (C2S) — the door-sides
 *       GUI's Save/Reset: lift id + a 4-bit side mask; mask 0 clears the entry
 *       (back to stock MTR behavior). Same permission model as the others.</li>
 *   <li>{@code station_announcer:addon_platform_groups} (S2C) — the full
 *       platform-group map (Feature 5), sent on join and re-broadcast after
 *       every change. Sent EMPTY while {@code dynamicPlatforms.enabled} is off,
 *       like the lift-door sync. A few longs per configured group.</li>
 *   <li>{@code station_announcer:addon_update_platform_group} (C2S) — the
 *       platform-group GUI's Save/Clear: route id + stop index + the full
 *       member list (empty clears). Structural validation here (op level,
 *       feature flag, size cap, stop-index cap, dedupe, zero ids dropped); the
 *       AUTHORITATIVE semantic validation — members resolve, same station, same
 *       transport mode as the stop's original platform — happens at USE time in
 *       {@link PlatformGroupEngine} on the simulator thread, because route and
 *       platform data live there (and can change any time after a save). The
 *       client picker is constrained to same-station platforms as well.</li>
 * </ul>
 */
public final class AddonNetworking {
    public static final Identifier HOLD_RULES_S2C = StationAnnouncer.id("addon_hold_rules");
    public static final Identifier HOLD_STATE_S2C = StationAnnouncer.id("addon_hold_state");
    public static final Identifier DOOR_OBSTRUCTIONS_S2C = StationAnnouncer.id("addon_door_obstructions");
    public static final Identifier UPDATE_HOLD_RULE_C2S = StationAnnouncer.id("addon_update_hold_rule");
    public static final Identifier DWELL_OVERRIDES_S2C = StationAnnouncer.id("addon_dwell_overrides");
    public static final Identifier ANNOUNCEMENT_TEMPLATES_S2C = StationAnnouncer.id("addon_announcement_templates");
    public static final Identifier ACCESSIBILITY_S2C = StationAnnouncer.id("addon_accessibility");
    public static final Identifier UPDATE_ACCESSIBILITY_C2S = StationAnnouncer.id("addon_update_accessibility");
    public static final Identifier UPDATE_ANNOUNCEMENT_TEMPLATE_C2S = StationAnnouncer.id("addon_update_announcement_template");
    public static final Identifier ROUTE_KINDS_S2C = StationAnnouncer.id("addon_route_kinds");
    public static final Identifier UPDATE_ROUTE_KIND_C2S = StationAnnouncer.id("addon_update_route_kind");
    public static final Identifier UPDATE_DWELL_OVERRIDES_C2S = StationAnnouncer.id("addon_update_dwell_overrides");
    public static final Identifier LIFT_DOORS_S2C = StationAnnouncer.id("addon_lift_doors");
    public static final Identifier UPDATE_LIFT_DOORS_C2S = StationAnnouncer.id("addon_update_lift_doors");
    public static final Identifier PLATFORM_GROUPS_S2C = StationAnnouncer.id("addon_platform_groups");
    public static final Identifier DISPATCH_INFO_S2C = StationAnnouncer.id("addon_dispatch_info");
    public static final Identifier UPDATE_PLATFORM_GROUP_C2S = StationAnnouncer.id("addon_update_platform_group");

    /** Cap on watched platforms per rule (also the GUI's picker cap). */
    public static final int MAX_WATCHED = 16;
    public static final int MIN_HOLD_WINDOW_SECONDS = 5;
    public static final int MAX_HOLD_WINDOW_SECONDS = 120;
    /** How long the held train keeps waiting after a watched train lands (0 = release on arrival). */
    public static final int MAX_TRANSFER_SECONDS = 120;
    /** Suggested transfer time preselected for brand-new rules in the GUI. */
    public static final int DEFAULT_TRANSFER_SECONDS = 20;

    /** Cap on overridden routes per platform in one save packet. */
    public static final int MAX_ROUTE_OVERRIDES = 32;
    /**
     * Dwell clamp, mirroring MTR's own platform dwell range: the PlatformScreen
     * sliders allow 0.5 s – 600 s (MAX_DWELL_TIME = 1200 half-seconds); we floor
     * at a full second per the addon spec.
     */
    /** A station has at most a handful of platforms; 64 is far beyond any real one. */
    public static final int MAX_ACCESSIBLE_PLATFORMS = 64;

    /** Announcement templates are short spoken lines, not documents. */
    public static final int MAX_TEMPLATE_LENGTH = 500;

    public static final int MIN_DWELL_MILLIS = 1_000;
    public static final int MAX_DWELL_MILLIS = 600_000;

    /** Cap on member platforms per platform group (Feature 5, per spec). */
    public static final int MAX_GROUP_SIZE = 8;
    /** Sanity cap on a group key's stop index (bounds the snapshot's per-route array). */
    public static final int MAX_STOP_INDEX = 4_096;

    private AddonNetworking() {
    }

    public static void registerServerReceivers() {
        ServerPlayNetworking.registerGlobalReceiver(UPDATE_HOLD_RULE_C2S, (server, player, handler, buf, responseSender) -> {
            long platformId = buf.readLong();
            int seconds = buf.readVarInt();
            int transferSeconds = buf.readVarInt();
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_WATCHED) {
                return; // malformed — drop without touching anything
            }
            long[] watched = new long[count];
            for (int i = 0; i < count; i++) {
                watched[i] = buf.readLong();
            }

            server.execute(() -> {
                if (!AddonServerConfig.canEdit(player)) {
                    return;
                }
                if (seconds <= 0 || watched.length == 0) {
                    AddonStore.clearHoldRule(platformId);
                } else {
                    int clamped = Math.max(MIN_HOLD_WINDOW_SECONDS, Math.min(MAX_HOLD_WINDOW_SECONDS, seconds));
                    int clampedTransfer = Math.max(0, Math.min(MAX_TRANSFER_SECONDS, transferSeconds));
                    AddonStore.setHoldRule(platformId, dedupe(watched, platformId), clamped, clampedTransfer);
                }
                broadcastHoldRules(server);
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_DWELL_OVERRIDES_C2S, (server, player, handler, buf, responseSender) -> {
            long platformId = buf.readLong();
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_ROUTE_OVERRIDES) {
                return; // malformed — drop without touching anything
            }
            long[] routeIds = new long[count];
            int[] millis = new int[count];
            byte[] sources = new byte[count];
            for (int i = 0; i < count; i++) {
                routeIds[i] = buf.readLong();
                millis[i] = buf.readVarInt();
                sources[i] = buf.readByte();
            }
            // The platform screen asks for a depot regeneration when it changed anything
            // that is baked into the path (dwell, platform groups).
            boolean regenerate = buf.readBoolean();

            server.execute(() -> {
                if (!AddonServerConfig.canEdit(player)) {
                    return;
                }
                // LinkedHashMap keeps the GUI's order and drops duplicate route ids
                // (last write wins). Clamp to MTR's own dwell range.
                Map<Long, Long> byRoute = new java.util.LinkedHashMap<>();
                Map<Long, Byte> bySource = new java.util.LinkedHashMap<>();
                for (int i = 0; i < routeIds.length; i++) {
                    long clamped = Math.max(MIN_DWELL_MILLIS, Math.min(MAX_DWELL_MILLIS, millis[i]));
                    byRoute.put(routeIds[i], clamped);
                    byte source = sources[i] == AddonStore.DWELL_SOURCE_INTERLINE || sources[i] == AddonStore.DWELL_SOURCE_MANUAL
                            ? sources[i] : AddonStore.DWELL_SOURCE_UNKNOWN;
                    bySource.put(routeIds[i], source);
                }
                AddonStore.setDwellOverrides(platformId, byRoute, bySource);
                broadcastDwellOverrides(server);
                if (regenerate) {
                    PlatformSchedule.regenerateFor(server, player.getServerWorld(), platformId);
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_ANNOUNCEMENT_TEMPLATE_C2S, (server, player, handler, buf, responseSender) -> {
            long routeId = buf.readLong();
            String template = buf.readString(MAX_TEMPLATE_LENGTH);

            server.execute(() -> {
                if (!AddonServerConfig.canEdit(player)) {
                    return;
                }
                AddonStore.setAnnouncementTemplate(routeId, template.trim());
                broadcastAnnouncementTemplates(server);
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_ROUTE_KIND_C2S, (server, player, handler, buf, responseSender) -> {
            long routeId = buf.readLong();
            String kind = buf.readString(RouteKinds.MAX_LENGTH);

            server.execute(() -> {
                if (!AddonServerConfig.canEdit(player)) {
                    return;
                }
                AddonStore.setRouteKind(routeId, kind);
                broadcastRouteKinds(server);
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_ACCESSIBILITY_C2S, (server, player, handler, buf, responseSender) -> {
            long stationId = buf.readLong();
            boolean accessible = buf.readBoolean();
            int count = buf.readVarInt();
            if (count < 0 || count > MAX_ACCESSIBLE_PLATFORMS) {
                return;
            }
            long[] platformIds = new long[count];
            for (int i = 0; i < count; i++) {
                platformIds[i] = buf.readLong();
            }

            server.execute(() -> {
                if (!AddonServerConfig.canEdit(player)) {
                    return;
                }
                AddonStore.setAccessibility(stationId, accessible, platformIds);
                broadcastAccessibility(server);
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_LIFT_DOORS_C2S, (server, player, handler, buf, responseSender) -> {
            long liftId = buf.readLong();
            int mask = buf.readByte() & 0x0F;

            server.execute(() -> {
                if (!AddonServerConfig.get().multiDoorLifts.enabled
                        || !AddonServerConfig.canEdit(player)) {
                    return;
                }
                // mask 0 clears the entry (setLiftDoors treats all-off as clear).
                AddonStore.setLiftDoors(liftId, LiftDoorSides.fromMask(mask));
                broadcastLiftDoors(server);
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_PLATFORM_GROUP_C2S, (server, player, handler, buf, responseSender) -> {
            long routeId = buf.readLong();
            int stopIndex = buf.readVarInt();
            int count = buf.readVarInt();
            if (stopIndex < 0 || stopIndex > MAX_STOP_INDEX || count < 0 || count > MAX_GROUP_SIZE) {
                return; // malformed — drop without touching anything
            }
            long[] members = new long[count];
            for (int i = 0; i < count; i++) {
                members[i] = buf.readLong();
            }

            server.execute(() -> {
                if (!AddonServerConfig.get().dynamicPlatforms.enabled
                        || !AddonServerConfig.canEdit(player)) {
                    return;
                }
                // Structural cleanup: dedupe + drop zero ids; empty result clears
                // the group. Semantic validation (same station / transport mode /
                // resolvable) is enforced at generation time on the simulator
                // thread — see the class javadoc.
                AddonStore.setPlatformGroup(routeId, stopIndex, dedupeMembers(members));
                broadcastPlatformGroups(server);
            });
        });
    }

    /** Drops duplicates and zero ids from a group member list. */
    private static long[] dedupeMembers(long[] members) {
        long[] result = new long[members.length];
        int size = 0;
        outer:
        for (long id : members) {
            if (id == 0) {
                continue;
            }
            for (int i = 0; i < size; i++) {
                if (result[i] == id) {
                    continue outer;
                }
            }
            result[size++] = id;
        }
        return size == members.length ? result : java.util.Arrays.copyOf(result, size);
    }

    /** Drops duplicates and the ruled platform itself (watching yourself is meaningless). */
    private static long[] dedupe(long[] watched, long platformId) {
        long[] result = new long[watched.length];
        int size = 0;
        outer:
        for (long id : watched) {
            if (id == platformId) {
                continue;
            }
            for (int i = 0; i < size; i++) {
                if (result[i] == id) {
                    continue outer;
                }
            }
            result[size++] = id;
        }
        return size == watched.length ? result : java.util.Arrays.copyOf(result, size);
    }

    // ------------------------------------------------------------------ sync

    /** On join, through the connection event's sender. */
    public static void syncHoldRulesTo(PacketSender sender) {
        sender.sendPacket(HOLD_RULES_S2C, buildHoldRulesBuf());
    }

    /** After a change, to everyone (the map is tiny). */
    public static void broadcastHoldRules(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, HOLD_RULES_S2C, buildHoldRulesBuf());
        }
    }

    private static PacketByteBuf buildHoldRulesBuf() {
        Map<Long, AddonSnapshots.HoldRule> rules = AddonStore.holdRulesView();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(rules.size());
        rules.forEach((platformId, rule) -> {
            buf.writeLong(platformId);
            buf.writeVarInt(rule.seconds());
            buf.writeVarInt(rule.transferSeconds());
            buf.writeVarInt(rule.watched().length);
            for (long watched : rule.watched()) {
                buf.writeLong(watched);
            }
        });
        return buf;
    }

    // ------------------------------------------------------------ hold state

    /** On join, through the connection event's sender. */
    public static void syncHoldStateTo(PacketSender sender, java.util.Set<Long> heldPlatforms) {
        sender.sendPacket(HOLD_STATE_S2C, buildHoldStateBuf(heldPlatforms));
    }

    /** On change, to everyone: a handful of longs, and normally an empty list. */
    public static void broadcastHoldState(MinecraftServer server, java.util.Set<Long> heldPlatforms) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, HOLD_STATE_S2C, buildHoldStateBuf(heldPlatforms));
        }
    }

    private static PacketByteBuf buildHoldStateBuf(java.util.Set<Long> heldPlatforms) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(heldPlatforms.size());
        for (long platformId : heldPlatforms) {
            buf.writeLong(platformId);
        }
        return buf;
    }

    // ---------------------------------------------------- door obstructions

    /** On join, so a late joiner sees an obstruction already in progress. */
    public static void syncDoorObstructionsTo(PacketSender sender, java.util.Set<Long> obstructedVehicleIds) {
        sender.sendPacket(DOOR_OBSTRUCTIONS_S2C, buildDoorObstructionsBuf(obstructedVehicleIds));
    }

    /** Whenever the ticker sees the obstructed-vehicle set change. */
    public static void broadcastDoorObstructions(MinecraftServer server, java.util.Set<Long> obstructedVehicleIds) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, DOOR_OBSTRUCTIONS_S2C, buildDoorObstructionsBuf(obstructedVehicleIds));
        }
    }

    private static PacketByteBuf buildDoorObstructionsBuf(java.util.Set<Long> obstructedVehicleIds) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(obstructedVehicleIds.size());
        for (long vehicleId : obstructedVehicleIds) {
            buf.writeLong(vehicleId);
        }
        return buf;
    }

    /**
     * On join: tell the client where the dispatch web UI lives. One int — the game
     * server's MTR webserver port, or -1 when dispatch is disabled or the webserver
     * is off. The client combines it with the address it is already connected to;
     * MTR's own dashboard map button can't be reused because in multiplayer it
     * points at the CLIENT-SIDE proxy webserver, which does not carry our servlets.
     */
    public static void syncDispatchInfoTo(PacketSender sender) {
        PacketByteBuf buf = PacketByteBufs.create();
        int port = -1;
        if (AddonServerConfig.get().dispatch.enabled) {
            int serverPort = org.mtr.mod.Init.getServerPort();
            port = serverPort > 0 ? serverPort : -1;
        }
        buf.writeInt(port);
        sender.sendPacket(DISPATCH_INFO_S2C, buf);
    }

    /** On join, through the connection event's sender. */
    public static void syncDwellOverridesTo(PacketSender sender) {
        sender.sendPacket(DWELL_OVERRIDES_S2C, buildDwellOverridesBuf());
    }

    /** After a change, to everyone (a few longs per configured platform). */
    public static void broadcastDwellOverrides(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, DWELL_OVERRIDES_S2C, buildDwellOverridesBuf());
        }
    }

    /** On join, through the connection event's sender. */
    public static void syncAccessibilityTo(PacketSender sender) {
        sender.sendPacket(ACCESSIBILITY_S2C, buildAccessibilityBuf());
    }

    /** After a change, to everyone (a long + a few longs per step-free station). */
    public static void broadcastAccessibility(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, ACCESSIBILITY_S2C, buildAccessibilityBuf());
        }
    }

    /** On join, through the connection event's sender. */
    public static void syncAnnouncementTemplatesTo(PacketSender sender) {
        sender.sendPacket(ANNOUNCEMENT_TEMPLATES_S2C, buildAnnouncementTemplatesBuf());
    }

    /** After a change, to everyone (a long + short string per configured route). */
    public static void broadcastAnnouncementTemplates(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, ANNOUNCEMENT_TEMPLATES_S2C, buildAnnouncementTemplatesBuf());
        }
    }

    /** On join, through the connection event's sender. */
    public static void syncRouteKindsTo(PacketSender sender) {
        sender.sendPacket(ROUTE_KINDS_S2C, buildRouteKindsBuf());
    }

    /** After a change, to everyone (a long + a short id per marked route). */
    public static void broadcastRouteKinds(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, ROUTE_KINDS_S2C, buildRouteKindsBuf());
        }
    }

    private static PacketByteBuf buildRouteKindsBuf() {
        Map<Long, String> kinds = AddonStore.routeKindsView();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(kinds.size());
        kinds.forEach((routeId, kind) -> {
            buf.writeLong(routeId);
            buf.writeString(kind, RouteKinds.MAX_LENGTH);
        });
        return buf;
    }

    /** On join, through the connection event's sender. */
    public static void syncLiftDoorsTo(PacketSender sender) {
        sender.sendPacket(LIFT_DOORS_S2C, buildLiftDoorsBuf());
    }

    /** After a change, to everyone (one long + one byte per configured lift). */
    public static void broadcastLiftDoors(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, LIFT_DOORS_S2C, buildLiftDoorsBuf());
        }
    }

    private static PacketByteBuf buildLiftDoorsBuf() {
        PacketByteBuf buf = PacketByteBufs.create();
        if (!AddonServerConfig.get().multiDoorLifts.enabled) {
            // Feature off: an empty map keeps every client on MTR's stock render path.
            buf.writeVarInt(0);
            return buf;
        }
        Map<Long, LiftDoorSides> doors = AddonStore.liftDoorsView();
        buf.writeVarInt(doors.size());
        doors.forEach((liftId, sides) -> {
            buf.writeLong(liftId);
            buf.writeByte(sides.mask());
        });
        return buf;
    }

    /** On join, through the connection event's sender. */
    public static void syncPlatformGroupsTo(PacketSender sender) {
        sender.sendPacket(PLATFORM_GROUPS_S2C, buildPlatformGroupsBuf());
    }

    /** After a change, to everyone (a few longs per configured group). */
    public static void broadcastPlatformGroups(MinecraftServer server) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            ServerPlayNetworking.send(player, PLATFORM_GROUPS_S2C, buildPlatformGroupsBuf());
        }
    }

    private static PacketByteBuf buildPlatformGroupsBuf() {
        PacketByteBuf buf = PacketByteBufs.create();
        if (!AddonServerConfig.get().dynamicPlatforms.enabled) {
            // Feature off: an empty map keeps the GUI from offering dead edits.
            buf.writeVarInt(0);
            return buf;
        }
        Map<String, long[]> groups = AddonStore.platformGroupsView();
        // Malformed keys are filtered on load/save, but count defensively.
        int valid = 0;
        for (String key : groups.keySet()) {
            if (PlatformGroupEngine.parseGroupKey(key) != null) {
                valid++;
            }
        }
        buf.writeVarInt(valid);
        groups.forEach((key, members) -> {
            long[] parsed = PlatformGroupEngine.parseGroupKey(key);
            if (parsed == null) {
                return;
            }
            buf.writeLong(parsed[0]);
            buf.writeVarInt((int) parsed[1]);
            buf.writeVarInt(members.length);
            for (long member : members) {
                buf.writeLong(member);
            }
        });
        return buf;
    }

    private static PacketByteBuf buildAccessibilityBuf() {
        Map<Long, long[]> accessibility = AddonStore.accessibilityView();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(accessibility.size());
        accessibility.forEach((stationId, platforms) -> {
            buf.writeLong(stationId);
            buf.writeVarInt(platforms.length);
            for (long platform : platforms) {
                buf.writeLong(platform);
            }
        });
        return buf;
    }

    private static PacketByteBuf buildAnnouncementTemplatesBuf() {
        Map<Long, String> templates = AddonStore.announcementTemplatesView();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(templates.size());
        templates.forEach((routeId, template) -> {
            buf.writeLong(routeId);
            buf.writeString(template, MAX_TEMPLATE_LENGTH);
        });
        return buf;
    }

    private static PacketByteBuf buildDwellOverridesBuf() {
        Map<Long, java.util.LinkedHashMap<Long, Long>> overrides = AddonStore.dwellOverridesView();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(overrides.size());
        overrides.forEach((platformId, byRoute) -> {
            buf.writeLong(platformId);
            buf.writeVarInt(byRoute.size());
            byRoute.forEach((routeId, millis) -> {
                buf.writeLong(routeId);
                buf.writeVarInt(millis.intValue());
                buf.writeByte(AddonStore.dwellSource(platformId, routeId));
            });
        });
        return buf;
    }
}
