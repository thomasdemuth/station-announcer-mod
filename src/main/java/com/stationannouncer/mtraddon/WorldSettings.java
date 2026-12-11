package com.stationannouncer.mtraddon;

import com.stationannouncer.StationAnnouncer;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import java.lang.reflect.Field;
import java.util.List;

/**
 * The on/off switches of {@link AddonServerConfig} that the in-game "World settings" page (hub screen → World) can
 * flip, so a server owner does not have to edit {@code station-announcer-addon.json} by hand.
 *
 * <p>Only what is listed in {@link #OPTIONS} can be read or written from a client, and only as a boolean; the wire
 * format is the option's INDEX in that list, so APPEND new options, never reorder. Writing needs operator level 2
 * or the singleplayer world (the same rule as the rail presets); anyone may read.</p>
 */
public final class WorldSettings {
    /** C2S, empty: send me the current values. */
    public static final Identifier REQUEST_C2S = StationAnnouncer.id("world_settings_request");
    /** C2S: varint count, then (varint option index, boolean value) pairs. */
    public static final Identifier SET_C2S = StationAnnouncer.id("world_settings_set");
    /** S2C: boolean "you may change these", varint count, then one boolean per option. */
    public static final Identifier STATE_S2C = StationAnnouncer.id("world_settings");

    /**
     * @param key     field path in {@link AddonServerConfig} ("signals.enforceBlocks"), or {@link #OPERATORS_ONLY}
     * @param restart true when the server reads it once at start
     */
    public record Option(String key, String section, String label, String tip, boolean restart) {
    }

    private static final String OPERATORS_ONLY = "editPermission";

    public static final List<Option> OPTIONS = List.of(
            new Option(OPERATORS_ONLY, "Who can edit", "Only operators edit",
                    "Off: anyone in creative or survival can edit platforms, routes and signs, like MTR's dashboard. "
                            + "On: operators only.", false),

            new Option("signals.enabled", "Signals and track", "Trackside signals",
                    "Signals follow the trains and show their colours.", false),
            new Option("signals.enforceBlocks", "Signals and track", "Red signals hold trains",
                    "Automatic trains stop at a red signal.", false),
            new Option("signals.enforceTimers", "Signals and track", "Timers limit speed",
                    "Grade and station timers cap automatic trains to the posted speed.", false),
            new Option("signals.tripManual", "Signals and track", "Trip manual drivers at red",
                    "A manual driver passing a red signal gets the emergency brake.", false),
            new Option("points.enabled", "Signals and track", "Switches throw and lock",
                    "Switches take time to throw and are locked under a train.", false),
            new Option("curves.enabled", "Signals and track", "Curve and switch speeds",
                    "Trains slow for curves and diverging switches. How much: Train rules.", false),
            new Option("curves.limitManual", "Signals and track", "Curve limits for manual drivers",
                    "Manual drivers are braked when well over a curve's limit.", false),

            new Option("crew.enabled", "Manual driving", "Train crew",
                    "Drivers and conductors with the cab HUD, doors and buzzer.", true),
            new Option("crew.startupRequired", "Manual driving", "Start-up routine",
                    "A driver has to start the train up before moving off.", false),
            new Option("crew.incidents", "Manual driving", "Incidents",
                    "Door faults, held doors, sick passengers and passenger alarms on crewed trains.", false),
            new Option("crew.soloConductor", "Manual driving", "Conductor on automatic trains",
                    "A player may work the doors of a train that drives itself.", false),
            new Option("crew.doorsNeedWindow", "Manual driving", "Doors need the cab window",
                    "The conductor opens the cab window before working the doors.", false),
            new Option("crew.zebraPointing", "Manual driving", "Point at the zebra board",
                    "The conductor points at the zebra board before opening the doors.", false),
            new Option("doorObstruction.enabled", "Manual driving", "Door obstructions",
                    "A small chance that something gets stuck in the doors of a crewed train.", false),

            new Option("holdRules.enabled", "Service", "Hold for connections",
                    "Platforms can hold a train while a connecting train arrives.", true),
            new Option("dwellOverrides.enabled", "Service", "Dwell time per route",
                    "Platforms can set a different dwell time for each route.", true),
            new Option("dynamicPlatforms.enabled", "Service", "Platform groups",
                    "Trains can be spread over a group of platforms.", true),
            new Option("depotGroups.enabled", "Service", "Interlining tools",
                    "Depot delays, depot groups and headway suggestions.", true),
            new Option("stopChanges.enabled", "Service", "Temporary stop changes",
                    "Skip or add a stop on a route for a while.", true),
            new Option("disruptions.enabled", "Service", "Disruptions",
                    "Service changes with automatic PA notices, signs and posters.", true),
            new Option("multiDoorLifts.enabled", "Service", "Lift door sides",
                    "Lifts with doors on more than one side.", true),

            new Option("dispatch.enabled", "Web pages", "Dispatch and Map+",
                    "The live dispatch page and the Map+ system map in a browser.", true),
            new Option("dispatch.autoScan", "Web pages", "Scan the map by itself",
                    "The Map+ background map is scanned around the network without being asked.", false),
            new Option("analytics.enabled", "Web pages", "Timetable statistics",
                    "Arrivals and headways are logged for the dispatch page's statistics.", true));

    private WorldSettings() {
    }

    public static void registerServerReceivers() {
        ServerPlayNetworking.registerGlobalReceiver(REQUEST_C2S, (server, player, handler, buf, responseSender) ->
                server.execute(() -> send(server, player)));
        ServerPlayNetworking.registerGlobalReceiver(SET_C2S, (server, player, handler, buf, responseSender) -> {
            int count = Math.min(OPTIONS.size(), buf.readVarInt());
            int[] indexes = new int[count];
            boolean[] values = new boolean[count];
            for (int i = 0; i < count; i++) {
                indexes[i] = buf.readVarInt();
                values[i] = buf.readBoolean();
            }
            server.execute(() -> {
                if (!mayChange(server, player)) {
                    player.sendMessage(Text.literal("World settings are a server setting: operators only."), true);
                    send(server, player);
                    return;
                }
                boolean restart = false;
                int changed = 0;
                for (int i = 0; i < count; i++) {
                    if (indexes[i] < 0 || indexes[i] >= OPTIONS.size()) {
                        continue;
                    }
                    Option option = OPTIONS.get(indexes[i]);
                    if (read(option) != values[i] && write(option, values[i])) {
                        changed++;
                        restart |= option.restart;
                    }
                }
                if (changed > 0) {
                    AddonServerConfig.saveNow();
                    // curve / switch limits are shown client-side from the applied values
                    com.stationannouncer.mtr.Points.resendCurves(server);
                    StationAnnouncer.LOGGER.info("{} changed {} world setting(s)", player.getGameProfile().getName(), changed);
                }
                player.sendMessage(Text.literal(changed == 0 ? "Nothing changed"
                        : restart ? "World settings saved. Some take effect after a server restart."
                        : "World settings saved"), true);
                send(server, player);
            });
        });
    }

    private static boolean mayChange(MinecraftServer server, ServerPlayerEntity player) {
        return player.hasPermissionLevel(2) || server.isSingleplayer();
    }

    private static void send(MinecraftServer server, ServerPlayerEntity player) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(mayChange(server, player));
        buf.writeVarInt(OPTIONS.size());
        for (Option option : OPTIONS) {
            buf.writeBoolean(read(option));
        }
        ServerPlayNetworking.send(player, STATE_S2C, buf);
    }

    private static boolean read(Option option) {
        AddonServerConfig config = AddonServerConfig.get();
        if (option.key.equals(OPERATORS_ONLY)) {
            return "op".equals(config.editPermission);
        }
        try {
            Object[] target = resolve(config, option.key);
            return target != null && ((Field) target[1]).getBoolean(target[0]);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private static boolean write(Option option, boolean value) {
        AddonServerConfig config = AddonServerConfig.get();
        if (option.key.equals(OPERATORS_ONLY)) {
            config.editPermission = value ? "op" : "mtr";
            return true;
        }
        try {
            Object[] target = resolve(config, option.key);
            if (target == null) {
                return false;
            }
            ((Field) target[1]).setBoolean(target[0], value);
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            StationAnnouncer.LOGGER.warn("Could not set world setting {}", option.key, e);
            return false;
        }
    }

    /** {owner object, boolean field} for a "section.field" path, or null when it is not a boolean. */
    private static Object[] resolve(Object root, String path) throws ReflectiveOperationException {
        Object owner = root;
        String[] parts = path.split("\\.");
        for (int i = 0; i < parts.length - 1; i++) {
            owner = owner.getClass().getField(parts[i]).get(owner);
            if (owner == null) {
                return null;
            }
        }
        Field field = owner.getClass().getField(parts[parts.length - 1]);
        return field.getType() == boolean.class ? new Object[]{owner, field} : null;
    }
}
