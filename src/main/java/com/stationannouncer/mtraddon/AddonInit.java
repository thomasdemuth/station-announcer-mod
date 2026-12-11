package com.stationannouncer.mtraddon;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mtraddon.analytics.AnalyticsCommand;
import com.stationannouncer.mtraddon.analytics.AnalyticsRecorder;
import com.stationannouncer.mtraddon.dispatch.DispatchRegistry;
import com.stationannouncer.mtraddon.dispatch.DispatchStreamer;
import com.stationannouncer.mtraddon.dispatch.DispatchWebSetup;
import com.stationannouncer.mtraddon.dispatch.PlayerPositions;
import com.stationannouncer.mtraddon.dispatch.BasemapScanner;
import com.stationannouncer.mtraddon.disruption.DisruptionBroadcaster;
import com.stationannouncer.mtraddon.disruption.DisruptionNetworking;
import com.stationannouncer.mtraddon.disruption.MtrSimulators;
import com.stationannouncer.mtraddon.disruption.StopOverlayEngine;
import com.stationannouncer.mtraddon.nav.NavCommand;
import com.stationannouncer.mtraddon.nav.NavStore;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.util.WorldSavePath;
import java.util.Set;

/**
 * Entry point for the MTR dispatch addon (hold rules today; per-line dwell, lift
 * door sides, driving HUD and platform groups to follow). Registered from
 * {@link com.stationannouncer.StationAnnouncer#onInitialize()} behind
 * {@code isModLoaded("mtr")} like the other MTR modules, so this class — and every
 * {@code org.mtr.*} type the addon touches — is only classloaded when MTR exists.
 */
public final class AddonInit {
    /** How often the held-platform set is compared against what clients were last told. */
    private static final int HOLD_STATE_POLL_TICKS = 10;

    /** What the clients currently believe; the ticker only sends when this changes. */
    private static Set<Long> lastHoldState = Set.of();
    private static Set<Long> lastDoorObstructions = Set.of();
    private static int holdStateCountdown;

    private AddonInit() {
    }

    /** Feature 6: the expiry check + disruption broadcast run once a second. */
    private static final int DISRUPTION_POLL_TICKS = 20;

    private static int disruptionCountdown;

    /** Dispatch map player layer: four captures a second, matching the stream's cadence. */
    private static final int PLAYER_POLL_TICKS = 5;

    private static int playerCountdown;

    /**
     * How long after SERVER_STARTED the automatic basemap scan is kicked off. Fifteen
     * seconds: MTR's simulators are constructed during server start but their data is
     * loaded on their own threads, and the first ticks of a world are the busiest ones.
     */
    private static final int AUTO_SCAN_DELAY_TICKS = 300;

    /** 0 = waiting out the delay, 2 = the automatic basemap pass has been kicked (or is off). */
    private static int autoScanStage;
    private static int autoScanCountdown;
    /** Ticks until the next periodic basemap refresh (after the launch pass). */
    private static int basemapRefreshCountdown;

    public static void register() {
        AddonNetworking.registerServerReceivers();
        WorldSettings.registerServerReceivers(); // hub screen → World settings
        PlatformSchedule.register(); // the platform screen's occupancy data
        DisruptionNetworking.registerServerReceivers();
        // Interline tooling: depot delays, groups, section analysis, suggestions, Apply.
        com.stationannouncer.mtraddon.interline.InterlineService.register();
        // Per-line bullet shape (circle / diamond / square): store, packet, join sync.
        LineStyles.register();
        LineFolders.register(); // line folders (dashboard tree)
        com.stationannouncer.mtraddon.dispatch.Streets.register(); // Street Namer + /streets (Map+ street names)
        // Custom track geometry + tilt: store, packets, sync, depot regeneration, orphan pruning.
        com.stationannouncer.mtr.track.TrackService.register();
        AnalyticsCommand.register();
        com.stationannouncer.mtraddon.schedule.ScheduleExport.register(); // /scheduledump (simulator input)
        com.stationannouncer.mtraddon.schedule.ServicePlans.register(); // service plans → MTR real-time lists
        com.stationannouncer.mtraddon.crew.CrewService.register(); // train crews: roles, buzzer, horn, vigilance
        com.stationannouncer.mtraddon.crew.CrewPa.register(); // conductor PA mic phrases
        // Journey directions: /nav and /navpair. Registered AFTER AnalyticsCommand on
        // purpose — see NavCommand's javadoc for why pairing gets its own ungated root
        // instead of merging into the op-gated /dispatch tree.
        NavCommand.register();

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            AddonServerConfig.get(); // load (and cache) the config before any simulator asks for it
            AddonStore.load(server);
            // Map+ streets: hand-named streets (Street Namer); City Builder Tools roads are read live
            com.stationannouncer.mtraddon.dispatch.StreetStore.load(server);
            // Journey directions: reads nav-tokens.json and captures the addon's single
            // MinecraftServer reference for the /dispatch/api/pair|navigate|navstatus
            // endpoints (Jetty workers have no other way to reach the server).
            NavStore.load(server);
            // Dispatch-map basemap: retains the server and reads only the per-dimension
            // tile INDEXES here — the PNGs are streamed from disk per request.
            BasemapScanner.onServerStarted(server);
            // …and arm the once-per-launch automatic scan (see the ticker below).
            autoScanStage = 0;
            autoScanCountdown = AUTO_SCAN_DELAY_TICKS;
            basemapRefreshCountdown = Math.max(1, AddonServerConfig.get().dispatch.basemapRefreshMinutes) * 1200;
            // Timetable analytics: opens <save>/station-announcer-addon/analytics/, prunes
            // expired day files, replays the recent tail into the metric window and starts
            // the writer thread. A no-op when analytics.enabled is false.
            AnalyticsRecorder.start(server.getSavePath(WorldSavePath.ROOT)
                    .resolve("station-announcer-addon").resolve("analytics").normalize());
            // MTR (our dependency, so it initialized and registered first) has already
            // constructed Main by now; explain in the log when the dispatch UI is absent.
            DispatchWebSetup.logAvailability();
            // …which also means MTR's depots already wrote today's departures BEFORE the
            // store above was read, so the depot delays would be missing until something
            // regenerated them. Re-write the delayed depots' timetables once, on their own
            // simulator threads (and, once per world, turn the old automatic group stagger
            // into stored delays first). No-op when the feature is off or nothing is delayed.
            DepotGroupEngine.startup(server);
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            com.stationannouncer.mtraddon.dispatch.StreetStore.unload();
            AddonStore.flush();
            // Write the paired-browser tokens and drop the server reference the nav
            // endpoints hold, so a late Jetty request answers "server unavailable"
            // instead of touching a stopping server.
            NavStore.stop();
            // Flush the queued analytics events and stop the writer before the simulators go.
            AnalyticsRecorder.stop();
            // Stop the basemap worker (it only publishes whole batches) and drop the
            // retained server/world refs.
            BasemapScanner.onServerStopping();
            // The player layer is live-only; nothing to flush, just forget everybody.
            PlayerPositions.clear();
            // Dispatch teardown before MTR's Main.stop(). Clear the registry FIRST so
            // late servlet requests answer 503 and no new SSE client can register (which
            // would restart the streamer thread we are about to stop), then drop the
            // connected clients and the streamer thread itself.
            DispatchRegistry.clear();
            DispatchStreamer.shutdown();
            com.stationannouncer.mtraddon.dispatch.DispatchEvents.clear();
            // Feature 6: drop the captured Simulator references before MTR stops them.
            MtrSimulators.clear();
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            HoldRuleEngine.clearRuntimeState();
            PlatformGroupEngine.clearRuntimeState();
            DoorObstructionEngine.clearRuntimeState();
            StopOverlayEngine.clearRuntimeState();
            DisruptionBroadcaster.clearRuntimeState();
            DepotGroupEngine.clearRuntimeState();
            lastHoldState = Set.of();
            lastDoorObstructions = Set.of();
            holdStateCountdown = 0;
            disruptionCountdown = 0;
            playerCountdown = 0;
            // Stage 2 = "not armed"; SERVER_STARTED re-arms it for the next world.
            autoScanStage = 2;
            autoScanCountdown = 0;
        });

        // Which platforms are holding a train right now (yellow holding lights)
        // and which vehicles have something stuck in their doors (HUD). Twice a
        // second, and only sent when an answer changes — which, with nothing held
        // or stuck, is never: the whole tick is two isEmpty checks.
        ServerTickEvents.END_SERVER_TICK.register(server -> {
            // The basemap scanner works on its own thread; this only pumps its automatic
            // pass from one dimension to the next. A field read when nothing is queued.
            BasemapScanner.tick();
            // Map+ streets and areas (City Builder Tools + Street Namer), every 10 s
            com.stationannouncer.mtraddon.dispatch.StreetData.tick(server);
            com.stationannouncer.mtraddon.dispatch.StreetStore.tick();
            // The once-per-launch automatic basemap scan: wait out the delay, then kick
            // the scanner's incremental pass (it runs on its own thread from there).
            if (autoScanStage < 2) {
                autoScanTick();
            } else if (--basemapRefreshCountdown <= 0) {
                // the periodic pass: only tiles whose chunks were saved since they were drawn
                int minutes = AddonServerConfig.get().dispatch.basemapRefreshMinutes;
                basemapRefreshCountdown = Math.max(1, minutes) * 1200;
                if (minutes > 0 && AddonServerConfig.get().dispatch.autoScan && BasemapScanner.isIdle()) {
                    BasemapScanner.autoScan(true);
                }
            }
            // The dispatch map's player layer, four times a second. Ahead of the
            // countdown early-return below for the same reason: it is one list walk,
            // and with nobody online it is an isEmpty check.
            if (--playerCountdown <= 0) {
                playerCountdown = PLAYER_POLL_TICKS;
                PlayerPositions.capture(server);
            }
            // Feature 6 shares this ticker (no new per-tick loop): once a second it
            // retires whatever has expired and lets the disruption broadcaster do
            // its (heavily throttled) work. Both calls return after one or two
            // field reads when nothing is configured.
            if (--disruptionCountdown <= 0) {
                disruptionCountdown = DISRUPTION_POLL_TICKS;
                if (AddonStore.expireDue(System.currentTimeMillis())) {
                    DisruptionNetworking.broadcastStopChanges(server);
                    DisruptionNetworking.broadcastDisruptions(server);
                    DisruptionNetworking.broadcastPosters(server); // expired disruptions take their posters
                }
                DisruptionBroadcaster.tick(server);
            }
            if (--holdStateCountdown > 0) {
                return;
            }
            holdStateCountdown = HOLD_STATE_POLL_TICKS;
            Set<Long> held = HoldRuleEngine.heldPlatforms();
            if (!held.equals(lastHoldState)) {
                lastHoldState = held;
                AddonNetworking.broadcastHoldState(server, held);
            }
            Set<Long> obstructed = DoorObstructionEngine.obstructedVehicleIds();
            if (!obstructed.equals(lastDoorObstructions)) {
                lastDoorObstructions = obstructed;
                AddonNetworking.broadcastDoorObstructions(server, obstructed);
            }
        });

        // Late joiners need the current rule/override maps for the GUIs (and future HUDs).
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            AddonNetworking.syncHoldRulesTo(sender);
            AddonNetworking.syncHoldStateTo(sender, lastHoldState);
            AddonNetworking.syncDoorObstructionsTo(sender, lastDoorObstructions);
            AddonNetworking.syncDwellOverridesTo(sender);
            AddonNetworking.syncAnnouncementTemplatesTo(sender);
            AddonNetworking.syncRouteKindsTo(sender);
            AddonNetworking.syncAccessibilityTo(sender);
            AddonNetworking.syncLiftDoorsTo(sender);
            AddonNetworking.syncPlatformGroupsTo(sender);
            AddonNetworking.syncDispatchInfoTo(sender);
            DisruptionNetworking.syncStopChangesTo(sender);
            DisruptionNetworking.syncDisruptionsTo(sender);
            DisruptionNetworking.syncPostersTo(sender);
        });

        StationAnnouncer.LOGGER.info("MTR dispatch addon initialized");
    }

    /**
     * Server thread, every tick until the pass is kicked. {@code BasemapScanner.isIdle()}
     * is the whole handshake, so an operator's own {@code /dispatch basemap scan} simply
     * delays the automatic work instead of colliding with it.
     */
    private static void autoScanTick() {
        if (autoScanStage != 0) {
            return;
        }
        if (--autoScanCountdown > 0) {
            return;
        }
        if (!AddonServerConfig.get().dispatch.autoScan) {
            autoScanStage = 2;
            StationAnnouncer.LOGGER.info("Automatic basemap scanning is off (dispatch.autoScan=false)");
            return;
        }
        if (!BasemapScanner.isIdle()) {
            return; // a manual scan is running; check again next tick
        }
        BasemapScanner.autoScan();
        autoScanStage = 2;
    }
}
