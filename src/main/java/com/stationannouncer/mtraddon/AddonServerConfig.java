package com.stationannouncer.mtraddon;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.stationannouncer.StationAnnouncer;
import net.fabricmc.loader.api.FabricLoader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Server-side settings for the MTR dispatch addon, stored at
 * {@code config/station-announcer-addon.json}. One section per feature, each with
 * its own {@code enabled} flag plus tunables; delete the file to regenerate defaults.
 *
 * <p>{@link #get()} is a volatile read after the first load because it is called
 * from MTR's <em>simulator threads</em> (the hold-rule mixin runs there) — a
 * synchronized getter would serialize every vehicle departure behind one lock.</p>
 */
public class AddonServerConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static volatile AddonServerConfig instance;

    /**
     * Who may edit addon settings through the GUIs (platform/route screens, line folders,
     * line styles, holds, groups, disruptions, train PA): {@code "mtr"} = MTR's own rule,
     * anyone in creative or survival (like MTR's dashboard); {@code "op"} = op level
     * {@link #editPermissionLevel} only. Commands always need the op level.
     */
    public String editPermission = "mtr";

    /** Op level for commands, and for GUI edits when {@link #editPermission} is "op". */
    public int editPermissionLevel = 2;

    /** True when this player may save edits made in the addon's screens. */
    public static boolean canEdit(net.minecraft.server.network.ServerPlayerEntity player) {
        AddonServerConfig config = get();
        if (player.hasPermissionLevel(config.editPermissionLevel)) {
            return true;
        }
        if ("op".equals(config.editPermission)) {
            return false;
        }
        net.minecraft.world.GameMode mode = player.interactionManager.getGameMode();
        return mode == net.minecraft.world.GameMode.CREATIVE || mode == net.minecraft.world.GameMode.SURVIVAL;
    }

    /** Feature 1 — hold trains at a platform while a connecting train is approaching a watched platform. */
    public HoldRules holdRules = new HoldRules();

    /** Random door obstructions — a low chance that something gets stuck in the doors on departure. Crewed trains only (a rider holding a driver or guard key). */
    public DoorObstruction doorObstruction = new DoorObstruction();

    /** Feature 2 — per-route dwell time overrides at platforms. */
    public DwellOverrides dwellOverrides = new DwellOverrides();

    /** Feature 3 — multi-sided, multi-door elevators. */
    public MultiDoorLifts multiDoorLifts = new MultiDoorLifts();

    /** Feature 5 — dynamic platform selection (platform groups + generation-time rotation). */
    public DynamicPlatforms dynamicPlatforms = new DynamicPlatforms();

    /** Dispatch web UI — real-time network/train map served from MTR's own webserver. */
    public Dispatch dispatch = new Dispatch();

    /** Timetable &amp; headway analytics — per-train arrival/departure logging and derived metrics. */
    public Analytics analytics = new Analytics();

    /** Feature 6a — temporary stop changes (skip a stop / add a stop) as a runtime route overlay. */
    public StopChanges stopChanges = new StopChanges();

    /** Feature 6b — service disruptions with automatic PA and sign broadcasting. */
    public Disruptions disruptions = new Disruptions();

    /** Interline tooling — depot delays, depot groups, interline sections and headway suggestions (kept under the old "depotGroups" key so existing config files carry over). */
    public DepotGroups depotGroups = new DepotGroups();

    /** Trackside signals (NYC automatic / home / dwarf) and their grade and station timers. */
    public Signals signals = new Signals();

    public static class Signals {
        /** Master switch; when false signals show nothing and the vehicle hook returns on one field read. */
        public boolean enabled = true;
        /** Automatic trains are held to a timer's posted speed over its timed stretch (and brake for it). */
        public boolean enforceTimers = true;
        /** Automatic trains stop at a red block signal (another train in the block ahead); station timers excepted. */
        public boolean enforceBlocks = true;
        /** A manual driver who passes a red signal (timer or block) gets the emergency brake until stopped. */
        public boolean tripManual = true;
        /** A timer clears this many seconds before a train running at the posted speed reaches it. */
        public double clearLeadSeconds = 2.0;
        /**
         * The last signal before unsignalled track (no signal of ours ahead, no linked block end) guards only this
         * many metres, so a line signalled in one place does not hold trains for something far down the plain track.
         */
        public double openBlockMeters = 400;
        /**
         * Empty signal blocks kept between a train and the one ahead (0–3, "Train rules" screen, {@code /signalroom}).
         * 1 = the default: the signal behind an occupied block's own signal is red too, so a following train
         * waits one whole block back. 0 = it runs up to the signal right behind the train ahead.
         */
        public volatile int clearBlocks = 1;
    }

    /** Points (switches): throw time and locking. */
    public Points points = new Points();

    public static class Points {
        /** Master switch; when false every switch is instant and never holds a train (MTR's own behaviour). */
        public boolean enabled = true;
        /** Seconds a switch takes to move; a point machine block can override it per switch. 0 = instant. */
        public double throwSeconds = 3.0;
    }

    /** Speed limits through curves and switches, worked out from the track's own radius (and cant). */
    public Curves curves = new Curves();

    public static class Curves {
        /** Master switch; when false trains run at the rail's own speed limit everywhere (MTR's own behaviour). */
        public boolean enabled = true;
        /**
         * Sideways acceleration a passenger may feel in a curve, m/s². The limit is sqrt(this × radius) (+ cant):
         * 1.0 gives about 25 km/h at a 50 m radius, 36 km/h at 100 m, 51 km/h at 200 m, 80 km/h at 500 m.
         * Real metros run 0.6–1.0; raise it for faster, more game-like running.
         */
        public double lateralAccel = 1.0;
        /**
         * How strictly the limits above are applied, 0–100 % (slider in the switch screen, {@code /curvespeeds}).
         * 100 = real physics: the limits as worked out, held until the whole train is clear (slower than walking
         * on tight curves). 50 = Minecraft scale, the default: MTR trains accelerate about 4× a real train, so
         * limits are twice as fast (4× the sideways acceleration), the lowest is 30 km/h and half the train must
         * be clear. 0 = arcade: three times as fast, lowest 45 km/h, lifted as soon as the front is clear.
         */
        public volatile int realism = 50;
        /**
         * MTR's timetable allows for the curve limits (it is worked out by driving the path at them), so trains
         * held to them are not late on every trip. Applies when MTR rebuilds a depot's path (world load, refresh).
         */
        public boolean padTimetable = true;
        /**
         * Longest a train that is ahead of its timetable waits at ONE platform for the clock (seconds; 0 = MTR's
         * own rule, no limit). MTR measures lateness modulo the departure interval, so a train later than half
         * the interval counts as early and stood at a platform for minutes with a queue behind it. Only applies
         * while curve speeds or red holds are on.
         */
        public volatile int maxEarlyWaitSeconds = 45;
        /** No curve is limited below this (km/h), so depot loops don't crawl. */
        public int minKmh = 15;
        /** The reduced speed is held until the whole train has left the curve or switch, not just its front. */
        public boolean holdUntilClear = true;
        /** Extra cap on the diverging tracks of a switch, km/h (0 = their curve radius alone decides). */
        public int divergingKmh = 0;
        /** Manual drivers are held to the same limits: above it by more than a few km/h the train brakes itself. */
        public boolean limitManual = true;
    }

    /** Train crews for manual driving: driver / guard roles, buzzer interlocks, vigilance, horns. */
    public Crew crew = new Crew();

    public static class Crew {
        /** Master switch; when false the crew mixins no-op with a single field read and no roles are accepted. */
        public boolean enabled = true;

        /** With a guard aboard, the driver cannot take power at a stop until the guard buzzes "ready" after closing the doors. */
        public boolean driverWaitsForGuard = true;

        /** With a driver aboard, the guard cannot close the doors at a stop until the driver has buzzed. */
        public boolean guardWaitsForDriver = false;

        /** With a guard aboard, only the guard works the doors (the driver's door key is ignored). */
        public boolean guardOwnsDoors = true;

        /**
         * Vigilance (deadman) policy: {@code "player"} = each driver chooses in their own settings,
         * {@code "required"} = always on (at the driver's interval, or {@link #vigilanceDefaultSeconds}),
         * {@code "off"} = never.
         */
        public String vigilance = "player";

        /** Interval used when vigilance is required and the driver has turned theirs off. */
        public int vigilanceDefaultSeconds = 45;

        /** Warning time before the emergency brake fires. */
        public int vigilanceWarningSeconds = 6;

        /**
         * A driver must run the short startup ritual (key in, battery, brake test) before the train
         * takes power — once per driver per train. Players can skip it in their own settings.
         */
        public boolean startupRequired = true;

        /** Random incidents on crewed trains (small delays only): door fault, held by control, sick passenger, passenger alarm. */
        public boolean incidents = true;
        /** Chance per door close at a stop that a door will not lock until the crew cuts it out. */
        public int doorFaultPercent = 2;
        /** Chance per platform arrival of being held by control. */
        public int heldPercent = 3;
        public int heldMinSeconds = 8;
        public int heldMaxSeconds = 25;
        /** Chance per platform arrival of a sick passenger (doors stay open). */
        public int sickPassengerPercent = 1;
        public int sickPassengerMinSeconds = 30;
        public int sickPassengerMaxSeconds = 60;
        /** Expected passenger alarms (emergency brake) per hour of driving. */
        public double passengerAlarmPerHour = 0.5;

        /** How far a horn carries, in blocks (players further away are not sent it). */
        public int hornRange = 160;
        /** Conductor (CONDUCTOR_PLAN.md): a guard closes the REAR part, then the FRONT part (split at the guard's car). */
        public boolean twoPartDoors = true;
        /** The guard's door key only works with the window down (leaning out), NYCT style. */
        public boolean doorsNeedWindow = true;
        /** Where a zebra board is in sight of the conductor's spot, it must be pointed at before the doors open. */
        public boolean zebraPointing = true;
        /** A guard alone on an AUTOMATIC train works its doors; the train waits for the guard's buzz. */
        public boolean soloConductor = true;
        /** Solo conductor backstop: the train leaves this long after its departure time even if the guard never closes up. */
        public int soloMaxWaitSeconds = 120;
    }

    public static class DepotGroups {
        /**
         * Master switch for the interline tooling: per-depot departure delays, depot
         * groups, interline section detection and the headway suggestions. When false
         * the departure hook returns 0 on a single field read (MTR's timetable is
         * written untouched) and every edit is refused. Turning it off leaves delays
         * already written into the sidings' departure lists in place until the next
         * depot regeneration — the timetable is baked, the same rule as dwell
         * overrides and platform groups.
         */
        public boolean enabled = true;

        /**
         * Consecutive platforms two lines must share, in the same order, before the
         * stretch counts as an interline section. Clamped 1–16; 1 also reports single
         * shared platforms.
         */
        public int minSharedStops = 2;

        /**
         * Highest depot frequency a headway target may write, in MTR's slider units
         * (4 = one train per nominal hour). 20 is the top of MTR's own depot slider, so a
         * suggested value can still be edited there. Clamped 1–80.
         */
        public int maxFrequency = 20;

        /**
         * Longest extra dwell (platform hold) a suggestion may add at one stop. 200 s is one
         * headway at MTR's slowest frequency on the default day, which is the most a
         * turnaround hold ever needs to re-phase a line. Clamped 0–600 s.
         */
        public int maxDwellPadSeconds = 200;

        /**
         * Allow the dispatch web page to APPLY suggestions and delays. Only a browser paired
         * with /navpair whose player has {@code editPermissionLevel} can; off = preview only.
         */
        public boolean webApply = true;

        /** Cap on reported sections per dimension (largest first). Clamped 1–500. */
        public int maxSections = 200;

        /** Maximum number of stored depot groups. Clamped 1–64. */
        public int maxGroups = 16;

        /** Maximum member depots per group. Clamped 2–32. */
        public int maxDepotsPerGroup = 8;

        /** Maximum group name length. Clamped 1–64. */
        public int maxNameLength = 48;
    }

    public static class StopChanges {
        /**
         * Master switch for the temporary stop overlay. When false the two Depot
         * hooks bail on a single field read, edits are refused and the S2C sync
         * sends an empty map. Turning it off leaves already-generated paths alone
         * until the next depot regeneration — the path is baked, the same rule as
         * dwell overrides and platform groups.
         */
        public boolean enabled = true;

        /** Cap on temporary changes (skips + additions together) per route. */
        public int maxPerRoute = 8;

        /** Longest duration a temporary change may be given, in minutes (0 = "until turned off" is always allowed). */
        public int maxDurationMinutes = 10_080; // one week
    }

    public static class Disruptions {
        /**
         * Master switch. When false nothing is scanned, announced or pushed: the
         * once-a-second ticker returns on one field read, disruption edits are
         * refused and the S2C sync sends an empty list.
         */
        public boolean enabled = true;

        /** How often each affected station's PA announces a disruption, in minutes. Clamped 1–120. */
        public int announceIntervalMinutes = 5;

        /** Maximum number of stored disruptions. Clamped 1–128. */
        public int maxActive = 16;

        /** Maximum announcement text length. Clamped 16–512 (the PA text cap). */
        public int maxMessageLength = 240;

        /** Maximum affected lines per disruption. Clamped 1–64. */
        public int maxRoutesPerDisruption = 16;

        /** Maximum stored service change posters across all disruptions. Clamped 1–256. */
        public int maxPosters = 64;

        /**
         * How often the affected-station set is recomputed on the simulator threads
         * when nothing has been edited (it is also recomputed immediately after any
         * edit). Clamped 30–3600 seconds.
         */
        public int stationRescanSeconds = 300;

        /**
         * How often linked PIDS displays get the alert re-pushed, in seconds — the
         * live message is a timed banner on the renderer side, so it needs
         * refreshing to stay visible. Clamped 5–600.
         */
        public int displayRefreshSeconds = 30;

        /**
         * Also drive standalone PA Station Announcer blocks (not just PA Control
         * Boxes) that stand inside an affected station. Off by default: control
         * boxes are the station-wide PA, announcers are usually one-off props.
         */
        public boolean includeStandaloneAnnouncers = false;
    }

    public static class HoldRules {
        /** Master switch; when false the startUp mixin no-ops with a single field read. */
        public boolean enabled = true;

        /** How long a watched platform's computed "next arrival" is reused before re-querying (ms). */
        public int holdArrivalCacheMillis = 500;

        /** Deadlock guard: a train is never held longer than this per stop, rule or not. */
        public int maxHoldSeconds = 120;
    }

    public static class DoorObstruction {
        /** Master switch; when false the startUp/riding mixin paths no-op with a single field read. */
        public boolean enabled = true;

        /** Chance (percent, 0–100) that a departure's door close gets something stuck in it. */
        public int chancePercent = 3;

        /** Shortest stuck time in seconds (the actual duration is uniform in [min, max]). */
        public int minSeconds = 2;

        /** Longest stuck time in seconds. */
        public int maxSeconds = 6;
    }

    public static class DwellOverrides {
        /**
         * Master switch; when false the Siding path-generation mixins no-op with a
         * single field read. Turning it off leaves already-baked overrides in MTR's
         * saved siding paths until the next depot regeneration (the path is baked —
         * same rule as editing an override).
         */
        public boolean enabled = true;
    }

    public static class MultiDoorLifts {
        /**
         * Master switch; when false the C2S save packet is ignored and the S2C
         * sync sends an empty map, so clients (whose render mixin only takes
         * over while at least one lift is configured) fall back to MTR's stock
         * lift rendering entirely. Read at startup like the other flags —
         * changing it needs a server restart plus client rejoin.
         */
        public boolean enabled = true;
    }

    public static class DynamicPlatforms {
        /**
         * Master switch for platform groups AND the generation-time platform
         * rotation; when false the Depot mixin hooks no-op with a single field
         * read, group saves are refused and the S2C sync sends an empty map.
         * Turning it off leaves the last generated paths (with their swapped
         * platforms) untouched until the next depot regeneration — the path is
         * baked, same rule as the dwell overrides. There is deliberately NO
         * {@code experimentalRuntimeSwitch} key: runtime platform switching was
         * not implemented (see PROGRESS.md, Feature 5), and a dead config key
         * would be dishonest.
         */
        public boolean enabled = true;
    }

    public static class Dispatch {
        /**
         * Master switch; when false the {@code Main}-constructor mixin bails out with a
         * single field read and the dispatch servlets are never registered on MTR's
         * webserver. Read once per server start (the webserver only exists between
         * server start and stop), so toggling needs a server restart.
         */
        public boolean enabled = true;

        /**
         * How often the SSE stream samples each subscribed dimension and pushes an
         * update, in milliseconds. Clamped to 100–5000. With zero connected clients
         * nothing is sampled at all.
         */
        public int updateMillis = 333;

        /** Maximum simultaneously connected SSE stream clients; excess connections get HTTP 503. */
        public int maxClients = 8;

        /**
         * Scan the dispatch map's basemaps (water terrain, then the satellite raster)
         * automatically, once per server launch, a few seconds after start.
         *
         * <p>Both passes skip whatever is already cached: terrain is re-scanned only when
         * the network has grown outside the box the cache was taken over, and the
         * satellite scan only samples the map tiles that do not exist yet. On a settled
         * world the whole thing is two log lines and no chunk loads at all. The manual
         * {@code /dispatch terrain scan} / {@code /dispatch satellite scan} commands are
         * unaffected by this flag and always do a full re-scan.</p>
         *
         * <p>Turn it off on a world where generating the chunks around the network is
         * unwelcome (the scan loads — and, off the beaten track, generates — every chunk
         * it samples).</p>
         */
        public boolean autoScan = true;

        /**
         * While the server runs, every this many minutes the basemap redraws the tiles
         * whose chunks were saved since the tile was drawn (and draws newly explored
         * land). Chunks reach the disk on the world's autosave, so 5 matches it. Only the
         * changed tiles are read; 0 = off (launch pass and Map+'s Refresh only).
         * Needs {@link #autoScan}.
         */
        public int basemapRefreshMinutes = 5;
    }

    public static class Analytics {
        /**
         * Master switch. When false NOTHING runs: the two {@code Vehicle} hooks bail on a
         * single field read, the writer thread is never started, no files are opened or
         * pruned, and {@code /dispatch/api/analytics} answers an empty (disabled) payload.
         * Read on every recorded event, so it takes effect on the next config reload.
         */
        public boolean enabled = true;

        /** Days of {@code analytics/YYYY-MM-DD.jsonl} kept; older files are deleted on start and on rotation. */
        public int retentionDays = 7;

        /** Longest interval between recomputations of the cached aggregate. Clamped 5–600. */
        public int aggregateSeconds = 30;

        /** A departure counts as on time when {@code |deviation| <=} this. Clamped 1–3600. */
        public int onTimeToleranceSeconds = 60;

        /**
         * A gap between consecutive trains shorter than this fraction of the reference
         * headway raises a bunching alert. Clamped 0.05–1.0.
         */
        public double bunchingFraction = 0.5;

        /** How much history the derived metrics cover, in minutes. Clamped 5–1440. */
        public int windowMinutes = 60;

        /** How often the writer thread drains the event queue to disk. Clamped 1–60. */
        public int flushSeconds = 5;

        /**
         * Bounded hand-off queue between the simulator threads and the writer thread.
         * When it is full events are DROPPED (counted, warned about at most once a
         * minute) rather than blocking a simulator tick. Clamped 256–262144.
         */
        public int queueCapacity = 8192;

        /** Hard cap on in-memory departures per dimension, so the window cannot grow without bound. Clamped 1000–500000. */
        public int maxWindowEvents = 20_000;

        /**
         * Write arrival events to the log as well as departures. Departures alone carry
         * every metric (dwell is measured from the matching arrival in memory), so
         * turning this off roughly halves the log size at no cost to the analytics.
         */
        public boolean logArrivals = true;
    }

    public static AddonServerConfig get() {
        AddonServerConfig config = instance;
        if (config == null) {
            synchronized (AddonServerConfig.class) {
                config = instance;
                if (config == null) {
                    config = load();
                    instance = config;
                }
            }
        }
        return config;
    }

    private static AddonServerConfig load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("station-announcer-addon.json");
        try {
            if (Files.exists(path)) {
                try (var reader = Files.newBufferedReader(path)) {
                    AddonServerConfig loaded = GSON.fromJson(reader, AddonServerConfig.class);
                    if (loaded != null) {
                        loaded.sanitize();
                        return loaded;
                    }
                }
            }
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not read {}, using defaults", path, e);
        }
        AddonServerConfig config = new AddonServerConfig();
        config.save(path);
        return config;
    }

    private void sanitize() {
        editPermissionLevel = Math.max(0, Math.min(4, editPermissionLevel));
        if (!"op".equals(editPermission)) {
            editPermission = "mtr";
        }
        if (holdRules == null) {
            holdRules = new HoldRules();
        }
        if (doorObstruction == null) {
            doorObstruction = new DoorObstruction();
        }
        if (dwellOverrides == null) {
            dwellOverrides = new DwellOverrides();
        }
        if (multiDoorLifts == null) {
            multiDoorLifts = new MultiDoorLifts();
        }
        if (dynamicPlatforms == null) {
            dynamicPlatforms = new DynamicPlatforms();
        }
        if (dispatch == null) {
            dispatch = new Dispatch();
        }
        if (analytics == null) {
            analytics = new Analytics();
        }
        if (stopChanges == null) {
            stopChanges = new StopChanges();
        }
        if (disruptions == null) {
            disruptions = new Disruptions();
        }
        if (depotGroups == null) {
            depotGroups = new DepotGroups();
        }
        depotGroups.maxGroups = Math.max(1, Math.min(64, depotGroups.maxGroups));
        depotGroups.maxDepotsPerGroup = Math.max(2, Math.min(32, depotGroups.maxDepotsPerGroup));
        depotGroups.maxNameLength = Math.max(1, Math.min(64, depotGroups.maxNameLength));
        depotGroups.minSharedStops = Math.max(1, Math.min(16, depotGroups.minSharedStops));
        depotGroups.maxFrequency = Math.max(1, Math.min(80, depotGroups.maxFrequency));
        depotGroups.maxDwellPadSeconds = Math.max(0, Math.min(600, depotGroups.maxDwellPadSeconds));
        depotGroups.maxSections = Math.max(1, Math.min(500, depotGroups.maxSections));
        stopChanges.maxPerRoute = Math.max(1, Math.min(64, stopChanges.maxPerRoute));
        stopChanges.maxDurationMinutes = Math.max(1, Math.min(525_600, stopChanges.maxDurationMinutes));
        disruptions.announceIntervalMinutes = Math.max(1, Math.min(120, disruptions.announceIntervalMinutes));
        disruptions.maxActive = Math.max(1, Math.min(128, disruptions.maxActive));
        disruptions.maxMessageLength = Math.max(16, Math.min(512, disruptions.maxMessageLength));
        disruptions.maxRoutesPerDisruption = Math.max(1, Math.min(64, disruptions.maxRoutesPerDisruption));
        disruptions.maxPosters = Math.max(1, Math.min(256, disruptions.maxPosters));
        disruptions.stationRescanSeconds = Math.max(30, Math.min(3_600, disruptions.stationRescanSeconds));
        disruptions.displayRefreshSeconds = Math.max(5, Math.min(600, disruptions.displayRefreshSeconds));
        holdRules.holdArrivalCacheMillis = Math.max(50, Math.min(10_000, holdRules.holdArrivalCacheMillis));
        holdRules.maxHoldSeconds = Math.max(5, Math.min(3_600, holdRules.maxHoldSeconds));
        doorObstruction.chancePercent = Math.max(0, Math.min(100, doorObstruction.chancePercent));
        doorObstruction.minSeconds = Math.max(1, Math.min(120, doorObstruction.minSeconds));
        doorObstruction.maxSeconds = Math.max(doorObstruction.minSeconds, Math.min(120, doorObstruction.maxSeconds));
        dispatch.updateMillis = Math.max(100, Math.min(5_000, dispatch.updateMillis));
        dispatch.maxClients = Math.max(1, Math.min(64, dispatch.maxClients));
        // dispatch.autoScan is a boolean: the section null-guard above is its whole
        // sanitize, and a config written before it existed loads as the field default
        // (true) — the same migration every other flag in this file gets.
        analytics.retentionDays = Math.max(1, Math.min(365, analytics.retentionDays));
        analytics.aggregateSeconds = Math.max(5, Math.min(600, analytics.aggregateSeconds));
        analytics.onTimeToleranceSeconds = Math.max(1, Math.min(3_600, analytics.onTimeToleranceSeconds));
        analytics.bunchingFraction = Math.max(0.05, Math.min(1.0, analytics.bunchingFraction));
        analytics.windowMinutes = Math.max(5, Math.min(1_440, analytics.windowMinutes));
        analytics.flushSeconds = Math.max(1, Math.min(60, analytics.flushSeconds));
        analytics.queueCapacity = Math.max(256, Math.min(262_144, analytics.queueCapacity));
        analytics.maxWindowEvents = Math.max(1_000, Math.min(500_000, analytics.maxWindowEvents));
    }

    /** Writes the current settings back to the config file (after an in-game change). */
    public static void saveNow() {
        get().save(FabricLoader.getInstance().getConfigDir().resolve("station-announcer-addon.json"));
    }

    private void save(Path path) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, GSON.toJson(this));
        } catch (IOException e) {
            StationAnnouncer.LOGGER.warn("Could not write {}", path, e);
        }
    }
}
