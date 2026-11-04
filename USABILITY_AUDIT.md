# Usability audit — 2026-10-27 (3.4.17)

Lens: a fresh player who installs the mod from Modrinth, knows MTR a little, and has never
seen this mod or its dev log. This is a read-only audit; nothing was changed. Each finding
gives the file:line evidence. Items marked ✔ were re-checked in the code by hand.

Severity: **High** = the player gets stuck or thinks the mod is broken · **Med** = confusing
or slow · **Low** = polish.

---

## The five themes

1. **Hidden controls.** About 280 items, but only 9 item classes have a tooltip and no block
   has one. Brush-only editing, click-zone placement, sneak modes and right-click-air actions
   are explained nowhere a player looks.
2. **Inconsistent rules.** Some blocks open with a bare hand and others only with the MTR
   brush. Esc saves on some screens and discards on others. Some tools have undo and others
   don't. The client shows edit screens the server then rejects.
3. **Silent failure.** Failed placement, rejected edits (permission), TTS with no voice
   engine, an unreachable web-map port, and "Save failed — see the log" all give no reason
   in game.
4. **Too many look-alike items.** 15 floors, 7 fixed-size railing/viaduct creators beside the
   Bridge Creator, our "Bridge Creator" sharing a name with MTR's five, duplicate lang names,
   and "El"/"ESI"/"HEET" jargon.
5. **The README is a version history, not a manual.** About half the current features are
   missing (earthworks, sweep, track editor, atmosphere, material blocks, ramp rails, gap
   fillers, exit markers, Map+, platform/route screens, line folders, dashboard rail), and
   several sections are stale.

---

## Top 12 fixes (most player pain for the least work)

| # | Sev | Fix | Evidence |
|---|---|---|---|
| 1 | High ✔ | **Curved Platform Creator: a missed node click UNDOES your last build.** Any click on a non-node block falls through to "use in air", which is undo. Move undo to sneak-air or a screen, or claim all block clicks client-side. | `mtr/ItemCurvedPlatformCreator.java:40-55`, `mtr/MtrPillars.java:57-63` |
| 2 | High ✔ | **Edits silently dropped for non-ops.** The client shows the platform/route/folder/style/hold screens whenever MTR's game-mode check passes; the server needs op 2 and returns with no message. Send a "can edit" flag to grey them out, or at least reply "No permission". | `mtraddon/AddonServerConfig.java:25`, `mtraddon/AddonNetworking.java:128-130`, `LineFolders.java:205`, `LineStyles.java:282` |
| 3 | High | **Brush-only blocks give no hint.** Empty-hand click on PIDS, railroad boards, holding lights, stop markers, tile tablet, zebra boards, gap fillers or el signs does nothing. Add an action-bar hint, "Hold MTR's Brush to edit", plus a tooltip line. (Or open them all bare-handed; see decision A.) | `mtr/StopMarkerBlock.java:220`, `mtr/TileTabletBlock.java:66`, `mtr/GapFillerBlock.java:166`, `mtr/RailroadPidsBlock.java:128`, `block/ZebraBoardBlock.java:113` |
| 4 | High ✔ | **One Esc rule.** Esc saves on the platform, route and sweep screens. It discards on the sign, poster, PA, line folders, line style, bridge, earthworks, cab settings, exit marker and disruption screens, with no prompt and no undo. | `PlatformSettingsScreen.java:1096`, `SignEditScreen.java:1236`, `PaSourceScreen.java:1183`, `BridgeCreatorScreen.java:1100` |
| 5 | High ✔ | **The H/K/J keys act off-train.** H (a common voice-chat key) opens the driving-HUD settings anywhere. Act only while driving, and consider leaving H unbound. | `client/mtraddon/DrivingHud.java:143-169`, `cab/CabHud.java:124-128,197-209` |
| 6 | High | **No undo on the Pillar / Railing / Viaduct / El Structure creators.** Route them through the existing EarthworksService/BridgeService undo. | only Bridge/Earthworks/Sweep/Curved have undo |
| 7 | High | **TTS failure is silent.** Show one chat line on the first failure, and add a "Test voice" button to the settings screen. | `client/tts/SystemTtsBackend.java:66-70`, `NarratorBackend.java:45-49` |
| 8 | High | **Placement that fails silently.** Edge-run walls/railings and stair side courses use click zones and return FAIL with no message. Add a tooltip and an action-bar reason. | `item/EdgeRunItem.java:28-60`, `item/ElStairSideItem.java:37-60` |
| 9 | Med ✔ | **The emergency exit door fines creative players $500** and sets off the alarm on the builder. Exempt creative mode. | `mtr/EmergencyExitDoorBlock.java:207,229-231` |
| 10 | Med | **"Click two rail nodes" is missing** from the Pillar/Railing/Viaduct/El tooltips, and these tooltips show MTR's "Width: 0". Add a shared gesture line, skip MTR's width line, and send "First node set — click the second" after click 1. | lang:69,97-99, `ItemPillarCreator:110`, `ItemRailingCreator:82`, `ItemViaductCreator:100` |
| 11 | Med | **Line folders hide routes.** Auto-folders start collapsed, open only via MTR's "draw area" icon, and still show dead Find/Delete icons. Start them expanded or toggle on row click, and hide the dead icons. | `ClientLineFolders.java:284,311-319`, `DashboardScreenFoldersMixin.java:49-68` |
| 12 | Med | **Map+ is undiscoverable for riders.** Add `/map`, which prints a clickable link, and put the link in `/navpair` output. Ping the port before opening and explain when it's firewalled. | `DashboardRail.java:89-97`, `NavCommand.java:300-306`, `ClientDispatchInfo.java:39-51` |

---

## By area (everything else)

### Building blocks
- **Med:** the Platform Edge's tactile side follows look direction, so placing it while walking along the platform puts the strip on the wrong side. `/fill` always uses the default. (`PlatformEdgeBlock.java:87-94`) Infer it from the open/rail neighbour.
- **Med:** turnstiles, HEET and the exit door take paid/unpaid from look direction with no tooltip. (`TurnstileBaseBlock.java:62`, `EmergencyExitDoorBlock.java:118`)
- **Med:** construction props cycle on an empty-hand right-click with no hint and no name shown. (`atmosphere/ConstructionProps.java:51-60`)
- **Med:** material retexture defaults to "whole connected run" (up to 1024 blocks, diagonals included) with no undo. (`MaterialPickerScreen.java:58`)
- **Med:** the 64-slot material palette per world is never freed, and each grain direction costs a slot. Show "N/64 used". (`MaterialPalette.java:56`)
- **Med:** the "El …" names hide parts that are useful underground (platform edge, walls, mezzanine). ESI and HEET are never spelled out.
- **Low:** duplicate names: "Platform Edge (Tactile Strip)" ×2 (lang:703/767), "El Canopy Post" ×2 (688/769), "El Plate Girder (v2)" (784). Hidden v1 items still show in JEI/EMI. "Subway Stair Stringer" vs the README's "Stair Divider".
- **Low:** the Decoration tab order is scattered (zebra boards split up, globe poles last). (`ModContent.java:586-639`)
- **Low:** the gate hinge side comes from the click half (undocumented). The Weathering Tool's sneak-click weathers the whole station (consider a confirm).

### Creator tools
- **Med:** missing a node with Pillar, El, Bridge, Earthworks or Sweeper opens the settings screen (the same fall-through as #1).
- **Med:** the Bridge/Earthworks material "Pick" slot is chosen in the screen, and the screen closes before its own hint shows. (`BridgeCreatorScreen.java:891-895`)
- **Med:** Earthworks and Sweep share one undo slot, so Undo in the Embankment screen can undo a sweep. The messages also say "bridge". (`EarthworksService.java:68,222-231,344,349`)
- **Med:** the Bridge and Earthworks previews use generic straight track and build on the second click. The Sweeper's pick → ghost → Build flow is better.
- **Med:** after the Sweeper's Look/Esc, nothing says how to get the panel back. Add an action-bar hint while the ghost is up.
- **Med:** overlap: Bridge Creator + Pillar + Railing 3/5/7/9 + Viaduct 3/5/7 + El Structure + MTR's own 5 "Bridge Creator" items, and ours has the identical name.
- **Med:** the Track editor replaces MTR's rail modifier with no opt-out and no "Open MTR's screen" button.
- **Low:** the Pillar/El settings screen is vanilla widgets with no gesture hint. The Template Wand's air-click reopens Save instead of starting a new box. Undo is one level and is lost on restart (undocumented).

### PA, PIDS, signs
- **Med:** the MTA sign and named column editors open whatever you hold, so you can't place a block against them without sneaking. (`MtaSignBlock.onUse`, `StationColumnBlock.onUse`)
- **Med:** the Speaker Link tooltip says it links "any PIDS", but only the NYC PIDS link; others silently do nothing. (`SpeakerLinkItem.java:82-92`, lang:185, README:568)
- **Med:** a linked Control Box silently overrides the PIDS "Happening now" field. Grey it out with "Linked to box at x y z". (`NycPidsScreen.java:115`)
- **Med:** the Speaker Link's sneak-click means 4 different things depending on the target (unlink, area corner, cancel).
- **Med:** volume barely matters on the default narrator engine. Hint under the slider.
- **Med:** "NO NEARBY PLATFORM" doesn't say "brush to pick", and the hidden auto radius is 5 blocks. (`DepartureBoardData.java:51`)
- **Med:** two "next station" systems sit on adjacent Route tabs (Announce template vs Train PA) with different token names (`{interchanges}` vs `{transfer}`). Riders can hear it twice.
- **Med:** no undo in the sign or poster editors. Delete tile/row acts immediately.
- **Low:** token buttons vanish at small GUI sizes (`PaSourceScreen.java:505-509`). `{access}` says "needs a layout scan" without saying where. The sign editor's shortcuts (Alt-drag, arrows, Ctrl+C/V) are invisible. The faint hint text is ~2.9:1 contrast (`FlatUi.TEXT_FAINT`). The mini-PIDS bare-hand screen duplicates the brush screen.

### MTR dashboard add-ons + web
- **Med:** the cab keys B/G/V/N/J clash with common mods (Simple Voice Chat V/G/N/H, Xaero B, JourneyMap J; unverified). List them on first cab use, or ship them unbound.
- **Med:** MTR's own Map/Resource Pack/Options buttons are folded into the icon-only rail. Veterans can't find "Options".
- **Med:** Navigation settings are only reachable through the permission-gated rail, so adventure-mode riders can't turn off the nav HUD/sounds.
- **Med:** "Save failed — see the log" (`RouteSettingsScreen.java:1251`, `PlatformSettingsScreen.java:1128`, `LineFolderScreen.java:1115`). Show the reason.
- **Med (decision):** crew realism is on by default: start-up ritual, incidents, 45 s vigilance, and the cab HUD replacing MTR's overlay. (`AddonServerConfig.java:78-105`)
- **Low:** the "MTR screen" button gives no hint that the swap can be switched off for good. Offline map copies save silently every 10 min. The `dispatch.autoScan` comment still warns about chunk generation (fixed long ago).

### Cross-cutting
- The settings keybind is unbound, so without Mod Menu the settings screen is only on the dashboard rail. Add `/stationannouncer settings` or a button in the PA editor.
- README: rewrite as a manual (one "how to use" box per family, listing its clicks). Stale bits: the single "Baker City" tab (:45,:73,:581), the "Redstone" tab (:696), the NYC PIDS opening MTR's screen (:60-64), "Tools… → Interlining…" (:295), "ten" pillar variants (:552), and the token table (:724-735).

---

## Thomas's answers (2026-10-27) — do not re-ask

- **A. Brush everywhere + hints.** Brush stays the edit tool; every brush-only block gets a
  tooltip line and an empty-hand action-bar hint ("Hold MTR's Brush to edit").
- **B. Esc asks before discarding** by default, with a "don't ask again" choice in the prompt
  that is also a switch in the settings screen.
- **C. Permission follows MTR's rule** (creative/survival can edit, like MTR's dashboard);
  server owners can still raise `editPermissionLevel` in the config.
- **First batch:** the top-12 bug-like fixes, tooltips + action-bar hints, names + tab cleanup.
  README rewrite NOT in this batch.

## Fix batch 1 — built 2026-10-27 (javac whole tree green; NOT built with Gradle, NOT seen in game, uncommitted)

- **Creator clicks:** every block click with a node creator is claimed client-side, so a missed node never
  falls through to "use in the air" (settings / undo). After the first node: "First node set — now click
  the other node". Curved creator undo needs a second air-click within 3 s. (`MtrPillars.claimNodeClick`)
- **Creator undo:** Pillar / Railing / Viaduct / El Structure record their changes (`mtr/CreatorUndo`);
  sneak-right-click the air = undo. Their tooltips say "Click two connected rail nodes" and lose MTR's
  "Width: 0". Earthworks and Sweeper have separate undo slots (`EarthworksService.SLOT_*`), no more
  "bridge" wording.
- **Permission:** `AddonServerConfig.editPermission` = "mtr" (default: creative/survival, like MTR's
  dashboard) | "op" (op `editPermissionLevel`); every GUI packet handler uses `canEdit(player)`.
  Commands still need op. Existing config files have no key → get "mtr".
- **Esc rule:** `client/gui/EscGuard` — Save / Discard / Keep editing over the editor, "don't ask again"
  writes `ClientConfig.escapeAction` (ask|save|discard; settings screen "Esc in editors"). Wired into
  sign, poster, disruption, PA source, speaker, route train PA, platform, route, line folders, line style,
  interline, bridge, earthworks, exit marker, place marker, cab settings; the track editor honours the
  setting. Platform/route screens no longer save on Esc when nothing changed (route used to send an MTR
  update every time).
- **Keys:** H (driving-HUD settings) is unbound by default and, like K/J, only acts while riding a train.
- **Exit door** no longer fines creative players.
- **TTS failure** → one chat line per session naming the fix. Speaker Link explains displays/announcers
  it can't link. Empty PIDS / departure boards say "USE MTR BRUSH". Save failures show the reason.
- **Line folders** start expanded. `/stationannouncer` opens settings, `/mapplus` prints a clickable Map+ link.
- **Hints:** `client/HintTooltips` — any item with lang `hint.station_announcer.<id>` gets those tooltip
  lines; blocks in `#station_announcer:brush_edited` say "Hold MTR's Brush…" on an empty-hand click.
  Edge-run walls and stair sides say why a placement failed; construction props name their new variant.
- **Names/tabs:** our "Bridge Creator" → "Bridge Designer" (MTR has five "Bridge Creator"s); fixed-size
  railing/viaduct creators hidden like the legacy pillars (still registered); duplicate/hidden v1 names
  get "(Legacy)"; "El Plate Girder (v2)" → "El Plate Girder"; Decoration tab sorted by family
  (`ModContent.decorationFamily`).

## Decisions for Thomas (open: D–J)

- **A. Brush vs bare hand:** open every editable block bare-handed (keeping the brush only where a bare hand already does something, such as doors and benches), or keep brush-only everywhere plus hints?
- **B. Esc:** save (MTR's way) or discard with a "Discard changes?" prompt? It should be one rule for all FlatUi screens.
- **C. Permission gate:** MTR's game-mode check or op 2? Today the client uses one and the server the other.
- **D. Legacy tools:** hide the 7 fixed-size railing/viaduct creators (like the legacy pillars) and rename ours to e.g. "Bridge Designer"?
- **E. Defaults:** crew realism, replaced MTR screens, the track editor and the web dispatch (which streams every player's position with no login): which should be opt-in for a fresh install?
- **F. Keys:** ship the cab keys unbound, or keep them with an on-screen list?
- **G. Floors:** 15 floor items, or one item per finish with the slab width cycled? Should the concrete joint grid be shiftable?
- **H. Undo:** one undo per tool, or a shared multi-level history that survives a restart?
- **I. First-use hints:** an action-bar hint the first time each tool or block family is held ("Click two rail nodes · right-click air: settings")?
- **J. Next-station systems:** merge the route Announce template and Train PA rows into one system with one token set?
