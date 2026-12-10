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
2c. **Nudge for EVERY block (built 2026-12-08 late: whole-tree javac + scratch server + one scratch-client screenshot)** —
   Thomas: "this feature is for every block though, not just ours".
   - `Nudge.eligible` = any block of any mod except air, fluids and full opaque cubes. `SnugModel` now wraps every such
     model in the game (fast path: not snug + no nudges in the world → straight to the wrapped model).
   - `exceedsCube` stays cheap: true for Snug blocks and ours; for other blocks only once a block of that kind HAS been
     nudged (`Nudge.mark` sets a flag on its states wherever a map is published, never unset).
   - Verified: lantern, fence, door (2 cells), iron bars, slab, stairs, chest, `mtr:ticket_machine` nudged by `/nudge`;
     stands rest on the raised slab (-59.0) and stairs (-58.5); stone refused. `tools/previews/nudge_vanilla_blocks.png`.
   - Neighbours no longer hide their face against a nudged block (a raised slab left a hole in the floor):
     `mixin/BlockCullNudgeMixin` (vanilla `Block.shouldDrawSide`, answered before its per-state-pair cache) — seen
     fixed in the scratch client; `mixin/SodiumOcclusionNudgeMixin` (@Pseudo, Sodium 0.5 `BlockOcclusionCache.shouldDrawSide`,
     signature checked with javap on his 0.5.8 jar) — NEVER RUN, the dev client has no Sodium.
   - Not grouped: beds, MTR multi-cell blocks.
   - NOT measured: client load time / meshing cost of wrapping every model in the real packs (Sodium + Indium + Iris).
     Thomas's "so laggy" was the scratch dev client window on his loaded Mac, not his game.
   - **3.4.43 (another session, 22:21, deployed + committed 620856b) was built from the tree mid-way: it contains the
     every-block wrapper WITHOUT the culling fix.**
   - **3.4.44 (another session, 22:39, deployed to both packs, cmp-verified) has every-block Nudge + the culling fix**
     (both mixins and the refmap entry are in the jar). Thomas has not played it yet.
3. **Shape Block (built 2026-12-09: whole-tree javac + scratch server + scratch-client screenshots; RELEASE 3.4.45 built 2026-12-09 16:09 (scratchpad APFS clone of the whole tree), DEPLOYED to both profiles; no click tried by hand)** —
   Thomas: "keep working- shapes next. make sure performance is not affected or at least improved".
   - `shape_block` (`block/shape/*`, Decoration tab): a painted 16×16 cross-section pushed through the cell along
     X / Y / Z, trimmed with Starts / Ends (pixels), in ANY block's texture. `ShapeData` (immutable: 4 longs + axis +
     from/to + material block) lives in `ShapeBlockEntity` (NBT `Bits/Axis/From/To/Material`).
   - Cost by design: ONE block state, no block entity renderer, no ticker. The chunk mesh reads the data through the
     render attachment (`client/shape/FreeShapeModel`, `emitBlockQuads` → needs Indium beside Sodium; without it the
     block is invisible). Section → rectangles (greedy) for the two ends, merged edge runs for the sides; mesh and
     VoxelShape cached per geometry (shared by every block with that section). Faces: Half/Quarter/Post 6, L 10,
     Arc 42, Round 54, Wedge 66, Diagonal 88 (editor shows the count, amber above 96). End faces between two
     neighbouring blocks with the same section are not drawn (a run costs its sides only: Diagonal 88 → 56).
   - Use: place (takes the texture of the solid block it is placed against) → MTR brush opens `client/shape/ShapeScreen`
     (paint by click/drag, Runs, Starts/Ends, Clear/Fill/Invert/Mirror/Upside down/Rotate, presets Half Quarter L
     Wedge Diagonal Round Arc Post, Texture Pick… = next block right-clicked) → C2S `shape_update`. Sneak + brush =
     quarter turn. Pick block copies the shape into the item (BlockEntityTag), placing pastes it. Nudge works on it.
   - "Pixelated angled wall": preset Diagonal, Runs Up–Down, one block per step along the diagonal (45° only so far).
   - Verified: `/setblock` with NBT for 8 shapes, stands rest at the right heights (half -59.5, wedge -59.0),
     textures incl. glass (translucent layer) in the scratch client, end faces reappear when the middle of a run is
     removed, editor drawn through the dev hook `#shape x y z`. Previews `tools/previews/shape_block_*.png`.
   - NOT verified: any click (painting, buttons, Pick…, brush, sneak-turn, pick block, placing from the item),
     Sodium + Indium + Iris, light through shapes, redstone/neighbour behaviour, Axiom copy/paste.
   - Not done: other wall angles than 45° (needs a two-click line tool that rasterises the wall into plan sections),
     sweeping a profile along a curve / track, wedges with true slopes, item preview of the carried shape.

### 3b. Shape Block in 3D + Shape Wand (2026-12-09) — javac + scratch server + scratch-client screenshots; RELEASE 3.4.45 built 2026-12-09 16:09 (scratchpad APFS clone of the whole tree), DEPLOYED to both profiles; no click tried by hand

Thomas after the 2D editor: "we are just building chisels and bits now… editing with 3d selections like world edit and
having a tool thats 3d instead of our 2d tool". He approved steps 1 and 2 of four (3 = copy/paste with turn/mirror/ghost/undo,
4 = Structure Sweeper carries Shape Blocks along curves — NOT approved to build yet).
- **Storage** (`block/shape/ShapeData`): 16×16×16 pixels, bit `(y*16+z)*16+x`, palette of up to 64 textures (per-pixel index
  only when a block mixes textures), immutable + interned (same content = one instance, one VoxelShape, one mesh). NBT
  `Voxels` / `Palette` / `Index`. The 2D format (`Bits/Axis/From/To/Material`) never shipped and is gone.
- **Mesh** (`client/shape/FreeShapeModel`): greedy per direction + texture, cached on the ShapeData; faces on a cell side are
  kept apart and skipped whole when the neighbouring Shape Block's facing layer covers them (opaque textures, neither nudged).
- **Edits** (`block/shape/ShapeEdits`): box in world PIXELS, fill or carve, kind BOX / SLOPE (rises N/E/S/W, floor or
  ceiling) / ROUND (axis x/y/z or longest side), ≤16 blocks a side. Air → Shape Block on fill; an opaque full cube without block
  entity is carved as if full of itself; result empty → air, full in one full-cube texture → that ordinary block; anything
  else (fence, chest) is skipped and counted. Undo 20 steps per player (memory only, lost on leave/stop). C2S `shape_edit`,
  `shape_undo`; `/shape fill|carve x0 y0 z0 x1 y1 z1 [kind param block]`, `/shape undo` (level 2). Creative or op.
- **Shape Wand** (`shape_wand`, Operations; `ShapeWandItem`, `client/shape/ShapeWandClient` + `ShapeWandScreen`): right-click
  two points (snap to the pixel grid, any blocks apart) → box overlay (OverlayBuffers) + menu: Box / Slope / Round, Depth for a
  flat selection (Fill pulls out of the clicked face, Carve pushes in), Fill, Carve, Undo, Deselect. Sneak + right-click = take
  a block's texture; right-click air reopens the menu. Dev hook `#wand ax ay az bx by bz`.
- The brush screen (`ShapeScreen`) is now a quick "one section pushed through the block" maker and REPLACES the block's 3D shape.
- Scratch server: carve niche + round arch in a stone-brick wall, sandstone cornice pulled out, ramp, quartz column; full
  stone → plain `stone` again, carved-to-nothing → air, undo restored 32 blocks, oversize refused. Scratch client: all drawn
  (`tools/previews/shape_wand_carved_wall.png`, `shape_wand_ramp_column.png`, `shape_wand_menu.png`).
- Not verified: wand clicks/snapping by hand, menu buttons, sneak-pick, Sodium + Indium, mesh cost of a heavily carved wall
  (a round arch is many small faces — count before promising), slopes/rounds are stair-stepped at pixel size by nature.

### 3c. Wand modes + higher limits (2026-12-09) — javac + scratch server + scratch-client screenshots; RELEASE 3.4.45 built 2026-12-09 16:09 (scratchpad APFS clone of the whole tree), DEPLOYED to both profiles; no click tried by hand

Thomas: "can we have different wand modes too in case i am trying to make a complicated shape / why the limits" → he chose
"Three modes + limits" (Push/pull, Outline, Paint; Beam and Brush NOT asked for).
- Modes (`ShapeWandClient`): Box · Push / pull (one click = the whole connected flat face, `ShapeEdits.face` flood, ≤256 px
  each way) · Outline (corner points on one plane, also in the air by ray–plane once the plane is set; click the first point
  again to close; ≤32 points, even–odd fill) · Paint (a face; repaint N px deep). Paint is also an action in every mode.
  Right-click air = menu; sneak + right-click air = next mode (no scroll hook: that would need a Mouse mixin).
  Pull out keeps each pixel's own texture; Outline/Box fill use the chosen texture.
- Server (`ShapeEdits`): ops CARVE/FILL/PAINT; regions box / outline / face (`Region`); C2S `shape_edit` = op, type, region,
  texture (the server re-finds a face itself). Commands `/shape fill|carve|paint …`, `/shape face <op> x y z <dir> <depth>
  <outward> [block]`, `/shape outline <op> <axis> <a0> <a1> <block> <u,v …>` (all print ms).
- Limits now: 64 blocks a side (262,144 blocks), of which ≤32,768 worked pixel by pixel; blocks wholly inside a box (or a
  slope/round, by their 8 corners) are swapped with `NOTIFY_LISTENERS`. Undo 50 steps / 1,000,000 blocks per player.
  Measured on the scratch server: 64³ fill 544 ms, carve with an 8 px rim (24k Shape Blocks) 924 ms, undo of each fine,
  32×16×32-block slope 252 ms. A 64³ edit is a visible hitch and floods clients with block updates — not tried with a client.
- Overlay lines use `QuadLines` on debug quads (the first version used `RenderLayer.getLines`).
- Screenshots `tools/previews/shape_wand_push_pull.png`, `shape_wand_outline.png`. Dev hook `#wand box|face|paint|outline …`.
- Not verified: every click (face pick, outline points on blocks and in the air, closing, mode stepping), the Paint mode
  dev pick came back empty once (stale seed after an earlier pull — not looked into further), Sodium + Indium.

### 3d. Copy Tool + Beam / Brush modes (2026-12-09 evening) — whole-tree javac + scratch server + ONE scratch-client screenshot of a result; RELEASE 3.4.46 built 2026-12-09 18:32 (scratchpad APFS clone of the whole tree), DEPLOYED to both profiles; menu/overlays never drawn, no click tried

Thomas: "do copy/paste next. i want a tool to copy anything and put it on a curve" + "and the modes" (Beam, Brush).
- **Copy Tool** (`copy_tool`, Operations; `block/shape/ShapeCopy` + `CopyToolItem`, `client/shape/CopyToolClient` +
  `CopyToolScreen`): modes Copy (two corner BLOCKS → Copy) · Paste (outline under the crosshair, right-click pastes; Turn,
  Mirror, "clears what is in the way" = pastes the copy's air) · On a curve (right-click points, sneak-click takes one back;
  line + width/height ribbons drawn; Build). Right-click air = menu, sneak + right-click air = next mode.
- A copy = block states + ShapeData + any block entity's NBT (chest contents) + nudges; one per player, in memory, ≤64 a side.
  Written with `NOTIFY_LISTENERS | FORCE_STATE` (no neighbour updates), containers cleared first. Every paste is one step on
  the wand's undo stack (`ShapeEdits.Saved` now also holds BE NBT + nudge; `Step.full` → `ShapeCopy.restore`).
- **Curve**: Catmull-Rom through the points (pixels), ≤32 points, ≤256 blocks; the copy's longer side runs along; Repeat /
  Fit whole copies / Stretch one; Turn, Mirror, Beside and Raised (px). Height follows the curve.
  **Smooth** (default): plain solid blocks and shapes are bent PIXEL by pixel (world pixel column → nearest normal of the
  curve → copy pixel; results become Shape Blocks only where cut, plain blocks where whole); what has its own model (lantern,
  fence, chest, stairs) is put down ONCE per copy where its middle lands, nearest quarter turn, nudged onto the exact spot
  (or into the free cell beside a bent wall and nudged back). **Whole blocks**: the Structure Sweeper's column mapping
  (`SweepGeometry.columns`), every block stays a block, shapes turned by quarters.
- Wand modes **Beam** (two points → a bar at any angle, Width across × Height out of the clicked surface; = the angled
  wall) and **Brush** (each click adds / removes / repaints a ball or cube, radius ≤32 px): `ShapeEdits.beam` / `ball`,
  region types 3 / 4 in `shape_edit`.
- Commands (level 2): `/shape copy x0 y0 z0 x1 y1 z1`, `/shape paste x y z [turn flags]`, `/shape curve <flags> <mode> <turn>
  <side> <height> <x y z …px>` (flags 1 mirror, 2 air, 4 smooth), `/shape region <op> <type> <block> <numbers…>`.
- Scratch server: 6×5×3 test piece (stone-brick wall with a carved arch + sandstone cornice shape, chest with 3 diamonds,
  nudged lantern, fence, stairs) pasted plain / turned (lantern + stairs at the turned cells, stairs facing south) /
  mirrored, chest contents kept, undo 34 blocks; S-curve 60 blocks with a 2-block rise: Smooth 796 blocks, 3 left out,
  ~120–260 ms warm; Whole blocks 371 blocks 3–40 ms; 250-block curve 2231 blocks 182 ms; beam 126 blocks, ball, cube ok.
  Scratch client: `tools/previews/copy_tool_smooth_curve.png` (bent wall + cornice + arch outlines). The client window was
  closed after two screenshots (by Thomas, presumably) — menu, overlays, beam/brush look NOT seen.
- Not done: ghost blocks in the previews (outlines only), following an MTR track (the Structure Sweeper does, without
  shapes), saving copies to disk, copies across worlds/sessions, smooth bending of non-cube blocks, client mesh cost of long
  smooth curves not measured (count Shape Blocks before promising).

## Not verified
Phase 1 shipped in 3.4.38; seen in a scratch dev client (bench on a slab), never with Sodium + Indium.
