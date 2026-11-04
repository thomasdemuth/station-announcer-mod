# ARCH BRIDGE CREATOR (2026-10-30)

Thomas sketched a braced twin-rib **half-through** arch carrying his double track over a river,
on a line that is curved and sloped, and asked for a tool that builds it.

## Thomas's answers (do not re-ask)

| Question | Answer |
|---|---|
| On a curve | Ribs **follow the curve** — a fixed distance either side of the tracks, hangers vertical |
| Feet | Each foot drops to **real ground at its end** (feet can be at different heights) |
| Types | All three: **half-through** (his sketch), **through / tied**, **deck** |
| Where | Its **own item** ("Arch Bridge Creator"); the deck itself comes from the Bridge Creator |
| Tracks | "It should make this bridge for both tracks" — the arch straddles every parallel track |

## How it works

- **Item** `station_announcer:arch_bridge_creator` (Operations tab, `mtr/ItemArchBridgeCreator`).
  Click two rail nodes = PICK the span (feet at the two nodes, minus Trim first / second node).
  Sneak-click a block = use it for the part selected in the panel. Right-click air = panel.
- **Pick** (`mtr/ArchService.pickRail`): the clicked rail as a path from the FIRST node clicked
  (the sweeper's `railPath`), plus in Auto every parallel track (`BridgeBuilder.detectCompanions`,
  the bridge creator's rule); `lateralRange` = each companion's median sideways offset, giving
  `trackMin..trackMax` (+ = right of travel). Sent to the client (`arch_pick` S2C).
- **Engine** `mtr/ArchBuilder` (runs on server AND client against `EarthworksBuilder.View`, so the
  ghost is the build):
  - world → arch mapping via `SweepGeometry.columns` (gap-free on curves: the outer rib stretches);
  - ribs at `trackMin − sideGap` / `trackMax + sideGap`, `width` thick;
  - lower chord = rampant parabola `p(t) = yA(1−t) + yB·t + 4b·t(1−t)` through both feet and the
    crown at mid-span (crown = rail + rise for through/half-through, deck girder − 1 − rise for deck);
    upper chord `depth − 1` above; Braced (Warren lacing, optional verticals) / Solid / Single;
  - feet: half-through + deck = the lower of the two ribs' ground at that end (scan skips water,
    leaves, logs), capped 2 below the rail; through = deck girder level;
  - panel points (span / panel, rounded, stretched to fit): hangers (innermost rib column) from the
    lower chord to the deck girder where the arch is above the deck; posts from the upper chord to
    the girder where it is below; struts / X bracing over the tracks only where the lower chord
    clears the rail by `clearance`;
  - deck: none / girders under each rib / full floor between; footings fill down to ground under
    each foot (piers into a riverbed);
  - safety: only replaceable cells (air, water, plants, snow) are written; nothing ever goes in
    the train envelope (tracks ± 1.5 sideways, rail .. rail + clearance).
- **Build** = the shared sliced applier (`EarthworksService.submit`, undo slot `arch`, fences/walls
  re-shaped after).
- **Client**: `ArchClient` (packet, hooks), `ArchPreview` (pick + plan), `ArchGhostRenderer`
  (see-through ghost + cyan track line), `ArchScreen` (side panel; with no pick, a test valley on a
  curved rising double track). Presets in `ArchSpec.PRESETS`. Icon: `tools/gen_arch_icon.py`.
- **Command** `/archbridge pick <a> <b> | line <a> <b> [spacing] | build | set <key> <value> |
  preset "<name>" | undo` (op, holding the tool). Dev hooks `#arch-editor`, `#arch-set k v`,
  `#arch-build`, `#arch-close`.

## Status (2026-10-30)

Built; whole tree javac-clean; scratch rig (APFS clone of world_baker2) verified with screenshots on the curved
3-track river line `-2460 74 2028 → -2321 74 1892` (trims 45 / 55 for a 117-block span): half-through (crown +26),
through (+20) and the concrete deck preset all built, ghost matched, undo restored the crossing. Shipped in release 3.4.25,
deployed to both profiles 2026-10-30, uncommitted. Not exercised: real node clicks, sneak-click material picks, mouse clicks in the panel.

Ideas not built: a portal frame at the first
braced panel, per-rib feet heights, skew (feet across the valley at an angle), using several rail
segments as one span (today a span is one rail between two nodes; use the trims to move the feet).
