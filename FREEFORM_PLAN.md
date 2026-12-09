# Free-form building plan (started 2026-12-07)

Goal (Thomas): beautiful stations made easier — more shapes, things placed how he wants, several things
sharing a cell — WITHOUT more block states or per-frame renderers. Keep the scope small; tools simple;
everything easy to revert / change / edit.

## Decisions
- **Indium is OK in both play packs** (Thomas, 2026-12-07). Sodium 0.5.8+mc1.20.4 is in both; Indium
  1.0.31+mc1.20.4 is the matching build (Modrinth; it depends on exactly Sodium 0.5.8). INSTALLED in both packs 2026-12-07
  (sha512 checked against Modrinth); not launched yet. `fabric.mod.json` recommends it and
  the client warns in chat when Sodium is present without it.
- Shape/offset data is baked into the chunk mesh through the Fabric renderer API (`emitBlockQuads`), never
  block states, never a BER.
- "Several blocks in one cell" is solved by SLIDING, not by a container block: the turnstile/bench/PIDS stays
  its own block in its own cell and slides into the empty part of the neighbour's cell (slab floor, half
  wall, half ceiling). A real multi-part container would have to re-host every block's logic — too big.

## Phases (each one small and shippable)
1. **Snug (built, javac only)** — `block/Snug` + `client/render/SnugModel`. A registered block slides onto
   what carries it; the offset is derived from the neighbour's collision shape (nothing stored, removing the
   slab undoes it). Shape, mesh and seat all ask `Snug.offset`. Blocks need `dynamicBounds()`. A snug block
   never settles onto another snug block (recursion). Only the BENCH is registered (floor + back).
   Next blocks, in order: trash can / floor props, turnstiles + gates (multi-cell: all cells must move
   together), wall signs, PIDS + anything drawn by a BER (the renderer must add the same offset), fare machine
   (two cells high: the upper half must follow the lower).
2. **Nudge (built 2026-12-08: scratch server + scratch-client screenshots; tool clicks never tried)** —
   "any block placed anywhere" (Thomas). `block/Nudge` (offset lookup), `block/Nudges` (saved store
   `data/station_announcer_nudges.dat` per world, sync packets `nudge_sync` / `nudge_set`, tool + command),
   `item/NudgeToolItem` (`nudge_tool`, OPERATIONS, creative/op): right-click a face = push 1 px away, sneak =
   pull, left-click = back on the grid; `/nudge <pos> [<x> <y> <z>]` (level 2, exact pixels, ±16).
   - The block stays ONE normal block in its cell: no states, no block entity. Offsets live in one immutable
     `Long2LongMap` per world (pos → pixels + the block's raw id), replaced on change; server worlds hold it in a
     mixin field (`WorldNudgeMixin`), clients in `Nudge.CLIENT` (`client/render/NudgeClient`).
   - Three readers: shapes (`AbstractBlockStateNudgeMixin`, `@ModifyReturnValue` on outline + collision — runs for
     EVERY shape query, so it is a field read + one hash lookup), chunk mesh (`SnugModel` now wraps every eligible
     block of ours), block entity renderers (`BlockEntityRenderDispatcherNudgeMixin` translates the matrix).
   - Eligible = our namespace and not a full opaque cube (`Nudge.eligible`); vanilla / MTR blocks are NOT movable
     (wrapping every model in the game would slow chunk meshing).
   - A default collision shape IS the already-shifted outline shape → `Nudge.shift` remembers the shapes it made
     (`PRODUCTS`) so nothing moves twice (found by the first server test: 4 px moved 8).
   - An offset names its block: another block at that position is not moved; breaking by hand forgets it.
   - Verified (scratch server 25574/25584, fresh flat world; entities stop ticking after 300 idle ticks without a
     player → `forceload`): armour stands rest at seat + 4 px on a nudged bench (also after a restart), on a nudged
     trash can (cached shape), unshifted after reset and after the block was replaced; bench on a slab rests 8 px
     lower (Snug). Client (dev, Indigo): `tools/previews/nudge_and_snug_bench.png`, `nudge_signal_ber.png`.
   - NOT verified: the tool's clicks, the outline box of a moved block, Sodium + Indium + Iris (the real packs),
     meshing cost of the wrapper, multi-cell blocks (each cell is nudged on its own — turnstiles, doors, fare
     machine need a "move the whole thing" rule), rotation (not built).
2b. **Fare line + multi-cell (built 2026-12-08: whole-tree javac + scratch server + scratch-client screenshots)** —
   Thomas: "turnstiles and multi-cell blocks next".
   - **Snug stacks:** a floor-standing snug block on top of another one drops as far as the one below
     (`Snug.drop`, up to 16 high), so upper halves and stacked wall panels follow. Registered as floor-standing
     (loop in `StationAnnouncer.onInitialize`): every `GateSection` (dividing walls, employee / emergency doors),
     `TurnstileBaseBlock` (turnstile, exit, cap), `TurnstileHeetBlock`, the trash can; the fare machine is floor + back.
   - **One place moves shapes:** `block/Placement.shift` (snug + nudge together, from the mixin). Blocks no longer
     call Snug themselves and need no `dynamicBounds()`; a per-state flag in the mixin keeps ordinary blocks at two
     field reads.
   - **`exceedsCube`:** vanilla skips blocks in the cells AROUND an entity unless the state says its shape can stick
     out of its cell. The mixin answers true for every movable block (an armour stand fell through a fare machine
     nudged 6 px up before this).
   - **Whole things move as one:** `block/Cells` — `half` lower/upper = two cells, the 2×2 HEET registers
     `TurnstileHeetBlock.cells`. The tool, `/nudge`, reset and break apply to every cell (each cell stores the offset).
   - Verified: stands rest at the right height on a fare machine standing on a slab (both halves −8 px) and on one
     nudged +6 px; saved file holds 2 / 2 / 4 cells for turnstile / fare machine / HEET. Client:
     `tools/previews/snug_fare_line_on_slab_floor.png` (+`_back`); a nudged turnstile, HEET and fare machine were
     seen moving in one piece (rotor / tripod BER included) in a screenshot that was not kept.
   - NOT verified: walking through a turnstile / HEET / door that sits on a slab or is nudged (fare crossing logic
     reads the rider against the CELL, not the moved shape), tool clicks, real packs. Not grouped: RailroadPids,
     departure boards, service posters, ESI windscreen signs (other multi-part layouts — each cell nudges alone).
3. **Shapes** — one free-form block (boxes/wedges on a 1/16 grid, palette material, 1 block state) and the
   profile extruder (draw a cross-section, sweep it along a line / curve / track). Covers "pixelated angle
   walls". Not designed yet.

## Not verified
Phase 1 shipped in 3.4.38; seen in a scratch dev client (bench on a slab), never with Sodium + Indium.
