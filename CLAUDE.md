# CLAUDE.md — Station Announcer Mod

Fabric mod for **Minecraft 1.20.4** (mod id `station_announcer`, package `com.stationannouncer`), current
dev version in `gradle.properties` (`mod_version`). It started as a station PA block and is now a full NYC-style
station + operations kit that sits on **Minecraft Transit Railway 4.0.1** (a REQUIRED dependency since 2.0):
PA network, PIDS, signs, station/el/ESI building kits, fare gates, material blocks, bridge / earthworks / sweep
tools, dispatch addon (hold rules, dwell, groups, interlining, crew, signals), Map+ web map, wayfinding.

**This file is the short handbook. The full per-feature build log (every section that used to be here, same
headings, verbatim up to 2026-12-07) is `CLAUDE_HISTORY.md` — grep it by feature name before working on a
feature. New work: add a SHORT entry under "Active work" below and put the detail in the feature's plan doc.**

## Hard rules (each one cost a crash, a broken deploy or a rejected build)

**Process / environment**
- **Deploy only with `tools/deploy_jar.sh`** (reads `mod_version`, both play profiles, cmp-verifies, refuses
  while Minecraft is open — swapping a jar under a running JVM crashed Thomas twice). Never `cp` a jar by hand.
- **Make release jars from an APFS clone**: `cp -c -R` the project into the session scratchpad and run
  `./gradlew build --offline` THERE; copy the jar to `build/libs` + `releases/`. Never delete old `releases/` jars.
- **Only ONE Gradle task may run in this tree**; a second kills/corrupts the first. Subagents: NO Gradle, ever.
  Compile-check with whole-tree `javac` over the saved loom classpath instead (needs org.jetbrains annotations
  on the classpath; do NOT add the un-remapped modmenu jar).
- **Never `kill -9` a rig server** — stop it through RCON (`stop`) so MTR saves its paths. Other sessions and
  Thomas himself may be using the shared rig: use a scratch rig (own ports, APFS clone of `run/world_baker2`,
  no Gradle: javac → swap build dirs in a copy of the loom argFile → `net.fabricmc.devlaunchinjector.Main`).
- **Other Claude sessions edit this tree concurrently.** Check `git status` for foreign files before blaming your
  change; never revert or reformat what you did not write; whole-file rewrites of shared files (lang, tags) race.
- JDK: `export JAVA_HOME="$HOME/Library/Application Support/minecraft/runtime/java-runtime-gamma/mac-os-arm64/java-runtime-gamma/jre.bundle/Contents/Home"` (no system Java). Stack: Loom 1.10.5, Gradle 8.14, Yarn 1.20.4+build.3, Fabric API 0.97.3, Java 17.
- State verification honestly in notes: javac-only / offline render / scratch-server / scratch-client screenshot /
  clicked in game / seen by Thomas are different things. Thomas's recorded answers live in the memory notes and
  the plan docs — do not re-ask them.

**Rendering**
- **World overlays draw into `client/render/OverlayBuffers.get()`, never `context.consumers()`** nor
  `getEntityVertexConsumers()` in a world event — Iris (in both play packs, shaders off too) batches the shared
  buffers and previews "slide". BERs are fine. Ghost blocks: `client/render/GhostBlocks`.
- **Thomas plays with Sodium and NO Indium: the Fabric Renderer API (`emitBlockQuads`) is never called.**
  Anything position/neighbour/BE-dependent in a block mesh must be a blockstate property, a plain per-state
  `BakedModel` (`client/material/ShapeModel` + BlockStateResolver), or drawn by a block entity renderer.
- **Block states cost ~2–4 KB RAM each (plus boot time).** A property must be something a MODEL draws; never
  multiply a big block by another property without counting; int/boolean-only property sets on big blocks hash
  badly (use enums like `PaletteDigit`). Per-instance property sets: ThreadLocal from the constructor
  (`appendProperties` runs before fields exist). Old saves: `LegacyStates` converts renamed/merged properties;
  plainly dropped ones need nothing.
- **Never hold a `VertexConsumer` across a text draw** (layer switch flushes the buffer → crash). Quads first,
  text in a second pass.
- Two quads in the same layer need real separation (≥0.008 block + depth stretch), not 0.001.
- **Models:** no two elements on the same plane; only end posts may touch x=0/16; faces on the block boundary
  z-fight the neighbour (inset, omit, or cullface). Elements above y 16 or outside 0..16 need explicit UV (auto-UV
  bleeds the atlas); a face window <1 texel at a sprite edge bleeds too. Don't stamp `uv [0,0,16,16]` on 3D
  furniture — author textures in model space and let auto-UV sample 1:1. Element rotations are 0/22.5/45° only.
  Block textures must be square. `Sprite.getFrameU/V` take 0..1 fractions.
- **A blockstate file that names a property (or value) the block lacks renders the WHOLE block as the purple
  missing model.** Generators must check when-keys against the Java properties.
- **Assets are generated** (`tools/gen_*.py`) — never hand-edit generated models/textures/blockstates/loot/lang
  entries; change the generator and re-run. `pngtool.write_png` needs RGBA tuples.
- Textures that tile: periodic shading must divide 16; no low-frequency per-block tone (quilt); wrapped splats
  strand half-blobs at boundaries; rotated variants shift a grid unless it mirrors onto itself.

**MTR / simulation**
- Target is **MTR 4.0.1**; `mtr-src/` is TSC master and has drifted — `javap` the 4.0.1 jar before touching any
  MTR member. Mixins live in `com.stationannouncer.mixin` (addon + atmosphere + track configs).
- TSC runs its own thread: read simulator data inside `simulator.run(...)`, hand immutable values to the server
  thread. `MtrSimulators` is null at our `SERVER_STARTED` — retry.
- **Anything stamped with the sim clock can be poisoned by Instant Deploy** (replays a day, then rewinds): drop
  state > 30 s ahead of the clock, add hard backstops, or use wall time.
- Clients only get `simplifiedRoutes` (not the route graph); stops carry their own interchange data. MTR names
  are `"Eng|Other"` — `firstLang()` before display. `PathData.getOrderedPosition1/2` are SORTED ends, not travel
  order. Vehicle ids are random longs (negative too). MTR syncs a client only the path to the stopping point.
- MTR's trip builder walks the baked path against the depot's cached `platformsInRoute` — one disagreement kills
  arrivals for a whole direction (platform groups stage choices and commit only on a successful generation).
- `onEntityCollision` hands a REUSED mutable BlockPos — `toImmutable()` before any callback. `/setblock` and
  `/fill` never call `onPlaced`/`getPlacementState` — connecting blocks settle in `onBlockAdded` (`SelfSettle`).
- Packets/NBT that store enums by ordinal: APPEND values, never reorder. Optional trailing packet fields keep old
  readers working. `com.stationannouncer.api` is PURE JAVA (no Minecraft/Fabric/MTR types), additive only.

**UI**
- Screens are drawn with `client/mtraddon/FlatUi` on `client/gui/FlatPaScreen` (hit rectangles recorded while
  drawing; no vanilla widgets — Thomas's rule), sized for ~427x240 logical px, scroll when they don't fit.
- Client classes are reached from common code only through opener hooks under `world.isClient`.
- Dev rig hooks: lines in `run/commands.txt` (chat commands; `#…` lines open screens / pose things headlessly),
  `run/screenshot.flag`; chat commands over 256 chars kick the client. A hidden window screenshots stale frames.

## Active work (newest first; older entries → `CLAUDE_HISTORY.md`)

### RELEASE 3.4.51 (2026-12-11 10:58) — everything in the tree (turnout clusters, signal labels + Room behind, six tabs + hub, free-form 4–4f, poster on columns …); scratchpad APFS clone, in build/libs + releases/, DEPLOYED to both profiles; none of it run in a client since; uncommitted

Line 4 terminal (platforms 1 / M / 2, x -3145..-3045, z 2019/2028/2037 in "Baker City - Nov2026"): arrivals into M were held by MTR's
COLOURED signal blocks (one colour reserved by a train on any rail of it), not by our signals. With the game closed, the colours
were taken off the M stub + its two legs (x -3045..-2980) and dark grey off platform 1's track by patching the six rail files
(originals in `<save>/rail-colour-backup-2026-12-11/`). Not yet watched in game. Check MTR colours first when a junction is
"red for the whole area".

### TURNOUT CLUSTERS (2026-12-10) — whole-tree javac + OFFLINE plan renders of his save's junctions; never run in a client; in 3.4.51, uncommitted

Thomas (top-down screenshot, "switch algorism failed here"): close-together switches drew doubled rails / blades, sleepers through
each other, no frogs where routes of different switches cross. `client/mtr/points/RenderPoints` was per-turnout and per-frame; now
one cached `build()` over all visible turnouts (signature of points + rails, at most every 3 s): a rail shared by two turnouts is
drawn by the nearer toe only (`owns`); every sleeper (MTR's plain ones, bearers, diverging) goes through one registry (`Boxes`:
`fit` cuts a sleeper to butt against one already laid, a short one under one rail, or none); frogs also where a route crosses
another turnout's or plain track's rail (`Foreign`, `GAPS`, deduped by `FROG_POINTS`; MTR-drawn plain rail gets no gap); check
rails only for a turnout's own frogs. Offline check: `RenderPoints.TRACE` (a `Tracer` gets every sleeper / rail / frog piece; the
PlanDump harness that drew them lived in a session scratchpad and is not in the tree). Renders
`tools/previews/turnout_cluster_plan_*.png` (scissors, double wye, three-track). Known: bare rail stretches in the double wye;
the exact spot of his screenshot was not found.

### SERVICE POSTER ON COLUMNS (2026-12-10) — whole-tree javac only, never run; NOT built/deployed, uncommitted

Thomas (screenshot: frame floating 3–4 px off an iron column): posters "should place nicely on any of our columns". The frame is
now Snug (`Snug.registerHung(SERVICE_POSTER, back)` in `MtrStationDecor`): it slides back onto whatever thinner-than-a-cell block
is behind it (measured at the LOWER cell; the upper cell follows, new `WHOLE` set in `Snug`), and clicking a side face hangs it on
that face (`getPlacementState` uses the clicked side, not the player's facing). The plate moves in the chunk mesh only with Indium;
the sheet (BER) and outline always. Frame stays 16 px wide (overhangs a 10 px column); the bottom column block's foot may poke through.

### ORGANIZATION: SIX TABS + HUB SCREEN + WORLD SETTINGS (2026-12-10) — RELEASE 3.4.48 built (scratchpad APFS clone of the whole tree, 13:40), in build/libs + releases/, NOT deployed; javac + Gradle build only, never run in a client or server (Minecraft was open, no scratch client); uncommitted

Thomas: "organize the mod: tabs, menus, accessing settings"; chose tabs + hub together. Still open from the proposal: commands under
`/sa …` (old names as aliases, rig commands under `/sa dev`) and one tool gesture rule (air = menu, sneak + air = undo).
- **Tabs** (`ModTabs`): Station Building (group id `decoration`), Fare Control & Furniture (`fare`), Signs & Displays (`signs`),
  Elevated & Modern (`modern`: el_ + esi_), Operations, Tools (`tools`); Atmosphere unchanged. Items are still collected in
  `ModContent.DECORATION_ENTRIES` / `OPERATIONS_ENTRIES` / `EsiKit.ENTRIES`; `ModTabs.tabOf(id, listDefault)` moves them by id
  (suffix `_creator/_tool/_wand/_sweeper/_clearer/_namer` → Tools; signs, PIDS, boards, posters → Signs; `el_`/`esi_` → Elevated;
  turnstiles, doors, gates, bench, fare machine → Fare; stop markers, zebra boards → Operations; gap fillers → Building) and
  `family()` orders each tab. A new item needs no edit there unless its list's default tab is wrong. Tab names are literals (no lang).
- **Hub** (`client/gui/HubScreen`): key "Open menu" (default O; an existing options.txt keeps it unbound), `/sa` =
  `/stationannouncer`, the rail's gear, Mod Menu. Sections My settings (sound and screens, navigation, cab, driving panel, keys),
  World (Train rules, World settings; disruptions / lines / interlining / duplicate only when opened from MTR's dashboard), Tools
  (the Tools tab's items with their `hint.` line; creative click = into a free hotbar slot), Web (Dispatch, Map+, offline copies).
- **World settings** (`mtraddon/WorldSettings` + `client/gui/WorldSettingsScreen`): 25 on/off switches of `AddonServerConfig`
  by reflection over a fixed list (wire = list INDEX: append only); C2S `world_settings_request` / `world_settings_set`, S2C
  `world_settings`; write = op 2 or singleplayer, saved with `saveNow()`, then `Points.resendCurves`. Rows marked * are the master
  switches assumed to be read at server start (not checked one by one).

### SIGNAL ↔ MARKER JOINS + TIMER PLATE (2026-12-10) — whole-tree javac; SHIPPED in 3.4.47 (another session's build, deployed to both profiles 12:04, checked in the jar); never seen in a client (Thomas skipped the screenshot), uncommitted

Thomas (screenshots): a car stop marker above a floor signal left a gap (the head top sits below 16, nothing ran up to the marker's
pole); the ST/GT plate floated 0.4 px over the head. `SignalRenderer`: a pole-carrier ABOVE a floor head (below a ceiling head) now
gets the pole run to the head; a vertical head's timer plate always hangs UNDER the head on a steel strap (floor heads stand 1.4 px
higher to make room), bolted back to the post, or with its own clamp on a pole signal; a horizontal head's plate is strapped to the red end.

### SPEED REALISM + SIGNAL FOLLOW-UPS (2026-12-10) — RELEASE 3.4.50 built 17:10 (scratchpad APFS clone of the whole tree, carries other sessions' work), in build/libs + releases/, NOT deployed; 3.4.47 DEPLOYED 12:04; scratch SERVER soak only (no client: slider, labels, overlay, "Straight is" never seen or clicked); uncommitted

Soak (scratch server on an APFS clone of his LIVE save "Baker City - Nov2026" with a rig level.dat, his 33 signals force-loaded,
~140 trains): rules Off 8 min = 0 trains still for 2 / 4 min; then `/railpreset minecraft` 12 min = 0 / 0 at 6 min, 6 / 3 at 12 min,
1 forced through, red holds 15k ticks, 7 ST permits. The 3 were ONE head-on jam at the terminus near -4756,77,1995 (a train leaving at
path index 1 facing one arriving at index 253 on the same rail, a third behind at the platform; no points wait, no red signal on
them, the arriving ones 336–514 s late). **Off baseline on a fresh clone: 0 still for 2 / 4 min at 10 min, 12 min and after
2 h 50 min** → the jam comes from the new rules making that line late, not from his schedule. NOT fixed yet: find what delays
trains into -4756,77,1995 (curve limits / red holds / switch waits) before calling the Minecraft preset safe.
- Labels (after 3.4.49, NOT built): Thomas found them dark, hidden behind trains, then half painted over (a text background is
  buffered AFTER its glyphs and, see-through, covers them). Now `SwitchOrbs.label()` queues signs (the signal BER queues its problem
  text there) and `drawLabels` draws its own plates with debug quads flushed depth-off, then black SEE_THROUGH text with no
  background; constant size on screen, stacked when at one spot. Whole-tree javac only (Axiom/WorldEdit mixins of another session
  excepted: not on the saved classpath). `TrainRulesScreen` (dashboard rail "Train rules") = presets + realism.
- Thomas (after seeing 3.4.49): trains "aren't cautious enough": by default leave ONE signal block of room behind the train
  ahead, configurable → `signals.clearBlocks` 0–3, default 1 (`SignalEngine.roomTaken`: a signal is red, and holds, while a train
  is in its block OR in the next N blocks; so behind a train: red, red, yellow, green). "Room behind" slider in
  `TrainRulesScreen`, `/signalroom <0-3>`, C2S `signal_room`; sent as a second trailing field of `curves_config`. javac only.
  More holding = more lateness: re-run the soak before trusting it (the terminus jam above).
- **JAM FIXED (3.4.50, scratch-server soak only):** two causes, both in how MTR keeps time, neither at a signal.
  (1) MTR's timetable is worked out by driving the path at the RAIL limits, so curve-limited trains were late on every trip →
  `SidingCurveTimetableMixin` feeds `CurveSpeed.scan` (shared with the running trains) into
  `Siding.generatePathDistancesAndTimeSegments` (`curves.padTimetable`; `/curvespeeds` prints the padded seconds; rebuilt only
  when MTR rebuilds a depot path, so a realism change reaches schedules at the next load / refresh; the first load after the
  change has trains "early" for a few minutes). (2) MTR measures lateness modulo the departure interval: a train later than half
  of it reads as EARLY and held a platform for minutes with the line queued behind → `VehicleEarlyHoldMixin` caps one early
  wait at `curves.maxEarlyWaitSeconds` 45 (0 = MTR's rule; only while curves or red holds are on).
  Soak on a clone of his live save, Minecraft preset from boot, clearBlocks 1: before = 33 standing > 4 min at 8 min; padding
  alone = 85 at 10 min (settling), 0–1 at 16–21 min, 18 at 29 min (the early-wait queue); padding + cap = **0 still for 2 / 4 min
  at every reading from 4 to 27 min**, 174–190 trains, 51 forced through points in 27 min (~2/min, not looked into).

Thomas: curve/switch limits "too intense… slower than walking"; real physics do not fit Minecraft (MTR trains accelerate ~4× real) → a
default at Minecraft scale with options either way.
- `curves.realism` 0–100, default **50** (`CurveSpeed.Settings.of` applies it; every limit is worked out from the applied values):
  speeds ×1 at 100 (real) / ×2 at 50 (Minecraft) / ×3 at 0 (arcade) = lateral accel × factor², lowest limit `minKmh` + 0/15/30,
  limit held under realism % of the train's length. Slider "Speed realism" at the bottom of the switch orb's `SwitchScreen` (server-wide;
  C2S `curves_realism`, op or singleplayer; saved with `AddonServerConfig.saveNow()`), `/curvespeeds [0-100]`. `curves_config` S2C carries
  the APPLIED values + trailing realism and is re-sent to everyone on change.
- "Two red blocks": MTR asks a STOPPED train `railBlockedDistance(...) < 0` and `stopAtRed` answered "blocked" for any red within the
  750 m lookahead, so a dwelling / waiting train stood a whole clear block short of the red (at a green or yellow signal). Now a
  standing train is only held by a red within `STOPPED_HOLD` 15 m.
- Block overlay (`SignalRenderer.drawRoute`) also shows while a signal, the signal pole or the point machine item is held (either hand).
- Two signals side by side that would bind the same spot of one track (one between two tracks): the one with another track on its
  OTHER side takes that track (both have one → the further one moves). `SignalEngine.bind` (`hasOtherSide`, `bindDistance`); a hand
  link (Pick) still wins.
- Home lower head yellow on the straight route: branch 0 ("straightest") was decided by the direction AT the node, where MTR rails are
  tangent → a tie broken by the end's X. Now the tie goes to the rail that bends least (`PointsEngine.straightness`); saved switch
  settings match any exit end (a saved "Goes first" branch index may now mean the other track on such a switch). New per-switch
  "Straight is" Auto / branch row in `SwitchScreen` (`Config.normal`, `SwitchSettings.Entry.normal`, trailing fields on
  `switch_settings` C2S and `points_state` S2C; `Points.diverging()` feeds the signals). Point machine BLOCKS have no such setting yet.
- Usability tools (Thomas picked these; **NO auto-signalling tool, signals stay hand-placed**):
  problem label over a signal while a brush / signal item is held (`Signal.problem`, BE NBT `Problem`: no track, linked track gone,
  same spot as another signal, no signal ahead); a signal with NO signal ahead and no linked end guards only
  `signals.openBlockMeters` (400) instead of the 1.5 km search, so a half-signalled line is not held for far-off trains (plain track
  is never held by signals); curve / switch limits as "NN km/h" over the track (`SwitchOrbs.speedLabels`, rebuilt 1×/s);
  presets Off / Minecraft / Realistic (`/railpreset`, "Train rules" row in `SwitchScreen`, C2S `rail_preset`: curves, red holds,
  timers, trip, points + throw 2 s / 5 s, realism 50 / 100; written to the config file); `/trainwhy` (anyone): the nearest train
  within 64 blocks and why it stands (`PointsEngine.whyNearest`; needs `points.enabled` — no recs otherwise).

### CURVE SPEEDS + SWITCH ORBS + SIGNAL FIXES (2026-12-08 evening) — RELEASE 3.4.41 (scratchpad APFS clone of the whole tree); whole-tree javac + scratch server (real network, curve counters) + scratch-client screenshots; orb click / Set now / brush overlay clicks never tried by hand

Thomas: "now do the curve and switch speeds", then render/UI/signal reports. (3.4.40 at 19:02 was another session's build of the tree mid-way.)
- Curve speeds (`mtraddon/signal/CurveSpeed` + `VehicleCurveSpeedMixin` priority 1000, config `curves.*`: enabled, lateralAccel 1.0 m/s², minKmh 15,
  holdUntilClear, divergingKmh 0 = off, limitManual): v = sqrt((a + g·sin cant)·r) from `getHorizontalRadii` + our tilt registry, held under the whole
  train (also the trailing rails' own MTR limits) until the tail clears, braked for ahead. **MTR multiplies every target by
  `deviationSpeedAdjustment` (late-train catch-up, up to 1.25 here) and its stop-approach branch reads no limit at all**: caps are divided by it, and a
  PUTFIELD-speed hook service-brakes an automatic train still over min(cap, braking curve to the next curve). Scratch: ~27 % of train-ticks curve-limited,
  over-by-5+ km/h 13,138 → 151 ticks, worst 43 → 15 km/h (`/signalinfo` prints the counters). Manual: MTR's max-manual-speed brake at cap + 3 km/h;
  HUD limits include curves (S2C `curves_config` on join, reset on disconnect).
- Switch settings without a block: brush → an orb beside every switch (`client/mtr/points/SwitchOrbs`), opens `SwitchScreen` (plan of the branches in
  colour, the hovered/chosen one drawn on the real track, throw time, Goes first, Set now) → C2S `switch_settings` → `mtr/SwitchSettings`
  (`<save>/station-announcer-addon/switches.json`; a point machine block next to it wins). The drawn OBJ point machine is gone (stretcher bars stay).
- Turnout render: black blobs = the rail pads PAINTED on MTR rail.obj's single sleeper-top quad, stretched with the bearer → tops never stretched,
  `RailObjModel.sleeperEnds` strips cover the extension; clips/pads kept apart (`fastening`, not drawn); crossovers clip bearers at half way to the
  other track and the diverging route gets no sleepers of its own while that close. Preview `tools/previews/turnout_crossover_clean_bearers.png`.
- Signals: placeable at 22.5° steps on floor/ceiling/pole (`SignalBlock.ANGLE`, 192 states/block); brush shows every signal's block along the rails in
  its aspect colour (route nodes synced in the BE, `signal_block_overlay_brush.png`); every kind shows red while the switch ahead is not set for the
  train coming; yellow = next signal SHOWS red; next-signal search 1.5 km (was 400 m: long gaps never went yellow); timers step red → yellow (2.5 s) →
  green and go red as soon as the train they cleared for is in the block; a dwelling train no longer pre-sets switches past a red (single-track
  deadlock, e.g. Sahara); SignalScreen sized to its content, wrapped text.
- 3.4.42–3.4.44 (built, deployed): diverging sleepers crossed the last long bearers. 3.4.42 dropped them (Thomas: "shouldn't have a gap"),
  3.4.43 cut them short (Thomas: "now they cross … maybe angle?"). **3.4.44 = FANNED sleepers**: from where a diverging route gets its
  own sleepers they start parallel to the straight route's bearers and turn to square with their own track over 1.5–4 m (parting angle /
  0.24 rad per m; progress = straight-line distance from the fan start, because a siding curving right round stops moving in the turnout's
  along-frame), lengthened by 1/cos(turn) so the pads painted on the top stay under the rails. One still overlapping a bearer is left out
  (it lies on the bearer, which carries the track); a cut (`getSleeperReach` + `Face.drawClipped`, quad + UV clipped) handles the rest.
  Turnout drawn `CLEARANCE_EXTRA` 5.5 m past the bearers so MTR never draws the fan. Scratch-client screenshots
  `tools/previews/turnout_fanned_sleepers[_top].png`.
- Not done: binding still picks the nearest rail (a signal between tracks can bind the wrong one — the overlay shows it, Pick fixes it); 151 short
  overspeed ticks remain at curve entries; switch screen "Set now" / orb click not clicked by hand.

### SWITCHES ON + RED HOLDS + ROUTE CHOICE (2026-12-08) — RELEASE 3.4.39 built (scratchpad clone), in build/libs + releases/, DEPLOYED to both profiles 00:36; whole-tree javac + scratch server (real network) + scratch-client screenshots; route key never pressed in a client; uncommitted

Thomas: the Albany locking delays were his overscheduling of a loop junction → `points.enabled` now defaults TRUE. Then "everything else":
- Red block signals HOLD automatic trains (`signals.enforceBlocks`, default true; ST excepted, a train never holds itself): `SignalEngine.track`
  keeps the nearest red ahead (`Rec.redAt`), `stopAtRed` tightens `railBlockedDistance` to 1 m short (VehicleSignalMixin, after closeIn);
  a manual driver within 15 m of a red passed = trip. `/signalinfo` prints "red holds N".
- Manual route choice: `mtraddon/signal/RouteChoice` + `VehicleRouteChoiceMixin` (priority 800) + path accessors (`VehicleExtraDataPathAccessor`,
  `VehicleExtraDataSchemaPathAccessor`, `SavedRailPositionsAccessor`). Driver key R (`client/mtr/RouteChoiceClient`, C2S `route_choice`, crew
  driver aboard only, `CrewService.drivenVehicle`) cycles the next facing switch before the next stop: Dijkstra over MTR's connection rule back
  onto the scheduled path by the stop after next; may serve ANOTHER platform of the same station (platform change keeps dwell/stop index);
  rejects too-close switches (braking + 5 m), repeat-index damage, and routes opposed by another train within 1.5 km. Splices
  `path`/`immutablePath`/totalDistance/repeat indices then MTR's own `setNextStoppingIndex()`. Choosing the scheduled branch again undoes.
  Admin: `/routechoice <hex> <branch>` (forced), `/routechoice probe`, `/routechoice where <hex>` (log). Limits: PIDS/arrivals still show the
  scheduled platform; no reversal detours; a splice is saved by MTR while the detour record is not (a looping path keeps the detour).
- Point machine BLOCK model = NYC relay case cabinet (`gen_points_assets.py`, lamp lit when powered), shape 3..13 × 0..14.
- Scratch (ports 25571/25581): red holds work (followers held behind an occupied block); route splices 255b/3644 rejoin, f685/4398 platform
  change ran on normally. Screenshots `tools/previews/point_machine_cabinet.png`, `signals_platform_row_and_point_machines.png` (bound row
  signal + home on a platform, lit). `/pointsinfo` (debug flag) now lists the ids of trains still for 4 min. The scratch clone has 11–13 trains
  stuck on one line (x -1900..-4000, z 1400..2026; early trains standing at stations, late ones queued) WITH points + red holds OFF too — not these engines.

### RELEASE 3.4.38 (2026-12-07 22:20) — everything in the tree at that time (Map+ schematic, Snug bench, concrete undersides, signals round 2, points/turnout port, signals, slab edges); built from a scratchpad APFS clone, in build/libs + releases/, DEPLOYED to both profiles; uncommitted

3.4.37 (17:18, another session) predates a DepartureBoardScreen edit that did not compile; fixed by making `FlatFormScreen.caption` and `FlatPaScreen.slider` public. `points.enabled` still defaults to false.

### MAP+ STREETS: CITY BUILDER TOOLS ROADS/DISTRICTS, STREET NAMER, PAVED SCAN (2026-12-08) — dev-page renders (run/mapdev, CBT data from his save) + whole-tree javac; Street Namer never used in a client, paved scan never run; NOT built/deployed, uncommitted

Thomas: street names from "both — with integration with city builder tools". Three sources, all optional:
- **City Builder Tools** (soft dependency, never edit that repo): `mtraddon/dispatch/StreetData` reads `CityData.get(ServerWorld)` by
  reflection when `city_builder_tools` is loaded, else `<dim>/data/city_builder_tools.dat`; every 200 ticks on the server thread →
  volatile per-dim snapshot; `DispatchMapData` adds `streets` (road centrelines, Catmull-Rom + Douglas–Peucker in `StreetGeometry`,
  kind/lanes from the road style) and `areas` (districts + cities, polygons). CBT placeholder names ("Road 2", "Alley", "Midtown 3"…)
  are dropped/stripped. MTR-shaded Gson only (`org.mtr.libraries.com.google.gson`).
- **Street Namer** item (`street_namer`, OPERATIONS; `Streets`, `StreetNamerItem`, `StreetStore` → `<save>/station-announcer-addon/streets.json`):
  right-click blocks along a road (points in item NBT, amber ghost line via `client/mtraddon/StreetsClient`), right-click air → FlatUi
  `StreetNamerScreen` (name + kind avenue/street/parkway/highway/alley/path), C2S `street_save`; no points + air beside a named street
  (10 blocks) → S2C `street_edit` (rename / re-kind / remove). `/streets` (level 2) lists, `/streets remove <id>`. Creative or op only.
  Assets `tools/gen_street_assets.py`.
- **Paved scan**: `BasemapScanner.CLASS_PAVED = 7` (grey/black concrete + powder, modded "asphalt"/"road" blocks); live map styles it
  street-white. Old tiles need a full rescan. Not in export terrain.
- map.js: `drawStreets` (casing + white fill, under lines; live from zoom 0.12), `drawStreetNames` (grey italics on the longest
  on-screen straight run, live from zoom 0.9), `drawAreaNames` / `aiDrawAreaNames` (blue caps, green parks, city spaced caps),
  pref "Streets & neighbourhoods" (`hideStreets`); export layers Streets / Neighbourhoods / Street names under Lines. On the whole
  Hertz sheet street names don't fit (only neighbourhoods show). Dev page: `offline.js` savedAt bumped to 2100 so it beats the kept
  IndexedDB snapshot. Previews `tools/previews/hertz_streets_blackstead.png`, `live_streets_blackstead.jpg`.
- Lettering (Thomas: "the fonts for places is not right"): map.js `PLACE_TYPE` / `setPlaceFont` / `placeInk` / `aiPlaceText`, after the
  PDF — neighbourhoods tiny heavy CONDENSED blue caps (Helvetica Neue Condensed Black), parks + landmarks + civic /places blue SERIF
  caps on two lines (Times), water white spaced serif italics, street names small upright light grey; live pin labels too. The export
  writer (`aiexport.js`) now carries `face` sans|cond|serif, italic, tracking and rotation into SVG (font-family/stretch/style,
  letter-spacing, transform) and .ai (PostScript font per face, `Tt`, rotated `Tp`) — before, every exported label was Helvetica.
  Hertz streets have no casing (plain white like the PDF). Preview `tools/previews/hertz_place_lettering.png`.
- New /place category `water` (PlaceCategory.WATER, appended to the API list; lang via gen_street_assets.py): on the export a lake/bay
  name in white spaced serif italics sized by radius (`tools/previews/hertz_water_name.png`). Hertz look pins areaInk/streetInk/waterInk.
  **Thomas 2026-12-08: "i only care about the map export — stop making changes to map+"** — export work only from now on. He chose to KEEP the live-map street/lettering changes already made.
- Export: water names only where their whole box is on the sheet's traced water (`aiWaterTester` over `terrain.shapes.water`,
  projected; `AI_WATER`), sliding round the place and shrinking to 0.55 before being left off; a /place named like a station or stop
  within 200 blocks is not repeated as map text (Point Lookout).
- Route 19 at Kalamazoo/Kamiezoo (export): `schematic.js laneOrders` also compares a line that FANS out (loop arms) by its mean
  heading + ranks partings by how sharp they are; `buildGraph` lets a segment pass a SIBLING part of its own end station that lies on
  its track ≥25 blocks from the end (19's upper level on A/D's track); `map.js aiDotsOnLanes` (export relayout only) puts a stop served
  by ONE subway line onto that line's lane (moves its label, bars and hidden background square too — every local stop beside an
  express now sits on its own line, as on the PDF); `joinSchematicLanes` slides a lone lane leaving at an angle onto the row's lane end
  (`endShift`, drawn by `ribbonScreenPath`) instead of offsetting it sideways. Preview `tools/previews/hertz_route19_before_after.png`.
- Export: `aiMergeHubs` draws overlapping glyphs of one station as ONE circle (`gl.mergeR`, others `mergedInto`; Albany's two
  subway parts were a lumpy double blob) — `tools/previews/hertz_albany_one_circle.png`. `aiDrawLabels` can set a name at an angle on an
  east-west line (now 30°, preferred for plain stops — see the 30° entry below). Tried and REMOVED: pushing light rail off the subway lines south of Albany (they
  really cross the A/D; the push only added a bump on the Tall Mountain line).
- Export labels (`aiDrawLabels`): a station's name may sit by ANY of its subway dots (Canarsie's hung off the L/C/E capsule on a
  leader; now beside its 3 dot — `tools/previews/hertz_canarsie_label.png`); the name dot is the main part unless that is a
  background stop hidden under a subway dot (`nameDot`; Muck Shower, John Kennedy Peninsula); thin light rail costs 0.45 of a line
  when a name crosses it (ferries full). Tried and REMOVED: names hopping over the other lanes of a row (put Kamiezoo's name across
  the A/D). Leaders left: Harold Washington Library, Muck Shower (a Washington Light Rail stop sits where its name would go).
- Export overlaps (Thomas: "can we reduce overlapping lines"): `schematic.js buildGraph` `expressBeside` — an express on its own track
  (other line's local stops skipped) that stays within `EXPRESS_STRAY` 110 blocks (or 15% of its length) of a chain of other main
  segments joining the same stations (≤1.35× detour; chain may start/end at a sibling part, the sibling end is passed through too)
  runs THROUGH that chain's stops, so it is printed beside the local: the 3 Idlewild–Canarsie beside the C/E (was printed on top,
  ~180 px). Overlap pairs (scratchpad `overlaps.py`) 11 → 10. Tried and REMOVED: lane-aware node–edge clearance for shape nodes
  (made the 3 cross the 4 at Intervale Square). Junction easing in `buildCurves` (smoother curves) is in the code but fires nowhere on
  Baker City (looser versions made a hump on the 4 and an L/2 crossing at LavaLand). Left: Morgan 3 under the 1/2 bend, thin light
  rail at Albany. Preview `tools/previews/hertz_express_beside_local.png`.
- Export Idlewild = one circle (PDF): `Schematic.layout` option `mergeClose` (map.js passes 25 only while exporting) — parts of one
  station within 25 real blocks whose lines must CROSS there (`crossingSiblings`: by the real track 80 blocks out, lines at least
  ~26° apart, every pair of a line's arms) lose the `Dsame` repulsion and get a pull (`mergePull` 3) back to their real spacing, so
  `aiMergeHubs` draws one circle and the 3 crosses the C/E under it. Only Idlewild qualifies on Baker City; parallel parts (Sherwood
  3/4, Ebisu) stay apart — merged, Sherwood's 3 and 4 were forced across each other. Overlap pairs 10 → 9. Tried and REMOVED for
  Morgan (3 under the 1/2 bend; the real 3 crosses the 1/2 twice there): node–edge clearance against sibling parts (3's dot jumped
  onto the 1) and running the 3 through the 1/2's platform (`siblingHop`; tangled the 1/2 eastward, layout shifted sheet-wide).
  Preview `tools/previews/hertz_idlewild_one_circle.png`.
- Export names at 30° (Thomas: the PDF's are "30 or 60", then "60 is unpleasurable — move the bullets"): `aiDrawLabels` measures
  which way the DRAWN lines leave each part (`runDirs`, from the ribbon screen paths, not the real track) and every plain stop on an
  east–west run (one main line, no capsule/merged hub, weight < 3) PREFERS a 30° name — rising from the dot above the line, else ending
  at it from below-left — with its letters and badge rotated too; interchanges stay upright (Albany, Kalamazoo). The block's corner
  sits on the dot's diagonal far enough out to clear the line. No 60° at all; bullet rows are placed after the names and step aside
  (Fey River's 1·2·◆2). 45 names rotated on Baker City. Preview `tools/previews/hertz_30deg_names.png`.
- Export overnight polish (2026-12-08 night, Thomas: "define everything my map and the hertz map has… find every ugly point or code
  that might make lines break"): a 23-check grader (`tools/mapgrade/grade.py FILE.svg [--list]`, rubric.md; renders from `buildAiDocument("hertz").toSVG()`) went from 12 to 20/23 on the frozen live data. Fixes:
  `assignLocalSlots` rows must be mutual and beside, not past the other line's end, unless the same colour runs on (no pinch at stops;
  Albany's 1/2 X gone); a partial corridor order keeps its known pair; `holdLoneLanes` (a lone lane keeps its offset); `schematic.js`
  densifies straight runs (8 blocks) and shares a piece between two bends by sharpness (Kransfield kink); `aiDotsOnLanes` centres
  capsules; `aiMergeHubs` crossing parts merge at the lines' meeting point sized to the lanes (Kalamazoo, Ebisu); terminal squares
  reserved before labels and searched round a merged circle (none fit at Albany, like the PDF); unserved stations left off;
  `routeIsSecondary` reads a "Monorail"/tram NAME on the sheet even with MTR type normal (export only); a light rail / cable stop whose
  name starts (or is started by) a subway station's within 160 blocks ("Harold" / Harold Washington Library) prints no name of its own
  (`schem.alias`, export only; never ferries — snapping them onto the subway dot dragged the Canarsie ferries along the C);
  labels: half-step rings, leaders +80 cost, 30° names may also FALL (k 2), letters at the dot's end, padded boxes over both rows.
  Left: Morgan 3 under the 1/2, Barnfield swap just outside the capsule, JKP leader, Sherwood two circles,
  Route 19 over the D. Previews `tools/previews/hertz_night_before_after.png`, `hertz_night_after_full.png`. Dev-page renders only.
- Export Albany light-rail knot (2026-12-09): subway lines are ~30 blocks wide on the sheet, so light rail beside them landed on them.
  `applySchematic` (export only, `SCHEM_SHEET` = sheet scale + lane step set by `buildAiDocument`) → `bgClearance`: a light-rail stop
  inside a main corridor moves to the nearest clear spot whose links cross the fewest main lines, ≥1.3 lanes from other stops (not
  stops at a subway glyph, of a station with a subway part, or of ONE line riding along the main line — Route 19 keeps its lane); a
  short link whose stop is drawn far from its track's end is drawn straight when that crosses no more main lines (not links touching
  a ride-alongside stop). Background lanes now ramp like main lanes on the schematic (a 5-sample window flipped them). Background
  labels try 6 rings and never sit nearer another stop of their own line. Tried and REMOVED: pushing every point of a light-rail line
  off the corridors (zigzags), trimming a line to where it passes the glyph (no gain, bent Route 19), stronger simplification (Route 19
  zigzag). Preview `tools/previews/hertz_albany_light_rail.png`. Dev-page renders only.

### MAP+ ROUND 2: BACKGROUND MODES EVERYWHERE, LANE FIXES, DIAMOND ROWS, PLACE TEXT, APM/BUS ROUTE KINDS (2026-12-08) — dev-page renders (run/mapdev) + whole-tree javac; route screen never opened in a client; NOT built/deployed, uncommitted

- Light rail / APM / bus / ferry / cable car are background lines on EVERY look and the live map, not only the schematic sheet:
  `markSecondaryLines` (prepareGeometry) sets `s.secondary` / `s.bus` + `state.bgHex`; `bgHexSet()` (the MTA sheet keeps its own empty set).
  Live labels of background stops: small grey, no bullets/badge. A background stop within 160 blocks of its station's subway part is drawn
  AT the subway glyph on the schematic (no stray interchange stubs).
- Lanes: `assignLocalSlots` counts a neighbour only if it is still beside at an inward probe (`inwardProbe`, 3×SLOT_TOL) — lines that only
  TOUCH at a station no longer form a row (West Town 1/2 crossed); the side is also measured at that probe. `schematic.js laneOrders`:
  compares partings by where each line HEADS (far end of the next corridor) when the first bend node is ambiguous, and between two
  real partings takes the order from the one where the lines do NOT both stop (`graph.stops`), so a forced swap lands under a shared
  capsule (3/4 now swap at Barnfield, not at Intervale Square).
- Hertz labels are plain letters ("3·4"); diamonds live in the bullet rows (`aiDrawLineMarks`: expresses folded into local segments via
  `coveredBy` count as running beside them; rows sorted by service, reversed on right-to-left lines → "3 4 ◆4") — the PDF's way.
- Places on Hertz: `aiDrawPlaceNames` (map text, no pins: blue capitals for district/civic/sports, blue serif otherwise, green for parks).
  Baker City has only 6 `/place`s and NO street data anywhere (basemap = land/water/vegetation).
- Route kinds APM + Bus (`mtraddon/RouteKinds`, AddonStore `routeKinds`, C2S `addon_update_route_kind`, S2C `addon_route_kinds`,
  `ClientRouteKinds`): route screen Type row gains "APM" / "Bus" (MTR type set to NORMAL); DispatchMapData sends them as `routeType`;
  map draws APM like light rail, buses as thin dotted lines (legend "Bus").
- Previews `tools/previews/hertz_schematic_full.png|svg`, `hertz_westtown_merge.png`, `hertz_diamond_rows.png`.

### MAP+ SCHEMATIC LAYOUT / HERTZ EXPORT (2026-12-07) — dev-page (run/mapdev) export renders only; NOT built/deployed, not seen in game, uncommitted

Thomas (his hand-made Baker Metro PDF in `~/Documents/Baker City/bakery city geographic.pdf` vs our thin octilinear Hertz export): match its
line shapes / style / simplification; then "one name per station, limited express, more flowing, no odd crossings where interlining starts",
"why is the geography so distorted" (density warp now OFF: `equalize: 0`), "polish it". `dispatch/schematic.js` (`window.Schematic.layout`):
corridor graph → energy descent → fillet arcs (radius 260, gentle 0.6, fine arc steps) → IDW warp for everything else; `laneOrders` = a
crossing-avoiding lane order per corridor (follow two lines to where they part, compare turns), returned per point as `segOrders`.
`map.js`: `applySchematic` (pref "Schematic layout" or the export's `look.schematic`), background lines (light rail / ferry / cable:
`routeIsSecondary`, server sends `routeType`) thin + square stops + grey labels that never sit on a line; ferries straight pier-to-pier
dashes. Lanes: `assignLocalSlots` uses the corridor order, else a neighbour's, else the side the other track really runs on; arc-length
ramp (SCHEM_LANE_RAMP 70); `joinSchematicLanes` joins a colour's lanes at stations (an alone lane takes the shared corridor's offset; a swap
where every line stops happens under the capsule). Export (LOOKS.hertz `schematic`, `lineBullets`, lineScale 3.1): one label per station
(all parts' services, limited-express diamonds only), two-line long names, `aiDrawLineMarks` (terminal squares + bullet rows along
lines), key merged per line name + "Light rail / ferry stop" row, calm terrain. Another session added `look.layout === "mta"` hooks
(mtamap.js) — leave them. Open: light-rail tangle round Albany (real track), cramped Route 19 loop at Kalamazoo, a few long leaders.

### FREE-FORM BUILDING: SNUG + NUDGE TOOL (2026-12-08) — READ `FREEFORM_PLAN.md` — Snug shipped in 3.4.38; Nudge: whole-tree javac + scratch server + scratch-client screenshots, tool clicks never tried, never run with Sodium+Indium; RELEASE 3.4.40 built 2026-12-08 19:02 (scratchpad APFS clone of the whole tree), in build/libs + releases/, DEPLOYED to both profiles 2026-12-08 (first launch with Indium still to come); uncommitted

Thomas OK'd **Indium** in both packs, so position-dependent meshes may now use `emitBlockQuads` (Indium is in both packs now; the "no Indium" hard rule
below still holds for anyone else's pack — the mod only RECOMMENDS Indium). Phase 1: `block/Snug` + `client/render/SnugModel` — a
registered block slides onto a slab floor / half wall (offset derived from the neighbour's collision shape, nothing stored);
only the bench so far. Phase 2 **Nudge** ("any block placed anywhere"): `nudge_tool` / `/nudge <pos> [x y z]` push any non-full-cube
block of OURS off the grid in pixels (±16) — offsets in a per-world map (`block/Nudge`, `block/Nudges`), read by shapes
(`AbstractBlockStateNudgeMixin`, hot path), the chunk mesh (`SnugModel` wraps every eligible block) and BERs
(`BlockEntityRenderDispatcherNudgeMixin`). Round 3 (after 3.4.40, NOT built/deployed): the whole fare line is snug (turnstiles, HEET, cap, dividing walls, doors, fare
machine, trash can settle onto slab floors; upper cells follow via `Snug.drop`), multi-cell things nudge as one (`block/Cells`),
all shape moving is in `block/Placement` + the mixin (which also answers `exceedsCube` for movable blocks). Walking through a
moved turnstile is NOT tested. Round 4 (NOT built): Nudge takes ANY mod's
block except air, fluids, full opaque cubes (`SnugModel` wraps every such model; `Nudge.mark` flags `exceedsCube` per nudged
kind). 3.4.43 (another session's build) shipped that mid-way; **3.4.44 (another session, 2026-12-08 22:39, deployed to both packs) has all of it**, incl.: neighbours draw their face beside a nudged block (`BlockCullNudgeMixin` seen in the scratch client, `SodiumOcclusionNudgeMixin` never run). Cost of wrapping every model in the real packs not measured. Phase 3 **Shape Block** (2026-12-09, in 3.4.45; javac + scratch server + scratch-client screenshots, no click tried):
`block/shape/*` + `client/shape/*` — one block state, no renderer/ticker; a painted 16×16 section extruded along an axis in any
block's texture, drawn into the chunk mesh from the block entity's render attachment (invisible without Indium). Brush = editor,
sneak + brush = turn, pick block copies. Assets `tools/gen_shape_assets.py` (no blockstate file: BlockStateResolver). **Phase 3b (2026-12-09; Shape Block + Wand shipped in RELEASE 3.4.45, built from a scratchpad clone of the whole tree, deployed to both profiles 2026-12-09 16:10; no click tried by hand, never run with Sodium+Indium):** the Shape Block is now 16×16×16 pixels
with a texture palette (`ShapeData` interned; NBT `Voxels/Palette/Index`), edited by the **Shape Wand** (`shape_wand`: two
pixel-snapped corners across blocks → Fill / Carve as box, slope or round, undo; `block/shape/ShapeEdits`, `/shape …`); solid
blocks become Shape Blocks only when carved and turn back when full. Wand modes Box / Push-pull (flat face) / Outline (points on a plane) / Paint; edits up to 64 blocks a side (whole blocks swapped, 64³ ≈ 0.5 s), undo 50 steps. **Phase 3d (2026-12-09 evening, RELEASE 3.4.46 built from a scratchpad clone 18:32 and deployed to both profiles; javac + scratch server + one client screenshot, menu/overlays never drawn):** `copy_tool` (`block/shape/ShapeCopy`): copy a box (states, shapes, BE data, nudges) → paste turned/mirrored, or lay it along a curve through clicked points (Smooth = bent pixel by pixel, Whole blocks = sweeper columns), undo shared with the wand; wand modes Beam (bar at any angle) and Brush. Detail: FREEFORM_PLAN.md §3d. **Phase 4 (2026-12-10; whole-tree javac + scratch server with WorldEdit, nothing seen in a client, NOT built/deployed):** nudge offsets travel with the block — in block entity data (`BlockEntityNudgeMixin`, so Axiom/WorldEdit/clone carry them) and through WorldEdit for every block (`WorldEditNudgeMixin`, compile-only `libs/worldedit-mod-7.3.0.jar`, untracked); stale offsets are swept; Axiom does NOT carry offsets of blocks without a block entity. **Combined Block** (`block/combo`, `combo_block`): placing a block into a taken cell puts several things in one block (look, shape, light only). Detail: FREEFORM_PLAN.md §4. **Phase 4b (2026-12-10; javac + scratch server `/turnaudit` + WorldEdit //rotate; Axiom itself never run, NOT built/deployed):** every block of ours turns and flips with `BlockState.rotate/mirror` (`block/Turns` + `AbstractBlockStateTurnMixin`, filled in from properties; 215 of 275 blocks turn), Shape + Combined Block carry `facing`/`flipped` (data turned on read, baked on edit), offsets turn with their block, and Axiom copy/paste carries offsets of every block (`@Pseudo` mixins + `block/AxiomNudges`, `client/render/AxiomCopy`; compile-only jars in `libs/`, never commit them). Detail: §4b. **4c (javac only):** Nudge Tool multi-select — sneak + left-click picks blocks, a push / pull / reset on one moves all (`block/NudgeSelection`, `/nudge select …`). **RELEASE 3.4.49 (2026-12-10 15:31, scratchpad APFS clone of the whole tree — carries the other sessions' uncommitted work too) in build/libs + releases/, DEPLOYED to both profiles; phases 4 / 4b / 4c never run in a client, Axiom never run.** **4d (javac only, NOT in 3.4.49):** Shape Wand + Nudge Tool as entries of Axiom's builder-tool slot (`client/axiom/AxiomMenu` proxies + `AxiomToolsMixin`, icon mixins, C2S `nudge_click`). **4f (javac only):** a click on a face inside a cell (underside of a top slab) puts one of our blocks into that cell's free part, resting on the face, as a Combined Block part when it fits (`Combos.placeInside`). **4e (javac only):** stained glass etc. drawn see-through in material blocks (`ShapeModel.emitBlockQuads`, Indium only) and usable / carvable in Shape Blocks (`ShapeEdits.wholeBlock`).

### CONCRETE UNDERSIDES (2026-12-07) — generators re-run + whole-tree javac + offline preview; NOT built/deployed, not seen in a client, uncommitted

Thomas (screenshot of a floor-block ceiling with a dark stripe per block): "make the bottom of all the concrete blocks nicer and more
uniform". Every concrete-family down face used the SIDE texture (dirt band + drips along one edge). New `platform_concrete_floor[_clean]_bottom`
(`gen_floor_assets.py` `concrete_bottom`: fine octaves only, small amplitude, side's average tone, tileable) is now the underside of the concrete
and tile floors, edge, edge slab, floor slabs, gap fillers (`gen_gap_filler_assets.py`), cracked floors (`gen_wear_assets.py`) and the code-drawn
curved edges / curved fillers (`CurvedEdgeGeometry` "bottom"/"bottom_clean"). Existing PNGs regenerated byte-identical. Preview
`tools/previews/concrete_underside_before_after.png`.

### SIGNALS ROUND 2: POLES, SQUARE LAMPS, MANUAL LINKS, ST CLOSE-IN (2026-12-07 evening) — whole-tree javac + scratch server (ST run) + scratch-client screenshots; links/placement clicks NOT tried; not built/deployed, uncommitted

Thomas: signals need poles; lamps square ("pixels"), not circles; signals and car markers on the same pole; manual links to
switches/segments as well as automatic; re-checking every 10 s is too much; "the station timer straight up doesn't work".
- `signal_pole` (`Signals.POLE`, a `PoleBlock` with the stop marker pole's model: same gauge/finish, OPERATIONS tab). `block/PoleMountable`
  + `PoleBlock.canReplace`: clicking the SIDE of an upright pole with a signal or car-stop marker replaces that segment. Signal gets new
  mount `pole` (APPENDED to `SignalBlock.Mount`, 48 states/block; render type MODEL for that state = the pole model, head + clamp straps
  by `SignalRenderer`); its loot also drops a `signal_pole`. A marker becomes mount FLOOR (its pole already runs the cell; no pole drop).
  Floor/ceiling signals touching a pole (or a pole signal / non-wall marker / pids_pole) above/below run their post into it, no foot plate.
- Lamps are squares (bezel + lens + pale core), canvas 0.15 px off the face.
- Rebind: full pass every 30 s (`REBIND_EVERY` 120) + immediately when the bound rail is gone (`stillThere`).
- Manual links (`SignalBlockEntity` LinkTrackA/B, LinkEnd, LinkSwitch; `SignalEngine.NO_LINK` = auto; Config carries them; C2S
  `link_signal`): screen rows Track / Block ends / Switch (home only) with Pick… / Auto. `client/mtr/SignalLinkMode`: next brush click
  sets it (track = node + the rail MTR says you face; end = another signal; switch = a node), click swallowed client-side (FAIL).
  Engine: linked rail any distance (travel test, then any way); linked end passes over signals in between (≤2 km); linked switch read
  wherever met ahead, else its own position via `PointsEngine.first`.
- ST close-in: an ST only changed the lamps (MTR still held the train). Now the train that timed it gets a permit (to the next signal of
  ours) and `VehicleSignalMixin` (priority 900, inside the points gate) runs `SignalEngine.closeIn` on `railBlockedDistance`: up to 8 m
  behind the leader's tail at the posted speed; stopped trains restart only with ≥5 m room.
- **MTR 4.0.1 `railBlockedDistance` (javap):** per segment ahead, (1) `checkAndBlockSignal` (MTR COLOURED signal blocks) → held at that
  segment's start; else (2) `VehiclePosition.getClosestOverlap` → stops `stoppingSpace` behind the train ahead. So with no coloured MTR
  signals a train ALREADY closes in on the one ahead; the close-in hook only matters on coloured-signal track. world_baker2 (Baker City)
  has none (`signal-blocks/` empty).
- Scratch test (ports 25571/rcon 25581/web 8897, clone of the points rig world, javac from a src copy with DepartureBoardScreen's 2 foreign
  errors patched there only): Line 1 x=-5, ST at -7 52 -445 on the platform rail + GT 5 km/h over 190 m at -7 52 -252 to make the leader
  crawl. 6 min: 2 permits granted, ST went red → yellow+lunar ~2 s before the follower (capped to 25 km/h) reached it, then the follower
  rolled on behind the leader by MTR's own overlap rule; `closeIn` loosened 0 times (MTR never held it). `/signalinfo` now prints
  "ST permits N, close-in M". Screenshots `tools/previews/signals_poles.png` (pole columns: on top, clamped mid-pole home + GT, hanging,
  dwarf; lamps unlit = unbound) and `signals_square_lamps_tunnel.png` (lit square lamps). Post colour fixed to the pole texture (0x252528).
- Thomas: the ST "never triggered a red signal" (it only timed with the station occupied, which with MTR's own close following and
  90 s+ headways almost never happened). NOW an ST times EVERY train like a GT (rests at red, enforces the posted speed); cleared it shows
  the block aspect, but YELLOW (+ close-in permit) when the block ahead is occupied. Scratch check (200 s, 3 STs): red at rest with the
  block clear; -7 52 -445 went green+lunar at 48 s and 9 52 -330 at 92 s as trains arrived, then red behind them.

### POINTS / SWITCHES (2026-12-07) — whole-tree javac + scratch server on the real network + ONE client screenshot; `points.enabled` defaults to FALSE; PR 1526 renderer ported (one screenshot), not built/deployed, uncommitted

Thomas's answers: memory `switches-signals-decisions` (throw time + locking, blades + point machine, hand/redstone, per-switch priority track; manual
drivers choosing the route = NOT started). MTR PR 1526's code is not reusable on 4.0.1 (edits TSC core); its models were NOT looked at — do that before
iterating on the hand-drawn blades.
- `mtraddon/signal/PointsEngine` (sim thread, SIM clock with rewind guards): points = a node where 2–3 rails leave the same way and ≥1 the other way
  (found lazily from `positionsToRail`, branch 0 = straightest; ~450 on world_baker2). `VehiclePointsMixin` wraps every `railBlockedDistance` call in
  simulateMoving (1) / simulateStopped (4) (`< 0` = clear) with `gate()`: collect the points ahead (stops at a dwell segment, a reversal, or where MTR
  already blocks), take ALL or none, report blocked 1.5 m short of the first not set + held. Locks release when the tail is at/past the node. A dwelling
  train pre-sets its route 12 s before the dwell ends (`early`). Nearest train / the machine's priority branch may take a lock from an uncommitted holder.
  BACKSTOP: 20 s waiting while MTR says clear → the train ignores points for 15 s (`forced through` in `/pointsinfo`).
- Bugs that cost time (do not reintroduce): vehicle ids are random longs, NEGATIVE ones too (no `holder < 0` tests; `NONE = 0`); a nose standing AT a
  node is not on the points; a train that exactly fits its platform stops with its TAIL at the node (release at `tail > node - 0.5`); taking points one
  by one deadlocks crossovers; a fast train must not lock past a slower one in front.
- A/B on the scratch server, 7 min each: OFF = 4 trains still for 2 min / 0 for 4 min; ON before the backstop = 21 / 10; ON with backstop = 11 / 0,
  5 forced through. So locking still delays trains (Albany throat, dense switches) — find why before turning it on by default.
- `mtr/PointMachineBlock(+Entity)` + `mtr/Points` (registration, C2S `update_points`, S2C `points_state` to players within 160 blocks, pump, `/pointsinfo`
  = counters + the 10 switches trains waited at longest with the reason): binds to the nearest points within 8 blocks, right-click = throw, redstone =
  diverging, brush = `client/mtr/PointMachineScreen` (throw time, "Goes first", "Set now"). `client/mtr/PointsClient` draws two blades + stretcher bar +
  drive rod (OverlayBuffers, debug quads). Home signals: lower head red until the switch is set (`SignalEngine.walk` → `PointsEngine.facing`).
  Assets `tools/gen_points_assets.py`. Preview `tools/previews/points_blades.png` (blades too pale there, darkened after; machine model is a placeholder).
  NOT verified: any click, the screen, redstone, a throw seen in a client, the priority rule, home signal lower head with points, 3-way blades.
- **Turnout renderer PORTED from MTR PR 1526 (MIT, attribution in the file headers)** — replaces the hand-drawn blades: `client/mtr/points/RenderPoints`
  + `RailObjModel` (PR code; the rail style's own OBJ split into sleepers/rails, moving blades, frogs, check rails, long bearers, a point machine OBJ
  `assets/…/models/points/point_machine.obj|png` drawn beside EVERY switch, empty-hand right-click on it throws), fed by our adapter `points/Points` +
  `PointsState` (from `points_state`, which now carries node + exit end positions; rails looked up in `MinecraftClientData.positionsToRail`). Hooks:
  `MainRendererPointsMixin` (prepare before / render after `RenderRails.render()`), `RenderRailsPointsMixin` (4.0.1 lambda names
  `lambda$renderRailStandard$17/$16` — skips MTR's segments inside a turnout), `RailResourceSchemaAccessor`, `CustomResourceLoaderPointsInvoker`.
  C2S `throw_points` → `PointsEngine.requestAt` (waits up to 20 s for a lock to clear). MTR 4.0.1's shaded fastutil has no `ints.*` maps.
  Scratch client screenshot `tools/previews/points_turnout_port.png` (one 2-way switch, static). NOT verified: blades seen moving, the right-click
  throw, 3-way, tilted rails (our `RenderRailsTiltMixin` cancels the same method), Iris shaders, a turnout with no 3D rail style. The `point_machine`
  BLOCK is now only the controller (priority / throw time / redstone) and still has its placeholder model next to the drawn machine.

### TRACKSIDE SIGNALS + TIMERS (2026-12-07) — whole-tree javac + scratch-server run against real trains + scratch-client screenshots; NOT built/deployed, brush screen never clicked, uncommitted

Thomas (after MTR PR 1526 / TSC PR 36, points — unmerged, 4.0.6): our own signals with timers FIRST, then switches (throw time + locking, blades + point
machine, hand/redstone throw, manual drivers choose the route; global + per-switch cooldown). His answers: memory `switches-signals-decisions` (do not re-ask).
LATER idea, not started: realistic curve/switch speeds. Built so far (signals only):
- Blocks `signal_automatic` / `signal_home` / `signal_dwarf` (`mtr/SignalBlock` + `SignalBlockEntity`, registered by `mtr/Signals`, OPERATIONS tab, 40 states
  each: FACING = way the lenses look (toward the train) × MOUNT floor|ceiling|wall_left|wall_right|wall_back × HORIZONTAL). No collision. Everything is drawn by
  `client/mtr/SignalRenderer` (boxes first, then lamps + plate text); block model is particle-only. MTR brush → `client/mtr/SignalScreen` (FlatPaScreen): No timer /
  Grade timer / Station timer, posted speed (0 = rail speed), timed length (0 = stopping distance from the rail speed, 25..200 m), lamps column/row.
- `mtraddon/signal/SignalEngine`: a signal BINDS to the nearest rail within 5 blocks running away from its lenses (anywhere along the rail, not only at nodes).
  Block aspect = train body between it and the next signal of ours (max 400 m) → red; next signal's block occupied → yellow; else green. DISPLAY ONLY — MTR's
  coloured signal sections still decide whether a train may enter. Home lower head = green straight / yellow diverging (first facing switch within 150 m, from
  the approaching train's path; the switch module will feed it later). GT: red until `length/speed − signals.clearLeadSeconds` after the train's front entered
  the timed stretch, then block aspect + lunar lamp; automatic trains are capped to the posted speed in the stretch and brake for it (`VehicleSignalMixin`:
  HEAD of simulateMoving/simulateStopped + `@ModifyExpressionValue` on `Siding.getUpcomingSlowerSpeed` and `PathData.getSpeedLimitMetersPerMillisecond`);
  a manual driver passing it red gets the emergency brake until stopped. ST = same but only while the block ahead is occupied, clears to yellow (does NOT yet
  let a train close in past MTR's own block). Timer clocks are WALL time (Instant Deploy rewinds the sim clock). Config `signals.enabled/enforceTimers/
  tripManual/clearLeadSeconds`. Aspect reaches clients as the block entity's `Shown` int (update packet only when it changes).
- **`PathData.getOrderedPosition1/2` are the two ends SORTED, not in travel order** (entry = reversePositions ? position2 : position1) — cost a wrong first test.
- `/signalinfo [pos]` (level 2): binding, aspect, timing; with no position, how many trains are followed and where a few are.
- Verified on a scratch clone of world_baker2 (ports 25569 / rcon 25579 / web 8896): binding on real rails, red→yellow→green as trains pass, GT 30 km/h over
  60 m clearing ~2 s before each train and trains crossing 80 m in ~9 s; client screenshots of all three kinds, post/ceiling/wall mounts, row layout, plates
  (`tools/previews/signals_tunnel.png`). NOT verified: the screen, item placement (mount from the clicked face), manual trip, ST closing-in, home diverging.
  Assets `tools/gen_signal_assets.py`. Scratch javac recipe needs org.jetbrains annotations on the classpath and must NOT add the un-remapped modmenu jar.

### SLAB EDGE MATERIALS + CONCRETE FLOOR SLABS (2026-12-04) — whole-tree javac + scratch-server placements; RELEASE 3.4.36 (scratchpad clone of the whole tree) DEPLOYED to both profiles 2026-12-04; not seen in a client, uncommitted

Thomas: "why can't I select the block type instead of concrete" + "slab variants of the concrete that work with the platform
slab and full concrete blocks". (1) The slab edge item is now a `PlatformEdgeItem` too (same sneak-click / air-click picker);
with a material it places `platform_edge_material_slab` (`mtr/PlatformEdgeMaterialSlabBlock`, no item, 256 states: facing ×
half × waterlogged × `material` = the curved edge's 16-slot palette index), drawn in code (`client/mtr/EdgeSlabGeometry` on
ShapeModel, no blockstate file). Two same-material slabs = a full flat material curved edge; drops/picks as the slab item with
`EdgeMaterial`; picker retexture keeps a slab a slab. (2) `platform_concrete_floor_<N>[_clean]_slab` × 8
(`block/ConcreteFloorSlabBlock extends ConcreteFloorBlock`, 16 states each, so every edge adopts from it by instanceof): same
joint grid, two slabs = the full floor block, brush flips the half; blockstates reuse the edge slab's body models
(`gen_floor_assets.py` `concrete_floor_slab_assets`). Server-verified: placements, merges, /fill joints, adoption of pitch+clean
by edge and edge slab, drops with material, no mixed-material merge. NOT seen: the code-drawn material slab's look, pickers.

### PLATFORM EDGE SLAB (2026-12-04) — whole-tree javac + offline render + scratch-server placements; RELEASE 3.4.35 BUILT (scratchpad clone of the whole tree, carries the uncommitted scheduling / .ai export work), in build/libs + releases/, DEPLOYED to both profiles 2026-12-04; not seen in a client, uncommitted

Thomas: "add a slab variant of our platform block". NEW BLOCK ID `platform_edge_slab` (`mtr/PlatformEdgeSlabBlock extends
PlatformEdgeBlock`, DECORATION tab after the full edge, plain BlockItem): the edge's properties + `half` bottom|top +
`waterlogged` = 512 states; `platform_edge` itself is untouched. Vanilla slab click rules; a second slab in the cell makes
a full `platform_edge` (no double state); MTR brush flips the half. Adopts floor pitch/clean + joints like the full edge;
still a `PlatformHelper` (MTR's door test scans cells around the doorway, half height is irrelevant). CONCRETE ONLY — a
material edge is a flat-cut curved edge and a half-height one would double that block's states; `PlatformEdgeItem.isEdge`
excludes the slab. Assets: `tools/gen_floor_assets.py` (`platform_edge_slab_assets`, also writes lang + pickaxe tag;
recipe 3 edges → 6 slabs). Preview `tools/previews/platform_edge_slab_front|back.png`. Scratch server (no client): click
placement bottom/top (top face, underside, side halves), merge to full edge, /fill adoption + joints, waterlog, brush flip,
loot. NOT seen: in-game look, doors opening beside it with a real train, outline/collision feel.


## Where things are documented

Plan / handoff docs at the repo root hold decisions, build logs and open items; `CLAUDE_HISTORY.md` has the
section named in the last column (grep the heading).

| Area | Read first | History heading |
|---|---|---|
| PA network (boxes, speakers, announcer, templates, tokens, train PA) | `PA_TRAIN_PLAN.md` | PA / SPEAKER SYSTEM ON FLATUI; PA TRAIN ANNOUNCEMENTS; Architecture; Key invariants |
| PIDS (NYC, railroad, departure boards), platform picker | — | v2.3.0; DEPARTURE BOARDS; v1.5.0 state |
| MTA sign system, pictograms, sign poles/arms, posters | `SIGN_PLAN.md` | MTA SIGN SYSTEM; SERVICE CHANGE POSTERS; SUBWAY SIGN POLE; SUBWAY SIGN WALL ARM |
| Fare gates, turnstiles, HEET, doors, dividing walls | `TURNSTILE_V2.md`, `TICKET_RESEARCH.md` | TURNSTILES + HEET v2; FARE-CONTROL GATES; EMPLOYEE DOORS + WALL CORNERS; 2.4.17 |
| El kit v2, ESI theme, stairs, handrails | `EL_STATION_PLAN.md`, `EL_V2_HANDOFF.md`, `ESI_PLAN.md` | EL KIT …; STAIR KIT v3; HANDRAIL REWORK; ESI … |
| Subway walls, floors, platform edges, slabs, tile band, columns, benches, lamps | `GAP_FILLER_PLAN.md` | STATION FLOORS; BUG-FIX + QOL SESSION; PLATFORM EDGE …; TILE BAND STEPS |
| Material blocks (ramp, stairs, slab, wall, fence, vertical slab, ramp rails) | — | MATERIAL …; RAMP RAILS; BLOCK-STATE DIET |
| Gap fillers, curved platform edges | `GAP_FILLER_PLAN.md` | GAP FILLERS; CURVED EDGES BY HAND |
| Bridge / arch / earthworks / structure sweep / pillar tools | `ARCH_BRIDGE_PLAN.md`, `STRUCTURE_SWEEP_PLAN.md` | BRIDGE CREATOR; ARCH BRIDGE CREATOR; EARTHWORKS; STRUCTURE SWEEP |
| Track geometry (tilt, compound curves, track editor) | `TRACK_GEOMETRY_PLAN.md` | TRACK GEOMETRY |
| Dispatch addon (hold rules, dwell, groups, lifts, door obstruction) | `ARCHITECTURE.md`, `PROGRESS.md` | MTR DISPATCH ADDON; INSTANT-DEPLOY CLOCK REWIND |
| Platform / route / line-folder screens, line styles, dashboard rail | — | PLATFORM SCREEN OVERHAUL; ROUTE SCREEN; LINE FOLDERS; LINE STYLE EDITOR; DASHBOARD TOOL RAIL |
| Interlining, scheduling | `INTERLINE_PLAN.md`, `SCHEDULING_PLAN.md` | INTERLINING |
| Manual driving, crew, conductor | `MANUAL_DRIVING_HANDOFF.md`, `MANUAL_DRIVING_PLAN.md`, `CONDUCTOR_PLAN.md`, `SLOT_TAKEOVER_RESEARCH.md` | MANUAL DRIVING OVERHAUL; CONDUCTOR EXPANSION |
| Signals, points | memory `switches-signals-decisions` | (Active work above) |
| Free-form building (Snug, nudge, shapes, Indium) | `FREEFORM_PLAN.md` | (Active work above) |
| Map+ web map, basemap scanner, offline copies, Transit Guide, streets | — | MAP+ …; BASEMAP SCANNER REWRITE; SYSTEM MAP+ |
| Web dispatch station page | `STATION_PAGE_PLAN.md` | WEB STATION PAGE |
| Wayfinding, exits, places, layouts, MTR-Games API | `WAYFINDING_PLAN.md` | WAYFINDING |
| CCTV | `CCTV_PLAN.md` | CCTV CAMERAS + MONITORS + LINK |
| Atmosphere (lights, grime, litter, wear, weathering) | `ATMOSPHERE_PLAN.md` | ATMOSPHERE |
| Custom trains (M7, R62) — in flux, stripped from public jars | `M7_HANDOFF.md`, `M7_CONVERSION_NOTES.md`, `R62_NOTES.md` | IN PROGRESS — LIRR M7 |
| Usability audit, release/promo | `USABILITY_AUDIT.md`, `promo/HANDOFF.md` | — |

## Layout and conventions

- `com.stationannouncer` (common: `ModContent`, `block/`, `item/`, `net/`, `pa/`, `material/`, `rail/`,
  `atmosphere/`, `wayfinding/`, `track/`, `api/`), `mtr/` (blocks/tools that need MTR), `mtraddon/` (dispatch,
  crew, signal, interline, nav, disruption), `mixin/`, `client/…` mirrors them (`client/mtraddon/FlatUi`,
  `client/gui/`, `client/mtr/`, `client/material/`, `client/render/`).
- Ids via `StationAnnouncer.id(path)`; lang keys `gui.station_announcer.*`, `msg.station_announcer.*`; en_us only.
- Creative tabs (`ModTabs`, sorted by item id): Station Building, Fare Control & Furniture, Signs & Displays,
  Elevated & Modern, Operations, Tools, Atmosphere. Mounting poles go with what they hold up.
- Server-authoritative PA: the server picks recipients and volume, clients only present; TTS is client-side.
- Per-world data: `<save>/station-announcer-addon/*.json` and `<save>/station_announcer/`; client prefs under
  `config/station_announcer/`. Reading these files directly beats guessing when diagnosing a world.
- Git: one commit per feature/release, tag releases; commit or push only when Thomas asks. No CI.
- Play profiles: official launcher "1.20.4 Fabric Essential" and ModrinthApp "Baker City 1.20.4"
  (Sodium, Iris, FerriteCore, Axiom; no Indium).
