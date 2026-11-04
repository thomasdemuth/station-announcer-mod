# CCTV — cameras, monitors, link (2026-10-28)

Thomas: CCTV Camera + CCTV Screen + CCTV Link, mimicking the ceiling-hung monitors NYC
conductors watch on curved platforms. His answers (do not re-ask):
- Screens show a LIVE feed, refreshed only 2–4 times a second.
- Up to 4 cameras per TV (1 full / 2 side by side / 2×2).
- CRT in a steel hood (B&W with scanlines, colour toggle), a flat LCD variant too, hanging
  AND wall versions of each, TVs side by side share one hanging bracket.
- Cameras: ceiling, wall bracket, pole/column top; placed at any 22.5° step (like signs),
  brush adjusts pan / tilt / zoom.

## Blocks / items (Operations tab)
| id | notes |
|---|---|
| `cctv_camera` | MOUNT ceiling/wall/pole, FACING (wall side), ROTATION 0..15 (base heading). Mount = block model; head = BER (any yaw + pitch). BE: name, pan offset, tilt, fov. |
| `cctv_crt_hanging` / `cctv_crt_wall` | FACING (screen faces), LEFT/RIGHT merge (hanging: shared ceiling rail). |
| `cctv_lcd_hanging` / `cctv_lcd_wall` | same, thin flat panel. |
| `cctv_link` | item: camera ↔ screen, either end first; sneak = unlink; beams while held. |

Screen BE: ≤4 camera positions, layout (auto / cycle), colour/B&W, scanlines, overlay
(name + clock), refresh 2/3/4 Hz, cycle seconds.

## Live feed (client)
`client/cctv/CctvFeeds`: at the HEAD of `GameRenderer.render` (outside the world pass), at most
ONE feed per frame: swap `MinecraftClient.framebuffer` (accessor) to a 256×192
`SimpleFramebuffer`, set the window framebuffer size to match (vanilla's own panorama trick —
fixes aspect), camera entity = client-only MarkerEntity at the lens (minus the Camera's lerped
eye height), first person, block outline off, hand off, targeted-entity update skipped, FOV =
the camera's zoom; `renderWorld`; restore everything. Only cameras shown by a screen drawn in
the last second are refreshed. Skipped (screen shows NO SIGNAL) when an Iris shader pack is in
use or graphics are Fabulous. Screen picture drawn with a core shader `cctv_crt`
(B&W/colour, scanlines, noise, vignette, static when no signal).

Vanilla without Sodium: alternating cameras may make vanilla's async chunk culling lag a frame
— Thomas plays with Sodium (synchronous culling).

## Status (2026-10-28) — scratch-rig verified; in 3.4.20, deployed to both profiles; uncommitted
Code: `cctv/` (Cctv registration + packets, CctvCameraBlock/BE, CctvScreenBlock/BE, CctvLinkItem),
`client/cctv/` (CctvFeeds, CctvPicture + core shader `shaders/core/cctv_crt.*`, CctvScreenRenderer,
CctvCameraRenderer, CctvCameraScreen, CctvMonitorScreen, CctvClient), mixins
`station_announcer.cctv.mixins.json` (client: GameRenderer render HEAD / getFov / updateTargetedEntity,
MinecraftClient framebuffer accessor, Camera eye-height accessor). Assets: `tools/gen_cctv_assets.py`.
Dev hooks: `#cctv-open x y z`, `#cctv-view heading tilt fov`, `#cctv-close`.

Verified on a scratch rig (flat world, ports 25573 / RCON 25583) WITH and WITHOUT Sodium: live feeds on
CRT (B&W + scanlines) and flat panel (colour), split 2-up, overlay name + clock, merged hanging CRTs,
camera head at its heading/tilt, camera brush screen with live preview following the sliders
(heading/tilt/zoom). NOT verified: real clicks in either brush screen, the CCTV Link item flows and
beams, Save packets end to end, wall variants, Iris (feeds switch off with a shader pack in use).

FIXED 2026-10-29 (see "Root cause" below) — was: KNOWN GAP — entities missing from feeds: mobs, players, armor stands and entity-layer block entities
(chest, sign) do not appear; terrain, solid-layer BERs and entity SHADOWS do. Ruled out: Sodium,
window size, model-view stack, frame timing (HEAD/TAIL of render, after renderWorld), the marker camera
(player as camera too), our framebuffer (rendering into the main one and blitting: same). The pass
counts them as rendered (E: 3/3). Thomas: drop it for now (2026-10-28). The vanilla local-player skip
(`entity instanceof ClientPlayerEntity && focused != entity`) will need a hook too once entities draw.

### Time-boxed dig (2026-10-29) — not solved
- MTR draws ALL rails, trains and lifts through one client-only fake entity
  (`org.mtr.mod.entity.EntityRendering`, appended to `ClientWorld.getEntities` by MTR's
  `ClientWorldRenderingMixin`; renderer `MainRenderer`, `shouldRender2` = true). So MTR content goes
  through the same entity path as mobs, and it is missing or wrong in feeds for the same reason.
  Seen on a Baker City copy: from above, the feed shows the ballast but no MTR rails.
- That entity only re-parks at the camera when the camera moves far away (`EntityRendering.update`).
  `CctvFeeds` now moves it to the CCTV lens for the feed pass and puts it back (kept, since it will be
  needed once entities draw at all). On its own it fixed nothing visible.
- Removing MTR's entity from the feed pass did NOT bring vanilla entities back, so MTR is not what
  breaks them.
- Still open: why entity-layer draws vanish in a second `renderWorld` while solid-layer BERs (camera
  head, gap fillers) and entity shadows draw. Next idea to try: draw the camera head with
  `RenderLayer.getEntityCutout(BLOCK_ATLAS)` to confirm it is the entity shaders, then compare GL state
  (shader lights, samplers 1/2, colour modulator) between the main pass and the feed pass.

### Root cause found + fixed (2026-10-29, round 3) — rig-verified, shipped in 3.4.24 (deployed 2026-10-29)
- A per-draw probe (temporary mixin on `BufferRenderer.drawWithGlobalProgram`: shader, vertex box,
  GL state, uniforms, pixels changed) showed the GL VIEWPORT jump from 320×240 to the WINDOW size
  (1708×960) halfway through the feed pass. Vanilla clears the window-sized entity-outline framebuffer
  mid-render (`Framebuffer.clear` → `beginWrite(true)` sets the viewport to ITS size) and then rebinds
  the main framebuffer with `beginWrite(false)`, which leaves the viewport alone. Harmless in the
  player's pass (same size), but in a feed every entity / block-entity draw after that point —
  mobs, chests, signs, gap fillers, and ALL of MTR (rails, trains, lifts: drawn by its fake
  `EntityRendering` entity) — went ~5x too big into the corner. That was Thomas's "weird" trains.
- Fix: `CctvFramebufferMixin` (Framebuffer.beginWrite TAIL: when the feed framebuffer is the one
  bound, viewport = its own size).
- Axiom compatibility (Thomas: feeds "mess with the Axiom renderer"): Axiom's editor overrides the
  Window framebuffer-size GETTERS (`MixinWindow`), and the old code saved the size through the
  getter and wrote it back into the real field — with the editor open that stored Axiom's virtual
  viewport size as the window size. The window size is now NEVER touched: the feed's aspect ratio
  comes from a `getBasicProjectionMatrix` HEAD inject. Axiom also hooks HEAD+RETURN of
  `updateTargetedEntity`; our HEAD-cancel ran its head hook without its return hook, so the pick is
  now skipped at its CALL SITE in renderWorld (`@WrapWithCondition`) and no mod's hooks inside it run.
  Not verified with the Axiom editor actually open (needs a real key press); Axiom 5.4.2 loaded on
  the rig with feeds running: no errors, both views correct.
- Bonus: `CctvWorldRendererMixin` (`@ModifyExpressionValue` on vanilla's `instanceof ClientPlayerEntity`
  skip, require = 0) — feeds show the local player (and their name tag).
- Verified on the rig (Baker clone + Axiom 5.4.2 + Sodium): MTR train + rails + chest in a feed
  looking along the track; sky platform: player, armor stand, chest, shadows. Rig quirk: summoned
  mobs vanished within ~2 s on that server (pre-existing, unrelated).
