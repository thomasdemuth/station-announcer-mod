# Conductor expansion — plan (DRAFT, 2026-10-30)

Builds on the manual driving overhaul (`MANUAL_DRIVING_HANDOFF.md`, `MANUAL_DRIVING_PLAN.md` §6 =
answers already given, do not re-ask). Nothing here is built yet.

Thomas's brief: a guard key (not a driver key) sends the player to the conductor's spot (middle or
rear); NYCT window: pull the window down to lean out; door control by the conductor's position —
open both, close one part, then the other; driver ↔ conductor buzz; a CCTV camera near the
conductor at a station shows in the train's view; passengers who occasionally come and ask
questions (job-simulator, can be switched off); and "what else can make driving better".

## 1. What exists already (2026-10-05 build)

| Piece | State |
|---|---|
| Roles: driver key = DRIVER, guard key = GUARD, one each per train (`CrewService`) | built, guard never tested with 2 players |
| Buzzer B, both directions, codes counted on the receiver (`CrewService.buzz`) | built — **already does "buzz each other"**, untested |
| Guard owns the doors, ready-to-start interlocks (`CrewEngine`) | built, untested |
| Cab seat N — DRIVER only, front of the leading car (`CabSeat`) | verified by Thomas |
| Lean out Left Alt — camera out of the side window, looks along the train (`CabCamera`) | verified by Thomas |
| CCTV live feeds into framebuffers (`client/cctv/CctvFeeds`) | shipped 3.4.24 |
| Passenger crowd, client-only, boards through MTR doorways (`CabPassengers`) | verified |

## 2. MTR facts that shape it

- **Doors open per doorway, decided on each CLIENT** (`RenderVehicles`: a doorway opens when the
  vehicle's door value is up AND `RenderVehicleHelper.canOpenDoors` finds a platform beside it; that
  per-car `openDoorways` list feeds both the model's door animation and where riders can walk). So
  holding some cars' doors shut is a client-side filter on that list (MixinExtras wrap, car number from
  the lambda's locals) plus our own server state — MTR's single door value only drops when the last
  part closes. Re-javap 4.0.1 before coding (TSC master has drifted).
- A guard key also counts as MTR's `isDriver()` (known, §7 of the driving plan).
- Train models are arbitrary resource packs: we cannot animate a real window pane on every model.

## 3. Proposal

### 3.1 Conductor's spot (guard seat)
Guard key → seated at the conductor position: **middle of the train** (NYCT: the car whose centre is
nearest the train's middle, at its door-control panel by the cab end), or **rear cab**. Same
mechanism as the driver's `CabSeat` (MTR's own riding statics, no teleports), facing the platform
side at stops, N stands up. Per train type override (`cabSeatTrains`-style).

### 3.2 Window → lean → doors (the NYCT ritual)
1. Train stops: event line "Window". Lean key = pull the window down (slide + latch sound, a dark
   window-frame vignette at the screen edge), then the camera leans out as today.
2. Optional rule (setting): **point at the zebra board** — look at a `zebra_board_*` block within N
   seconds of stopping (raycast, NYCT berthing check). Done = doors unlock; no board in sight = the
   train is mis-berthed, doors stay locked until the driver moves up.
3. Door panel while leaned out (keys shown on the HUD): **Open** (both parts), **Close rear part**,
   **Close front part**, **Reopen**. Parts are split at the conductor's car. Closing a part is drawn
   on every client (those cars' doors shut, riders/crowd can't use them); when both parts are closed
   MTR's real door close runs. The guard HUD shows the two parts as lamps + "indication" once all
   doors are shut (NYCT car-side indication lights).
4. Buzz the driver (already there), window back up when the train moves (automatic).
OPTO driver: unchanged (one-step doors), but may lean out at the cab.

### 3.3 CCTV in the train's view
While stopped at a platform, cameras near the crew member's spot show as a small picture-in-picture
panel on the cab HUD (guard, and the driver when working alone). Source: the cameras shown by CCTV
monitors within ~16 blocks of the crew member (mirrors the real hanging monitors), else any camera
within ~24 blocks looking at the platform. Reuses `CctvFeeds` (adds the HUD as a feed requester, same
≤1 render per frame, 2–4 Hz). Hidden once moving.

### 3.4 Passenger questions (job-simulator mode, setting on/off + frequency)
At a stop, a crowd member walks to the conductor's window (or driver's cab when OPTO) with a speech
bubble; a small choice card appears (answer keys 1–3), timed by the dwell:
- "Does this train stop at X?" / "Is this the express?" / "Which stop for Y?" — answers built from
  the route's real stops; right = +points, wrong or ignored = a complaint on the report card.
- "Can you hold the door?" — a runner on the platform: hold the part open = they make it, costs
  seconds of lateness (the player decides).
- "Someone's holding the doors" — crowd member in a doorway; PA "stand clear" clears them.
- "I left my bag on the train" / "Is there an elevator here?" (uses `{access}` from the layout scans).
Feeds `CabScore` (new "Customer service" line) and the run history.

### 3.5 Other ideas (for Thomas to pick)
- **Conductor PA mic** — a phrase menu (Stand clear of the closing doors · This is a <line> to
  <dest>, next stop <next> · We are being held momentarily · Transfer is available to …) spoken by
  the existing TTS to the train's riders and the platform; tokens from `PaText`.
- **Solo conductor on automatic trains** — ride ANY automatic train with a guard key: the computer
  drives, it waits at each stop for you to close the doors and buzz. The best solo use of all this.
- **Computer conductor for solo drivers** — announcements + door closing done for you (optional).
- **Dispatcher radio** — messages from the web dispatch screen / tower to a crew ("hold at X",
  "proceed with caution"), shown on the HUD with an acknowledge key.
- **Shift / career mode** — sign on for a shift of several slots, totals, ranks, best runs.
- **Wet rail** — longer braking in rain/snow (MTR deceleration mixin), a reason to brake early.

## 4. Phasing
1. Guard seat + window/lean ritual + two-part doors + indication (core of the request).
2. CCTV picture-in-picture.
3. Passenger questions + score line.
4. Whatever Thomas picks from §3.5.
Two-player testing: second dev client (`--username Rig2`) on the rig — the guard role has never run.

## 5. Thomas's answers (2026-10-30) — do not re-ask
1. **Guard spot: the player picks on boarding** (middle car or rear cab, each time they sign on as guard).
2. **Door parts = REAR part, then FRONT part**, split at the conductor's car (NYCT), as seen leaning out.
3. **CCTV source: ONLY cameras shown by linked CCTV monitors** near the conductor's spot (you control it by
   placing monitors). No monitor nearby = no picture.
4. Extras chosen: **Conductor PA mic**, **Solo conductor on automatic trains**, **Zebra board pointing —
   only where applicable** (required only when a zebra board is in sight of the stop; no board = no check,
   never locks the doors). NOT chosen: dispatcher radio, shift/career mode (computer conductor for solo
   drivers and wet rail were not offered in the question — leave out).
5. Passenger questions: in scope (his own ask), with an on/off setting.

## 6. Build log (2026-10-30) — javac (whole tree) only; NOT booted, NOT in game, uncommitted

Everything below compiles with javac (session scratchpad `jc.sh`, no Gradle). Nothing has run.

**Guard seat + spot picker** (`cab/CabSeat`, new `cab/GuardSpotScreen`): a guard key boarding a train opens
"Where do you work this train?" (Middle car / Rear cab, 1/2, Esc keeps the last; "Ask every time" toggle →
`cabGuardSpotAsk`, choice remembered in `cabGuardSpot`). Seat = rear end of the middle car ((n−1)/2 from the
front) or of the last car, centred across; N stands up as for the driver.

**Window + doors** (server `CrewEngine` / `CrewState` / `CrewService`, client new `crew/ConductorClient`,
`cab/CabCamera`): the guard's first lean pulls the window down (iron-trapdoor sound, 6-tick pause, then the
head goes out; `ACT_WINDOW_DOWN`); it goes up by itself 2 s into a run above 15 km/h. Server rules (new
`crew.*` config): `doorsNeedWindow` (guard's door key refused with the window up), `twoPartDoors` (open = all;
1st close press = REAR part only — MTR's doors stay open, the server marks the cars; 2nd press = MTR's real
close), reopen key **Right arrow** (`ACT_REOPEN`). Split = the guard's riding car from MTR's riding list; rear =
cars behind it in the direction of travel; a rear-cab guard has one part. Closed parts go to every player
within 192 blocks (`crew_door_parts`, resent each second) and `RenderVehiclesDoorPartsMixin` (MTR 4.0.1
`lambda$render$14`, car = arg slot 6, `openDoorways` = local 28, at the first `getOscillation(I)`, require 0)
empties those cars' open doorways → drawn shut, nobody walks through; the passenger crowd skips them too.

**Zebra board pointing** (`ConductorClient`, `crew.zebraPointing`): 10 ticks after stopping at a platform the
guard's client scans ±12 blocks (±4 y) for a `ZebraBoardBlock`; none = no check. One = the doors stay shut until
the camera (leaned or not) looks at a board for 8 ticks → off-hand swing, click, "Pointed ✓".

**Solo conductor** (`crew.soloConductor`, `soloMaxWaitSeconds` 120): a guard alone on an AUTOMATIC train.
`VehicleMixin`'s openDoors redirect now also asks `CrewEngine.soloMayOpen` (MTR's own opening waits for the
guard's door key; we open/close through `VehicleExtraDataAccessor`), and startUp HEAD cancels while
`soloHoldsDeparture` (a door stop where the guard has not closed up + buzzed; backstop after 120 s, with a notice).

**HUD** (`CabHud`): guard panel gained a row of lamps — Window · Rear · Front (lit green = shut) · Zebra — and
"Computer driving" in solo mode; the event line walks the ritual: drop the window → point at the zebra board →
open → close rear → close front · reopen; solo counts as "both aboard" for the buzz lines.

**Helpers (forks)**: `cab/CabCctv` (linked monitors' cameras within 16 blocks, top-right, while stopped at a
platform; `cabCctv`, `#cab-cctv`), `crew/ConductorPa` + `ConductorPaScreen` + server `crew/CrewPa` (key **Y**,
phrase list, 1–9, own phrases in `config/station_announcer/conductor_phrases.json`, riders + 24 blocks around a
stopped train, 3 s limit), `cab/CabQuestions` + `CabQuestionScreen` (answer key **U** — moved off Y, which the PA
mic took; stop at X / train to X / next stop / elevator / hold the door; ±2/−1; guard report card via CabScore
"Customer service"; `cabQuestions` 0–3; `#cab-question`). `en_us.json` was rewritten through Python json by the
helpers (17 duplicate keys collapsed, last value kept).

**Wire changes (append-only):** STATUS gained a trailing `flags2` byte (old clients/servers tolerate it: the client
reads it only if present). New C2S `crew_conductor`, `crew_pa`; new S2C `crew_door_parts`.

**Not verified (all of it needs a boot + two players or a solo-conductor run):** mixin apply (`@Local` capture in
the render lambda), the picker opening on boarding, the guard seat position on real trains, rear-part doors drawn
shut, window/lean timing, zebra scan + pointing, solo conductor hold/release + timeout, every helper's UI.

## 7. Rig verification (2026-10-30 20:30–21:05) — two clients, screenshots

Scratch rig (no Gradle, never the shared rig): session scratchpad `rig/` — server.sh (port 25574, RCON 25584 /
`rigpass`, MTR web 8896, APFS clone of world_baker2), `client.sh <c1|c2> <name>` (Rig = driver, Rig2 = guard, each
with Thomas's resource packs, 6 GB), `stop.sh` (RCON save + stop), classes frozen in `rig/classes`. New dev hooks:
`#cab-look yaw pitch`, `#cab-slot n`, `#cab-cond` (crew/conductor state dump), `#cab-pa open|N`. Guard key for a
depot: `mtr:guard_key{depot_id:<id>L,expiry_time:<ms>L}`; a guard key cannot board an automatic train, so board with
a creative key and switch slots once riding.

VERIFIED on Line 1 - Driveable (Woodyville, Valley Lake) and an automatic Armory B train (Patagonia, Fey River):
- Mixins load (server + client), no errors from our code in two server runs.
- Guard role + seat at the middle car; picker "Where do you work this train?" renders (1/2, Esc keeps it).
- Door key with the window up → "Drop the window first"; lean drops the window (lamp, server flag); open.
- Close 1 = REAR part only: the rear cars' doors are drawn shut while MTR's stay open (compared against a reopen
  from the same lean — mixin works); reopen (Right arrow) clears it; close 2 = MTR's real close + indication.
- Driver held at N with "Wait for the guard's buzz" until the guard buzzed; then "Guard •" + ready lamp.
- Zebra board on the platform: "Point at the zebra board first", looking at it → "Pointed ✓", lamp green, doors open.
- Window goes back up by itself once under way.
- CCTV: a hanging CRT linked to a platform camera → live B&W feed top-right on the guard's HUD at the stop.
- PA mic: "This is a 1 train to Deep Canyon. The next stop is Valley Lake." arrived as `[PA] …` on the driver's client.
- Passenger question: a crowd member walked to the guard's window, card "What's the next stop? [U] Answer · 10s";
  left unanswered → −1, "Ignored a passenger's question" on the guard's report card.
- SOLO CONDUCTOR on an automatic train: doors stayed shut on arrival until the guard opened them; the train held
  past its departure ("Dep +0s", "Computer driving") with doors open; rear → front → buzz → it left at once.

FIXED from the run: the picker re-opened every time the key left the hand (now once per train); a departed guard's
window/berth state stuck to the train (cleared when the guard leaves or changes); the guard's report card showed
driver lines (now Left behind + Customer service only); the client did not resend its window state after re-taking
the role. javac green; the report fix seen in game, the other three not re-run.

NOT verified: the answer screen (no passenger at the next stops), PA heard by platform players, the 120 s solo
timeout, two-part doors seen from the platform by a third player. Known: the `[PA]` chat line draws over the guard
panel (chat, by design of the announce pipeline); a lean held by `#cab-key` ends when another `#cab-key` starts (dev
hook limitation only). A stopped manual train with nobody acting blocks the automatic trains behind it (MTR, expected).

## 8. Release 3.4.26 (2026-10-30)

Built from a `cp -c` clone of the whole working tree in the session scratchpad (`./gradlew build --offline`,
so the shared build/ was never rebuilt; it also carries every other session's uncommitted work as it stood).
3.4.25 already existed from another session, so this is 3.4.26. Jar copied to build/libs + releases/,
`tools/deploy_jar.sh` deployed it to both play profiles. Not yet played in the real game; nothing committed.

## 9. Conductor mode: computer drives a manual train, the guard conducts (2026-10-30)

Thomas: "the drivable train should be able to be driven automatically but conductored manually. With the guard
key I should be able to select a run and then click 'conductor mode'."

- **Cab menu (K) → Service** for a GUARD (no driver role) lists the same runs a driver sees; each row's button is
  **Conductor mode** (claims the run; the row then reads "Computer leaves the yard HH:MM:SS"). With a driver on the
  train the guard only sees the list ("Your driver picks the run"). Server: `CrewService.claimSlot` — a guard's
  claim is a conductor claim (`SlotEngine.Claim.conductor`), refused with MSG_CONDUCTOR_HAS_DRIVER when a driver holds
  the role; list/claim/release now accept the guard (`onSidingSimulator`). Slot list gained a per-option `conductor`
  boolean.
- **Yard start**: `VehicleCrewMixin` TAIL of `simulateInDepot` → `SlotEngine.conductorYardStart`: at the run's manual
  yard time, with its guard aboard and no driver, `vehicle.startUp(-1, manualYard)` (the call MTR makes for a
  driver's start). Ignored while the sim clock runs > 5 s ahead of the wall (Instant Deploy replay).
- **Automatic driving**: HEAD of `Vehicle.isCurrentlyManual()` returns false (`SlotEngine.computerDrives`) for a
  conductor run while it is live and no driver is aboard — MTR counts a guard key as a driver's, which would keep the
  train manual and standing. `SlotEngine.COMPUTER` (vehicle → claim), dropped in `end()` / when the claim is no
  longer live.
- **Doors/departure**: `CrewEngine.updateSolo` counts a conductor run as solo conductor (independent of
  `crew.soloConductor`), so the existing rules apply: doors shut on arrival until the guard opens, departure held
  until close + buzz (backstop `soloMaxWaitSeconds`).
- RIG-VERIFIED (scratch rig, Line 1 - Driveable, guard Rig2 alone, screenshots 22:50–23:28): guard run list with
  Conductor mode buttons; claim → "Computer leaves the yard"; left the yard by itself at 0 s; "Computer driving" at
  92 km/h; at Woodyville doors stayed shut, train held past its time; window → zebra point → open → rear → front →
  buzz → left at once. A run with the guard gone (stepped off) ran all 38 stops on automatic and went back into the
  siding (claim ended).
- Seen: that driverless run lost ~3.5 s per stop (136 s by the end) because the manual siding's train is slower than
  the automatic siding's (its first leg is 2.1 s longer); boards measure against the automatic train's timetable.
  Same for a driver's run after the manual→automatic timeout. Not a conductor-mode bug.
- NOT verified: Give back of a conductor claim, a driver boarding a conductor run mid-way (should take over), the
  shortened menu wording (lang only). Shipped in RELEASE 3.4.28 (built from a scratchpad clone of the whole tree, also carries the 3.4.27 OverlayBuffers fix), deployed to both profiles 2026-10-31; not played in the real game yet.

## 10. Lean looks both ways (2026-10-31) — in RELEASE 3.4.29 (built from a scratchpad clone of the whole tree), DEPLOYED to both profiles 2026-10-31, not seen in game

Thomas: leaning out of the window, he should be able to look both up and down the train. The lean used to fix one
look direction (toward the far end) and let the mouse turn only ±45° from it. `CabCamera.cameraYaw` now measures
the view from straight out of the window: it starts at the edge toward the far end (same view as before) and the
mouse swings it across to the other edge, ±82° (`lookLimit()`, just short of along the car side). Pushing past an
edge moves the reference with the mouse (`startRelYaw`), so turning back responds at once instead of unwinding.
Applies to drivers leaning out too.
