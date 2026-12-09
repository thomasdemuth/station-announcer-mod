# Scheduling + interlining rework — DESIGN (2026-12-01), awaiting Thomas's review, nothing built

Thomas's asks (do not re-ask): interline lines of different frequencies; real-time headways ("every
5 minutes IRL", ignore the Minecraft day; peak/off-peak in real time); short turns / yard runs /
peak express planned as ONE line so trips make room for each other; everything applied is visible
and editable where it makes sense (e.g. clicking a platform in the MTR dashboard); manage one line
across many routes and depots easily; hold preference per station / line; no suggestion that makes
things worse when simulated. Scheduling is built BEFORE the announcement overhaul.

Audit of the current code and MTR's limits: see the 2026-12-01 session (summary at the bottom).
Test world: `run/world_baker3` = APFS clone of "Baker City - Nov2026" (2026-11-29).

## 0. The real cases (from the save)

- **Line 2**: depot "187" (f=2 → 100 s, full line 187 St ⇄ Lookout Court) + depot "Slouson" (f=1 →
  200 s, Slauson ⇄ Lookout Court), both unlimited sidings. Today: 3 trains per 200 s on the core,
  gaps 50/50/100 at best — the full line never leaves a slot. Wanted: core every 120 s, every third
  trip a short turn (pattern Full, Full, Short → 187 St sees 2 and 4 min gaps). 360 s pattern does
  not divide the 1200 s game day → impossible with sliders, exact on the wall clock.
- **Line 1**: depots Armory A (7 sidings × 1 train, starts Armory) and Armory B (5 × 1, yard run
  straight to Woodyville), both f=1, depot group + a 35 s delay, platform group at Deep Canyon.
  Fleet-limited: departures are dropped when no train is home.
- **Line 4**: "Local & Limited" (4 routes chained), "Exp" (already real-time, 360 departures),
  "Sahara" shuttle, a drivable depot. **Liz Line**: "Liz Line" (North 1 + South Express) and
  "Liz Short" (North 2 + South local).

## 1. Service plans (the new core object)

One **service plan per line** (line = line folder / name before `||`). It owns:

- **Variants** = the line's depots, each with its route chain (MTR's rule: one path per depot).
  Shown as rows: name, stops strip, fleet (sidings × trains or unlimited), round-trip time.
- **Timing point** = a platform on the shared section where spacing is defined (auto-suggested:
  first shared stop in the busier direction; changeable).
- **Periods** on the real clock (see open question 2): each has a base headway at the timing
  point (any number of seconds) and a **pattern** — an ordered list of variants, e.g. `Full Full
  Short`, `Local Local Express`, or just `A B`. A variant can also be "extra" (runs on top, e.g. a
  shuttle on its own branch) or off in a period.
- **Hold preferences** (section 4) and per-variant layover limits.

**Translation into MTR (the plan is not a parallel system):** Apply switches each member depot to
MTR's own **real-time departure list** and writes the generated times through MTR's update packet.
The list is what MTR's depot screen shows and edits. Departure time of a trip = its slot time at
the timing point − running time from the siding to the timing point (from the simulator), so trips
arrive evenly where it matters, not just leave evenly. If someone edits the list by hand in MTR's
screen, the plan shows "edited in MTR" with Adopt / Regenerate. Removing the plan restores the
depot's previous mode (saved at first Apply).

Rule that follows from MTR: game-time and real-time depots cannot keep a fixed phase (game midnight
drifts). So every depot sharing track with a planned line must be in a plan (the screen says which).
Depots outside any plan keep working exactly as today.

## 2. Headless simulator (`mtraddon/schedule/sim`, pure Java, unit-tested)

Replays a set of depots for N cycles from MTR's baked data (per-siding stop times, path segments,
dwell incl. overrides, round trip) and models what the current solver ignores:

- siding acceptance (a departure with no train home is dropped) and fleet size
- platform and block occupancy along the whole path, both directions (a follower queues)
- terminal turnaround / layover, shared terminal tracks, platform groups (actual member used)
- looping (`repeatInfinitely`) and real-time depots on their true cycle
- hold rules (worst case), gap-filler minimum dwell, MTR's late-train dwell cut / speed-up

Outputs per stop and direction: headway list, worst gap, bunching, conflicts, dropped trips, trains
needed. Calibrated against the analytics the mod already records; the screens show "simulated vs
measured" so drift is visible. **Every suggestion and every plan Apply runs through it; a change is
only offered if it is better at every scored stop it touches and creates no conflict or dropped
trip.** Before/after numbers are shown per station, not one score.

## 3. Solver rework

- Works on the merged pattern over its true common period (no "one headway" assumption): 2:1, 3:2
  and per-period mixes are first-class. Without a plan it still helps ("fill the faster line's
  gaps") but says plainly when only a plan can make it even.
- Levers: departure phase per depot, holds at allowed stations, pattern order, layover at terminals.
  Scores the whole shared corridor in both directions plus every other section the depot touches.
- Fixes found in the audit: slider values above MTR's 10 no longer written; holds at platform-group
  stops keyed to the member platform; Apply no longer advances platform-group rotation behind the
  solver's back; looping depots modelled or excluded honestly.

## 4. Holds and preferences

- A hold stays what MTR can execute: a per-route dwell at a platform, tagged with its origin
  (Manual / Plan "Line 2" / Interlining section X).
- **Preference per station, optional per-line override**: Prefer · Allow · Never, plus a max hold.
  Set on the station/platform screen and in the plan. The solver holds at Preferred stations first,
  never at Never.

## 5. Where it shows

- **Platform click in MTR's dashboard → our platform screen**: per-route dwell rows already there
  gain the origin tag as a link ("Plan: Line 2 → open"), hold preference, and the simulated headway
  at this platform.
- **MTR's depot screen**: a strip "Service plan: Line 2 · pattern Full Full Short · open" (or the
  depot delay, editable there) — MTR's own real-time list stays the editable truth.
- **Lines & folders → line → new "Service" tab**: variants, periods, pattern editor, timing point,
  stringline + headway bars from the simulator, Apply / Revert. This is the "one line, 6 routes,
  3 depots" view.
- **Schedule changes list** (dashboard rail): every delay, hold and plan with origin, jump-to and undo.
- Web dispatch: read-only mirror first; editing later.

## 6. Build order (each step verified before the next)

1. Simulator + tests fed from `world_baker3` data; compare with recorded analytics.
2. Service plan model, storage, real-time list writer, revert. Rig: Line 2 pattern.
3. Solver rework + hold preferences + audit fixes. Rig: Line 1 Armory, a Line 4 / Liz period.
4. Screens (Service tab, platform/depot additions, changes list).
5. Scratch-rig pass on Lines 1, 2, 4, Liz; release.

## 7. To verify early (unknowns)

- How MTR 4.0.1 anchors real-time departures (UTC ms-of-day vs server local) and what PIDS show.
- Whether opening MTR's depot screen clamps slider values above 10 in 4.0.1.
- Real-time list size limits (a 24 h list at 60 s headway = 1440 entries per depot).

## 8. Open questions for Thomas

1. Line 2: pattern Full, Full, Short on a 120 s core (187 St gets 2 and 4 min gaps) — or Full,
   Short alternating (187 St even 4 min)?
2. "Peak in real time": real clock windows (e.g. 17:00–19:00 your time) or a repeating cycle
   (e.g. 20 min of peak every 2 hours) so a peak is always near when you play?
3. Line 4 / Liz peak express: which direction in which peak, and do expresses replace local trips
   in the pattern or run on top of them?
4. Line 1: target combined headway, and should yard-run trips (B) alternate with A?

## 9. Build log

- 2026-12-01 step 1a: `mtraddon/schedule/ScheduleSim` (pure Java) — MTR's siding acceptance replica,
  trains late home miss their departure, platform occupancy queue with delay carried forward, MTR's
  dwell-cut / speed-up recovery. Test `tools/schedule_test/ScheduleSimTest.java` (10 checks, run
  line in its header): the Line 2 slider case gives 50/50/100 s, "Full Full Short" on 120 s gives an
  even core and 2/4 min at 187 St. NOT yet: fed from a real world (needs an exporter of the baked
  stop times on a running server), terminal/turnaround tracks beyond platform occupancy, hold rules,
  gap-filler minimum dwell, looping depots, calibration against analytics.
- Thomas 2026-12-01: announcement "track number" = MTR's platform name (no separate field).
- 2026-12-01 step 1b: `/scheduledump` (`mtraddon/schedule/ScheduleExport`, level 2; `SidingSlotAccessor` gained a
  `getJourneyTime` invoker) writes `schedule_dump.json` in the game dir. Fixture from the Nov 2026 save:
  `tools/schedule_test/baker_nov2026.json`; real-line replay `tools/schedule_test/BakerRun.java <fixture> "Line 2" …`.
  ScheduleSim now decides acceptance per MTR round (`Depot.repeatCycles`, every train home at the start of each
  round) and then replays with real train availability. CHECKED AGAINST MTR + ANALYTICS: accepted counts per round
  equal MTR's own (Line 1 A 11/12, B 9/12, Line 2 24 + 6); Line 2 core replays 47–100 s (recorded at Albany:
  99/54/54/96/51/55); Line 1 replays ~900 s holes every round (recorded at Albany: 695–898 s holes on both days).
  Cause on Line 1: 12 trains on a ~1420 s round trip can run every ~120 s at best, the sliders ask for 100 s, and
  MTR's writer assumes every train is home at the start of each 2400 s round.
  Scratch rig for this: session scratchpad `rig/` (server.sh, rcon.py; 25567 / rcon 25577 / web 8896, clone of
  world_baker3). `~/.gradle/caches` had been deleted — restored with `./gradlew compileJava processResources` and a
  resolve-all init script (the javac-only recipe needs those jars).
- 2026-12-01 step 2a: `schedule/ServicePlan` (pure: variants + timing point offset + periods/patterns → one MTR
  real-time list per depot; `spread()` builds a fleet-proportional pattern) and `schedule/ScheduleDump` (fixture →
  replay objects). `tools/schedule_test/BakerPlan.java` on the real fixture:
  - Line 2 `Full Full Short`, 120 s at Slauson/4: exactly 120 s at every core platform in BOTH directions, 120/240 s
    at 187 St, no drops, no queueing.
  - Line 1 (Thomas: 120 s with 12 trains), 7 A + 5 B at Woodyville/3: 120 s is NOT runnable — the pattern gives
    each A train 1440 s per round and A's slowest siding needs 1488 s; MTR drops trips (240 s holes). First clean
    headway is 125 s. 120 s needs a 13th train (8 A + 5 B) or ~50 s less running time on A.
  - Line 1 spacing is even at the timing point (123–127 s) but spreads down the line (67–175 s back at Armory/2):
    every siding has its own acceleration/deceleration (3.1–3.8e-6 / 2.9–3.8e-6), so its trains run up to ~55 s
    apart over a round trip. A plan cannot remove that; equal siding settings or a mid-line timing point reduce it.
  NOT built yet: plan storage, the writer into MTR's real-time lists, any UI, per-siding departure timing.
- Thomas 2026-12-01: Line 2 = Full, Full, Short. Line 1 = **125 s with the 12 trains**.
- 2026-12-01 step 2b: `schedule/ServicePlans` (server): plans stored in `<save>/station-announcer-addon/
  service_plans.json` (plan + per depot what it ran before the first Apply + what the plan last wrote). Apply =
  replay first (`ServicePlan.evaluate`, refused when trips drop or trains queue unless forced) → each depot switched
  to MTR's real-time list through `PacketUpdateData` (same path as MTR's depot screen; clients are told). Revert /
  remove puts the saved mode + list back; status compares MTR's list with what was written ("edited in MTR").
  `/serviceplan put <json> | check | apply | force | revert | remove | status <line> | list` (level 2), e.g.
  `put {"line":"Line 1","timing":"Woodyville/3","headway":125,"pattern":"auto","variants":{"A":"Line 1 - Armory A",
  "B":"Line 1 - Armory B"}}` (`auto` = fleet-proportional; `periods:[{start,end,headway,pattern}]` for several).
  **Midnight rule found by replaying across midnight:** MTR repeats a real-time list every real day and assigns
  trains afresh each day, so a whole-day period must hold a whole number of patterns. `ServicePlan.slots()` spreads
  them exactly: Line 1's 125 s × 12-slot pattern runs as **126.3 s** (57 patterns a day); a plain 125 s list broke
  at midnight (7 dropped trips, a 999 s hole). Line 2 (360 s pattern) divides the day and stays 120 s.
  SCRATCH SERVER: both plans applied; MTR accepted every departure (Line 2: 480 + 240; Line 1: 57 per siding on all
  12 sidings, 399 + 285), status reports "as the plan wrote them". Real-time depots are never shifted by the old
  depot delays (`DepotGroupEngine.isShiftable`).
- 2026-12-01 step 4a (screens, first cut — javac only until screenshotted): packets `service_plan` /
  `service_plan_reply` (`ServicePlans.request`: get | check | apply | force | revert | remove, with the screen's
  draft as the same JSON `put` takes; reading is open, changes need `AddonServerConfig.canEdit`). The reply is the
  line's SNAPSHOT (plan, applied, the line's depots with fleet / round trip / timetable source / managing plan /
  "edited in MTR", timing-point candidates most-shared first, the action's report lines).
  Client: `ClientServicePlans` (snapshot per line), `ServicePlanPanel` (Trains tick list with a name box per depot,
  "Even spacing at" picker, "A train every N s", fleet limit line, Order box + Auto, Check / Apply / Revert|Remove,
  "Apply anyway" after a refused apply) drawn as the new **Service** tab of Lines & folders
  (`LineFolderScreen.openService(client, line, parent)`), and a "Service plan: <line>" button on MTR's depot screen
  (`AddonClientInit.registerDepotScreen`). The panel edits ONE all-day period; further periods of a stored plan are
  kept untouched. NOT built: periods editor, platform-screen tags, schedule-changes list, hold preferences, solver.
- 2026-12-01 MEASURED on the scratch server (real trains, 40 min after Apply, analytics `dep` gaps): timing points
  exact — Slauson/4 119–121 s, Woodyville/3 125–127 s; Line 2 outbound 117–123 s, 187 St 120/240 s, Albany/2 back
  115–125 s (short-turn trains run ~5 s later than full ones vs MTR's baked times; all trains ~22–27 s late by
  Albany = calibration). Line 1 down the line 87–156 s (predicted: per-siding acceleration). **MISS: Slauson/3
  (Line 2 back) 79–142 s where the replay said 120** — trains leave Albany/2 evenly and reach Slauson/3 28–70 s
  behind MTR's timetable, so something between the two holds them by varying amounts. The replay covers only the
  plan's own depots and only platform occupancy. NEXT for the simulator: every depot touching the plan's platforms,
  track between stations (blocks/signals), calibration of running times; find the Slauson/3 cause first.
- 2026-12-01 Service tab SEEN on a scratch client (`tools/previews/service_tab_line1|2.png`): renders with the real
  depots, applied state, timing point, headway, order. Not clicked (no mouse on the rig); the timing-point arrow glyph
  was missing in the font (now ↓/↑, not re-screenshotted). Scratch client needs -Xmx6G (3G ran out of memory);
  `#use` with a dashboard in hand first, then `#lines open Line 2` / `#lines tab 4`.


### Replay fix: hold rules + neighbouring depots (2026-12-01)

The Slauson/3 miss (79–142 s real, 120 s predicted) was the mod's OWN hold rule at Parsons/3 waiting for
Line 3 at Parsons/2: every held departure left with the Line 3 train (analytics timeline). Nothing to do with
track or the short turn.
- `ScheduleSim`: `Hold(watched, windowMillis, transferMillis)`, `Input.holds/maxHoldMillis`, `Visit.holdMillis`;
  HoldRuleEngine's choice replicated (soonest watched arrival inside the window, else one that landed inside the
  transfer time; leave transfer after it; deadlock cap). Holds look at future arrivals, so `run` does a pass
  without holds and then repeats with the previous pass's arrivals until they stop moving (max 4).
- `/scheduledump` writes `holdRules`, `maxHoldSeconds`, `gameMidnightMillis`; `ScheduleDump` puts slider depots on
  the real clock (their first departure = gameMidnight mod game day — checked against a siding's stored list).
- `ServicePlan.evaluate(plan, depots, holds, maxHold)` replays the plan's depots PLUS every depot that uses one of
  their platforms or a watched platform (as they run today); only the plan's own trains are judged
  (trips, drops, queueing, gaps). `Check.holds` = platform → {times, total ms, longest ms}: reported
  ("hold rule at Parsons/3: keeps 72 trains, 22 s on average, 35 s at most"), never a reason to refuse Apply.
- Service tab: pause mark over a station whose hold rule keeps the plan's trains; numbers in its hover tip.
- Result on the scratch server: Line 2 Slauson/3 predicted 84–134 s (measured 79–142); Line 1 turns out to pass
  four hold rules (Valley Lake/3+4, Morgan/3, West Town/1), which is its 87–156 s spread.
- Still off: real trains drift ~1 s per stop behind baked times (22–34 s by Albany/2) = calibration; the game
  clock's phase moves if game time is changed, so slider neighbours are "as of now".
- Tests: 3 hold cases in `tools/schedule_test/ScheduleSimTest.java` (ALL PASS); fixture with hold rules
  `tools/schedule_test/baker_dec2026_holds.json`.
