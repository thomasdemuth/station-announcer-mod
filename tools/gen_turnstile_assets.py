#!/usr/bin/env python3
"""Fare-array family v2 (2026-09-06, from-scratch rebuild): every texture,
model, blockstate, item icon and loot table for `turnstile`, `turnstile_exit`,
`turnstile_cap` and `turnstile_heet`.

Run from anywhere:  python3 tools/gen_turnstile_assets.py [--preview DIR]

Built to the real hardware (see TURNSTILE_V2.md for the photo/drawing
research). Scale is 1 block = 1 m (1 px = 6.25 cm), everything authored in
the NORTH frame: an ENTERING rider walks toward -z, the unpaid side is +z,
the cabinet is on the rider's RIGHT (x 11..16), the lane is x 0..11 and the
next unit's cabinet closes it at x = 0. The MOVING parts (tripod, HEET rotor)
are NOT here — TurnstileRenderer draws them from the block entity.

Contracts honoured (each learned the hard way elsewhere in this repo):
- every face carries an explicit uv inside 0..16 (auto-UV bleeds the atlas
  for elements outside the block; `face_uv()` reproduces vanilla's auto-UV
  and wraps it back onto the sprite);
- steel textures are UNIFORM satin (a few levels of soft drift + fine grain,
  no stripe columns), so faces sampling any window never band;
- no two elements share a plane unless the buried face is omitted;
- verify() checks every blockstate when-key against the Java property sets
  and every model face's uv.
"""

import argparse
import json
import math
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pngtool
import pixel_kit as pk

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
ASSETS = os.path.join(ROOT, "src/main/resources/assets/station_announcer")
DATA = os.path.join(ROOT, "src/main/resources/data")
MOD = "station_announcer"

# ---------------------------------------------------------------- palette --
STEEL = (172, 174, 178, 255)
STEEL_LIT = (204, 206, 210, 255)
STEEL_BRIGHT = (226, 228, 232, 255)
STEEL_DARK = (136, 138, 142, 255)
STEEL_SHADOW = (104, 106, 110, 255)
PLINTH = (62, 64, 67, 255)
PLINTH_LIT = (84, 86, 90, 255)
BLACK = (14, 15, 16, 255)
PANEL = (28, 29, 31, 255)
WHITE = (242, 242, 240, 255)
GREEN = (0, 147, 60, 255)
GREEN_LIT = (70, 214, 110, 255)
GREEN_CORE = (190, 255, 200, 255)
RED = (204, 22, 30, 255)
RED_LIT = (255, 70, 70, 255)
RED_CORE = (255, 200, 200, 255)
AMBER = (240, 170, 30, 255)
AMBER_CORE = (255, 230, 150, 255)
LAMP_OFF = (40, 44, 42, 255)
DISPLAY = (16, 22, 18, 255)
DISPLAY_GREEN = (80, 230, 120, 255)
POSTER_BLUE = (0, 57, 166, 255)
POSTER_YELLOW = (252, 204, 10, 255)
CLEAR = (0, 0, 0, 0)


# --------------------------------------------------------------- textures --
def brushed(rows, x0, y0, x1, y1, base=STEEL, lit=STEEL_LIT, dark=STEEL_DARK,
            bright=STEEL_BRIGHT, seam=STEEL_SHADOW, seed=0):
    """Satin stainless, UNIFORM: the base tone with a soft per-column drift of
    a few levels (smoothed, so no column reads as a stripe) and a fine
    per-texel grain. No lit/dark/seam columns — Thomas: "less stripy, more
    uniform metallic"; the facets' own shading is what models the form.
    (lit/dark/bright/seam are accepted for the callers' sake and unused.)"""
    def h(a, b=0):
        n = (a * 374761393 + b * 668265263 + seed * 2246822519) & 0xFFFFFFFF
        n = ((n ^ (n >> 13)) * 1274126177) & 0xFFFFFFFF
        return ((n ^ (n >> 16)) & 0xFFFF) / 65535.0 - 0.5
    span = max(3.0, base[0] * 0.035)           # +-3 on the dark steels, +-6 on stainless
    for x in range(x0, x1):
        col = (h(x - 1) + 2 * h(x) + h(x + 1)) / 4 * span
        for y in range(y0, y1):
            d = col + h(x, y + 1) * span * 0.5
            rows[y][x] = tuple(max(0, min(255, int(round(c + d)))) for c in base[:3]) + (255,)


def tex_steel():
    rows = pk.canvas(32, 32, STEEL)
    brushed(rows, 0, 0, 32, 32)
    return rows


def tex_steel_dark():
    rows = pk.canvas(32, 32, PLINTH)
    brushed(rows, 0, 0, 32, 32, base=PLINTH, lit=PLINTH_LIT, dark=(50, 52, 55, 255),
            bright=(96, 98, 102, 255), seam=(40, 42, 44, 255), seed=3)
    return rows


def tex_flat():
    """Grain-free steel: the drum canopy lids (eight rotated slabs share those
    planes, any grain would show eight seams) and the renderer's tubes."""
    return pk.canvas(32, 32, (184, 186, 190, 255))


def tex_perf():
    """16-gauge perforated sheet: 1-texel holes on a staggered 2-texel grid
    (2 texels per model px — the drawing's 1/4 in holes on 7/16 centres are
    sub-pixel, this is the coarsest pattern that still reads as perforation)."""
    rows = pk.canvas(32, 32, STEEL)
    brushed(rows, 0, 0, 32, 32, base=(160, 162, 166, 255), seed=5)
    for y in range(32):
        for x in range(32):
            if (x + (y // 2) * 1) % 2 == 0 and y % 2 == 0:
                rows[y][x] = CLEAR
    return rows


def seams(rows, cols=(), rowlines=(), colour=(148, 150, 154, 255), x0=0, x1=32, y0=0, y1=32):
    """Panel seam lines (1 texel) — the only non-vertical detail steel gets;
    seams sit where panel joints are on the real cabinet."""
    for c in cols:
        pk.vline(rows, c, y0, y1, colour)
    for r in rowlines:
        pk.hline(rows, r, colour, x0, x1)


def tex_cabinet():
    """Cabinet SIDE faces (auto-UV, 2 texels/px): brushed stainless with the
    real cabinet's panel joints — a horizontal seam at y 12 (row 8) and
    verticals at z 4 / z 12 — plus a few fastener dots."""
    rows = tex_steel()
    seams(rows, cols=(8, 24), rowlines=(8,))
    for (x, y) in ((4, 4), (28, 4), (4, 28), (28, 28), (16, 12)):
        rows[y][x] = (110, 112, 116, 255)
    return rows


def tex_cabinet_end():
    """Approach end (south face, texels u 22..32 v 0..30): a recessed label
    plate low on the face (the "Special entry" plate spot) and a seam."""
    rows = tex_steel()
    brushed(rows, 22, 0, 32, 32, seed=2)
    seams(rows, rowlines=(8,), x0=22, x1=32)
    pk.rect(rows, 24, 18, 30, 26, (118, 120, 124, 255))
    pk.rect(rows, 25, 19, 29, 25, (150, 152, 156, 255))
    pk.rect(rows, 25, 20, 29, 21, (40, 120, 60, 255))
    return rows


def tex_recess():
    """The dark mechanism cover recessed into the lane side under the tripod."""
    rows = pk.canvas(32, 32, (26, 27, 29, 255))
    brushed(rows, 0, 0, 32, 32, base=(26, 27, 29, 255), lit=(34, 35, 38, 255), dark=(20, 21, 23, 255),
            bright=(40, 41, 44, 255), seam=(16, 17, 18, 255), seed=11)
    return rows


def tex_reader():
    """The LCD plate beside the swipe slot: lid art at texels u 0..5 v 0..6 —
    dark bezel, green screen with one lit text line, yellow swipe decal."""
    rows = tex_steel()
    # 5 x 6 texels = the 2.5 x 3 px plate at 2 texels/px (square texels)
    pk.rect(rows, 0, 0, 5, 6, PANEL)                       # bezel
    pk.rect(rows, 1, 1, 4, 4, DISPLAY)                     # screen
    pk.rect(rows, 1, 2, 4, 3, DISPLAY_GREEN)               # lit text line
    pk.rect(rows, 1, 5, 4, 6, POSTER_YELLOW)               # swipe decal at the approach end
    return rows


def _indicator_face(rows, u0, v0, label="ENTRY"):
    """Indicator stack on a 20 x 36 texel face (4 texels/px, 5 x 9 px):
    display window, two dark lamp discs, label plate, arrow disc, LCD."""
    brushed(rows, u0, v0, u0 + 20, v0 + 36, seed=4)
    cx = u0 + 10
    pk.rect(rows, u0 + 2, v0 + 1, u0 + 18, v0 + 7, BLACK)          # display window
    pk.rect(rows, u0 + 3, v0 + 2, u0 + 17, v0 + 6, DISPLAY)
    for cy in (v0 + 10, v0 + 16):                                  # lamps (dark at rest)
        pk.disc(rows, cx, cy, 3, (60, 62, 66, 255))
        pk.disc(rows, cx, cy, 2, LAMP_OFF)
    pk.rect(rows, u0 + 1, v0 + 20, u0 + 19, v0 + 26, BLACK)         # label plate
    pk.text_centred(rows, cx, v0 + 21, label[:5], WHITE, 1, 1)
    pk.disc(rows, cx, v0 + 30, 3, GREEN)                            # arrow disc
    for i in range(3):
        rows[v0 + 29 + i][cx - 1 + i] = (240, 120, 40, 255)
    rows[v0 + 31][cx + 1] = (240, 120, 40, 255)
    rows[v0 + 30][cx + 1] = (240, 120, 40, 255)
    pk.rect(rows, u0 + 4, v0 + 34, u0 + 16, v0 + 36, DISPLAY)       # LCD strip


def _exit_face(rows, u0, v0):
    """Paid-side face: black EXIT label + the green disc with the orange arrow."""
    brushed(rows, u0, v0, u0 + 20, v0 + 36, seed=6)
    cx = u0 + 10
    pk.rect(rows, u0 + 1, v0 + 8, u0 + 19, v0 + 14, BLACK)
    pk.text_centred(rows, cx, v0 + 9, "EXIT", WHITE, 1, 1)
    pk.disc(rows, cx, v0 + 22, 5, GREEN)
    for i in range(5):
        rows[v0 + 19 + i][cx - 2 + i] = (240, 120, 40, 255)
        rows[v0 + 20 + i][cx - 2 + i] = (240, 120, 40, 255)
    pk.rect(rows, cx, v0 + 23, cx + 3, v0 + 25, (240, 120, 40, 255))
    pk.rect(rows, cx + 1, v0 + 21, cx + 3, v0 + 25, (240, 120, 40, 255))


def _no_entry_face(rows, u0, v0):
    """Unpaid-side face of an exit-only lane: fixed red no-entry roundel."""
    brushed(rows, u0, v0, u0 + 20, v0 + 36, seed=7)
    cx = u0 + 10
    pk.rect(rows, u0 + 1, v0 + 8, u0 + 19, v0 + 14, BLACK)
    pk.text_centred(rows, cx, v0 + 9, "EXIT", WHITE, 1, 1)
    pk.disc(rows, cx, v0 + 22, 5, RED)
    pk.rect(rows, cx - 3, v0 + 21, cx + 4, v0 + 24, WHITE)


def tex_pylon(exit_variant):
    """64 px (4 texels/px). Pylon body is x 11..16, y 0..9, z 0..4 in the
    upper model: south (+z, unpaid) face = texels u 44..64 v 28..64,
    north (paid) face = u 0..20 v 28..64."""
    rows = pk.canvas(64, 64, STEEL)
    brushed(rows, 0, 0, 64, 64, seed=1)
    if exit_variant:
        _no_entry_face(rows, 44, 28)
        _indicator_face(rows, 0, 28, label="EXIT")
    else:
        _indicator_face(rows, 44, 28)
        _exit_face(rows, 0, 28)
    return rows


def _heet_pylon_art(rows, u0, no_entry):
    """One pylon face, 8 x 42 texels at 2 texels/px (the 4 x 21 px face,
    y 29 at the top): display window rows 3..7, lamp discs centred on rows
    14 (y 22, GO) and 22 (y 18, STOP), label bar rows 27..32. The exit-only
    lane's unpaid face swaps the lamps for a fixed red no-entry roundel."""
    pk.rect(rows, u0, 3, u0 + 8, 8, BLACK)
    pk.rect(rows, u0 + 1, 4, u0 + 7, 7, DISPLAY)
    if no_entry:
        pk.disc(rows, u0 + 4, 18, 4, (60, 62, 66, 255))
        pk.disc(rows, u0 + 4, 18, 3, RED)
        pk.rect(rows, u0 + 2, 17, u0 + 7, 19, WHITE)
    else:
        for cy in (14, 22):
            pk.disc(rows, u0 + 4, cy, 3, (60, 62, 66, 255))
            pk.disc(rows, u0 + 4, cy, 2, LAMP_OFF)
    pk.rect(rows, u0, 27, u0 + 8, 33, BLACK)
    pk.rect(rows, u0 + 1, 29, u0 + 7, 31, RED if no_entry else WHITE)


def tex_heet_pylon():
    """HEET indicator pylon, 64 px at 2 texels/px: indicator face art at
    u 0..8 (uv 0..2), no-entry face art at u 8..16 (uv 2..4), rows 0..42."""
    rows = pk.canvas(64, 64, STEEL)
    brushed(rows, 0, 0, 64, 64, seed=8)
    _heet_pylon_art(rows, 0, False)
    _heet_pylon_art(rows, 8, True)
    return rows


def tex_lamp():
    """Lit lamp/display plates, 32 px, sampled by EXPLICIT uv windows:
    discs in rows 0..8 (green 0..8, red 8..16, amber 16..24, transparent
    24..32) and 16 x 6 display strips: GO (u0 v8), STOP (u16 v8),
    WAIT (u0 v14), blank lit (u16 v14). Transparent elsewhere (cutout)."""
    rows = pk.canvas(32, 32, CLEAR)
    for i, (c, core) in enumerate(((GREEN_LIT, GREEN_CORE), (RED_LIT, RED_CORE), (AMBER, AMBER_CORE))):
        pk.disc(rows, i * 8 + 4, 4, 4, c)
        pk.disc(rows, i * 8 + 4, 3, 1, core)
    # check on green, cross on red
    for k in range(3):
        rows[4 + k][2 + k] = WHITE if k < 2 else WHITE
    rows[6][4] = WHITE
    rows[5][5] = WHITE
    rows[4][6] = WHITE
    for k in range(5):
        rows[2 + k][10 + k] = WHITE
        rows[2 + k][14 - k] = WHITE
    for (u, v, s, col) in ((0, 8, "GO", DISPLAY_GREEN), (16, 8, "STOP", RED_LIT),
                           (0, 14, "WAIT", AMBER), (16, 14, "", DISPLAY_GREEN)):
        pk.rect(rows, u, v, u + 16, v + 6, DISPLAY)
        if s:
            pk.text_centred(rows, u + 8, v + 1, s, col, 1, 1)
    return rows


def tex_sign():
    """HEET canopy fascia signs, 64 px, three 64 x 16 bands (uv 16 x 4) for
    the 10 x 2.5 px plates: ENTRY + down arrow (v 0..4), EXIT + down arrow
    (v 4..8), white NO ENTRY on red (v 8..12). Brushed steel below."""
    rows = pk.canvas(64, 64, BLACK)
    brushed(rows, 0, 48, 64, 64, seed=9)

    def arrow(x0, y0, colour):
        pk.rect(rows, x0 + 2, y0, x0 + 5, y0 + 6, colour)
        for i in range(4):
            pk.rect(rows, x0 + i, y0 + 5 + i, x0 + 7 - i, y0 + 6 + i, colour)

    pk.rect(rows, 0, 0, 64, 16, BLACK)
    pk.text_centred(rows, 26, 3, "ENTRY", WHITE, 2, 1)
    arrow(51, 2, WHITE)
    pk.rect(rows, 0, 16, 64, 32, BLACK)
    pk.text_centred(rows, 27, 19, "EXIT", WHITE, 2, 1)
    arrow(47, 18, GREEN_LIT)
    pk.rect(rows, 0, 32, 64, 48, RED)
    pk.text_centred(rows, 32, 37, "NO ENTRY", WHITE, 1, 1)
    pk.rect(rows, 0, 32, 64, 33, (150, 14, 20, 255))
    pk.rect(rows, 0, 47, 64, 48, (150, 14, 20, 255))
    return rows


# ------------------------------------------------------------------ icons --
def icon(kind):
    rows = pk.canvas(16, 16, CLEAR)
    if kind in ("heet", "heet_exit"):
        pk.rect(rows, 1, 0, 15, 3, STEEL_LIT)           # canopy
        pk.rect(rows, 3, 1, 13, 2, RED if kind == "heet_exit" else BLACK)
        pk.rect(rows, 2, 3, 3, 16, STEEL_DARK)          # posts
        pk.rect(rows, 13, 3, 14, 16, STEEL_DARK)
        pk.rect(rows, 7, 3, 9, 16, STEEL_DARK)          # spindle
        for y in range(4, 16, 2):
            pk.rect(rows, 3, y, 7, y + 1, STEEL_LIT)
            pk.rect(rows, 9, y, 13, y + 1, STEEL_LIT)
        return rows
    if kind == "cap":
        pk.rect(rows, 9, 0, 12, 16, STEEL)              # post
        pk.rect(rows, 4, 6, 14, 16, STEEL_LIT)          # end panel
        pk.rect(rows, 4, 15, 14, 16, PLINTH)
        pk.rect(rows, 10, 0, 11, 16, STEEL_BRIGHT)
        return rows
    # turnstile / exit: pylon, cabinet, hood, tripod arm
    pk.rect(rows, 9, 6, 15, 16, STEEL)                  # cabinet
    pk.rect(rows, 9, 15, 15, 16, PLINTH)
    pk.rect(rows, 10, 7, 14, 12, WHITE)                 # poster
    pk.rect(rows, 10, 7, 14, 8, POSTER_BLUE)
    pk.rect(rows, 11, 0, 14, 6, STEEL_LIT)              # pylon
    pk.rect(rows, 12, 1, 13, 2, DISPLAY)
    pk.disc(rows, 12, 4, 1, RED if kind == "exit" else GREEN_LIT)
    pk.rect(rows, 1, 7, 9, 8, STEEL_BRIGHT)             # blocking arm
    pk.rect(rows, 8, 6, 10, 9, STEEL_DARK)              # hub
    for i in range(4):                                  # down-forward arm
        pk.rect(rows, 6 - i, 8 + i, 7 - i, 9 + i, STEEL_LIT)
    return rows


# ------------------------------------------------------------------ models --
def wj(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as fh:
        json.dump(obj, fh, indent=2)
        fh.write("\n")


TEX = {
    "steel": f"{MOD}:block/ts_steel",
    "dark": f"{MOD}:block/ts_steel_dark",
    "perf": f"{MOD}:block/ts_perf",
    "cabinet": f"{MOD}:block/ts_cabinet",
    "cabinet_end": f"{MOD}:block/ts_cabinet_end",
    "recess": f"{MOD}:block/ts_recess",
    "reader": f"{MOD}:block/ts_reader",
    "pylon": f"{MOD}:block/ts_pylon",
    "pylon_exit": f"{MOD}:block/ts_pylon_exit",
    "heet_pylon": f"{MOD}:block/ts_heet_pylon",
    "lamp": f"{MOD}:block/ts_lamp",
    "sign": f"{MOD}:block/ts_sign",
    "flat": f"{MOD}:block/ts_flat",
    "particle": f"{MOD}:block/ts_steel",
}

FACES = ("down", "up", "north", "south", "west", "east")


def _wrap(u0, v0, u1, v1):
    """Shift a uv window by multiples of 16 so it lies inside the sprite; a
    window wider than the sprite is clamped (only the uniform steel ever is)."""
    def fix(a, b):
        lo, hi = min(a, b), max(a, b)
        if hi - lo >= 16:
            return (0.0, 16.0) if a <= b else (16.0, 0.0)
        shift = -16 * math.floor(lo / 16)
        lo, hi = lo + shift, hi + shift
        if hi > 16:
            lo, hi = lo - 16, hi - 16
            if lo < 0:  # straddles a seam: slide onto the sprite
                hi -= lo
                lo = 0.0
        return (lo, hi) if a <= b else (hi, lo)
    (u0, u1), (v0, v1) = fix(u0, u1), fix(v0, v1)
    return [round(u0, 4), round(v0, 4), round(u1, 4), round(v1, 4)]


def face_uv(face, frm, to):
    """Vanilla auto-UV for `face` of the box frm..to, wrapped onto the sprite."""
    x0, y0, z0 = frm
    x1, y1, z1 = to
    if face == "down":
        return _wrap(x0, 16 - z1, x1, 16 - z0)
    if face == "up":
        return _wrap(x0, z0, x1, z1)
    if face == "north":
        return _wrap(16 - x1, 16 - y1, 16 - x0, 16 - y0)
    if face == "south":
        return _wrap(x0, 16 - y1, x1, 16 - y0)
    if face == "west":
        return _wrap(z0, 16 - y1, z1, 16 - y0)
    return _wrap(16 - z1, 16 - y1, 16 - z0, 16 - y0)


def box(frm, to, tex="steel", omit=(), override=None, rotation=None, shade=None, cull=None):
    """One element with auto-UV steel on every face; `override` maps a face
    name to (tex, uv) for painted faces; `omit` drops buried faces."""
    faces = {}
    for face in FACES:
        if face in omit:
            continue
        if override and face in override:
            t, uv = override[face]
            faces[face] = {"texture": "#" + t, "uv": uv}
        else:
            faces[face] = {"texture": "#" + tex, "uv": face_uv(face, frm, to)}
        if cull and face in cull:
            faces[face]["cullface"] = cull[face]
    el = {"from": list(frm), "to": list(to), "faces": faces}
    if rotation:
        el["rotation"] = rotation
    if shade is not None:
        el["shade"] = shade
    return el


def rot(origin, axis, angle, rescale=False):
    r = {"origin": list(origin), "axis": axis, "angle": angle}
    if rescale:
        r["rescale"] = True
    return r


def model(name, elements, extra_tex=None):
    textures = dict(TEX)
    if extra_tex:
        textures.update(extra_tex)
    wj(os.path.join(ASSETS, "models/block", name + ".json"),
       {"textures": textures, "elements": elements})


def plate(frm, to, face, tex, uv):
    """Painted decal plate: only its outward face draws, unshaded."""
    faces = {face: {"texture": "#" + tex, "uv": uv}}
    return {"from": list(frm), "to": list(to), "faces": faces, "shade": False}


# --------------------------------------------------------------- low unit --
# Cabinet x 11..16 (right of the rider), lane x 0..11, unpaid side +z.
CHAMFER_INSET = 0.03


def chamfer_x(x0, x1, y_top, z_edge, run, depth):
    """45-deg chamfer cutting the corner at (y_top, z_edge + run): a box authored
    along +z from z_edge, `depth` below y_top, rotated +45 about x at the
    edge, so its outer face is the slope and the rest is buried.
    Its x ends sit CHAMFER_INSET inside x0/x1: the buried part of the rotated
    box reaches behind the body's own side faces, and at the same x those
    coplanar faces z-fought (the stippled patches on the cabinet and pylon
    sides)."""
    length = run * math.sqrt(2)
    xa, xb = x0 + CHAMFER_INSET, x1 - CHAMFER_INSET
    return box((xa, y_top - depth, z_edge), (xb, y_top, z_edge + length), "steel",
               rotation=rot((xa, y_top, z_edge), "x", 45))


def cabinet_body(recessed):
    """Low stainless body x 11..16, full block long, chamfered front-top
    corner (z 12..16). `recessed`: dark mechanism cover set into the lane
    side between stainless stiles/rails (tripod side); the end panel is plain."""
    els = [box((11.4, 0, 0.4), (15.6, 1, 15.6), "dark", omit=("up",), cull={"down": "down"})]
    if recessed:
        els += [
            # main body behind the recess (its west face IS the dark cover)
            box((11.6, 1, 0), (16, 16, 12), "cabinet", omit=("south",),
                override={"west": ("recess", [0, 0, 16, 15])}),
            box((11, 1, 0), (11.6, 16, 3), "steel", omit=("east",)),                # rear stile (south face = recess jamb)
            box((11, 1, 13), (11.6, 12, 16), "steel", omit=("east",)),              # front stile (north face = recess jamb)
            box((11, 11, 3), (11.6, 16, 12), "steel", omit=("east",)),              # top rail (ends at the chamfer)
            box((11, 11, 12), (11.6, 12, 13), "steel", omit=("east", "north", "south", "up")),
            box((11, 1, 3), (11.6, 2, 13), "steel", omit=("east",)),                # sill
        ]
    else:
        els += [box((11, 1, 0), (16, 16, 12), "cabinet", omit=("south",))]
    # front lower block under the chamfer, its end face carrying the label plate
    els.append(box((11.6 if recessed else 11, 1, 12), (16, 12, 16), "cabinet", omit=("north", "up"),
                   override={"south": ("cabinet_end", [11, 4, 16, 15])}))
    els.append(chamfer_x(11, 16, 16, 12, 4, 3.2))
    return els


def reader_elements():
    """MetroCard reader on the lid (UPPER model: the cabinet lid is y 0), the
    way the Cubic turnstile carries it: NOT a box — a low SWIPE SLOT along the
    lane edge (two thin stainless fins with a real gap between them, dark
    floor in the gap; the card is swiped front to back through it) and a
    small green LCD plate lying nearly flush beside its approach end.
    Everything stays under 1.1 px so the lid reads as a flat hood (Thomas,
    2026-09-20: the 4 x 4 x 2.4 px reader box "is not a MetroCard reader and
    is blocking the model")."""
    z0, z1 = 4.6, 11.6
    return [
        box((11.4, 0, z0), (11.9, 1.05, z1), "steel", omit=("down",)),            # lane-side fin
        box((12.2, 0, z0), (12.7, 1.05, z1), "steel", omit=("down",)),            # inner fin
        box((11.9, 0, z0 + 0.05), (12.2, 0.3, z1 - 0.05), "recess", omit=("down", "east", "west")),  # slot floor
        box((13.0, 0, 8.4), (15.5, 0.45, 11.4), "dark", omit=("down",),
            override={"up": ("reader", [0, 0, 2.5, 3])}),                           # LCD plate
    ]


def pylon_elements(tex, indicator=True):
    """Indicator column at the paid end: x 11..16, z 0..4, vertical face to
    y 9, flat top to y 11 with a chisel chamfer toward the approach, and an
    octagonal collar the arch pipe rises from (the renderer draws the pipe)."""
    faces = {"south": (tex, [11, 7, 16, 16]), "north": (tex, [0, 7, 5, 16])} if indicator else None
    els = [
        box((11, 0, 0), (16, 9, 4), "steel", omit=("up",), override=faces),
        box((11, 9, 0), (16, 11, 2), "steel", omit=("down", "south")),
        box((11, 9, 2), (16, 9.6, 4), "steel", omit=("down", "north", "up")),
        chamfer_x(11, 16, 11, 2, 2, 1.6),
        # collar: octagon r 1.4 about (13.5, ., 1.4)
        box((12.1, 11, 0), (14.9, 14, 2.8), "steel", omit=("down",)),
        # twin lid 0.03 lower: two lids in one plane z-fight
        box((12.1, 11, 0), (14.9, 13.97, 2.8), "steel", omit=("down",),
            rotation=rot((13.5, 11, 1.4), "y", 45)),
    ]
    return els


def lamp_models(prefix, face_z, face):
    """Lit-state models on the pylon face (upper model coords): GO lights the
    upper disc + GO display, STOP the lower disc + STOP display, WAIT the
    amber display. Disc centres y 6.5 / 5.0 match tex_pylon's dark discs."""
    def disc(cy, u0):
        r = 0.78
        if face == "south":
            frm, to = (13.5 - r, cy - r, face_z), (13.5 + r, cy + r, face_z + 0.06)
        else:
            frm, to = (13.5 - r, cy - r, face_z - 0.06), (13.5 + r, cy + r, face_z)
        return plate(frm, to, face, "lamp", [u0, 0, u0 + 4, 4])

    def display(u0, v0):
        if face == "south":
            frm, to = (11.6, 7.3, face_z), (15.4, 8.7, face_z + 0.06)
        else:
            frm, to = (11.6, 7.3, face_z - 0.06), (15.4, 8.7, face_z)
        return plate(frm, to, face, "lamp", [u0, v0, u0 + 8, v0 + 3])

    states = {
        "go": [disc(6.5, 0), display(0, 4)],
        "stop": [disc(5.0, 4), display(8, 4)],
        "wait": [display(0, 7)],
    }
    for state, els in states.items():
        model(f"{prefix}_{state}", els)


def write_low_unit():
    model("ts_cabinet", cabinet_body(True))
    model("ts_upper", reader_elements() + pylon_elements("pylon"))
    model("ts_upper_exit", reader_elements() + pylon_elements("pylon_exit"))
    lamp_models("ts_lamp", 4.0, "south")      # entry lane: indicator toward the unpaid side
    lamp_models("ts_lamp_exit", 0.0, "north")  # exit lane: indicator toward the paid side


def write_cap():
    """Array end: the same stainless body and column without recess, readers
    or indicator; its collar receives the last lane's arch."""
    model("ts_cap_lower", cabinet_body(False))
    model("ts_cap_upper", pylon_elements("pylon", indicator=False))
    write_cap_fillers()


# Gap closer (2026-10-29, Thomas: a grille beside the cap left the cap's open
# 11 px — x 0..11, the lane side — wide enough to walk through, i.e. fare
# evasion). When a dividing wall / gate door stands on the cap's lane side,
# TurnstileCapBlock sets WALL = bars|grille and the cap carries the wall's own
# ironwork across that gap, on the wall's centre plane, with collision.
# Same frame numbers as gen_gate_assets.py (rails 6..10, bars 6.75..9.25 on a
# 4 px pitch, posts 4.5..11.5) so it reads as the wall's last panel; the wall's
# own boundary post sits at x 0 (always drawn there: a closing post, or a left
# post with distance 0). LOWER: everything ends buried in the cabinet body
# (x 11..16, z 0..12) at x 11.5. UPPER: the cap is only a pylon at z 0..4
# there, so the panel ends in its own post on the pitch (x 12 +- 0.8),
# standing on the cabinet lid.
GATE_TEX = {"iron": f"{MOD}:block/gate_iron", "mesh": f"{MOD}:block/gate_grille"}
FILL_LOWER_END = 11.5
FILL_UPPER_POST = (11.2, 12.8)


def _fill_bars():
    return [box((cx - 0.8, 0, 6.75), (cx + 0.8, 16, 9.25), "iron", omit=("up", "down"))
            for cx in (4.0, 8.0)]


def _fill_mesh(x1):
    return [box((0, 0, 7.5), (x1, 16, 8.5), "mesh", omit=("east", "west", "up", "down"))]


def _fill_rail(y0, y1, x1):
    return [box((0, y0, 6.0), (x1, y1, 10.0), "iron", omit=("east", "west"))]


def write_cap_fillers():
    post = [box((FILL_UPPER_POST[0], 0, 4.5), (FILL_UPPER_POST[1], 16, 11.5), "iron", omit=("down",))]
    model("ts_cap_fill_bars_lower", _fill_bars(), GATE_TEX)
    model("ts_cap_fill_grille_lower", _fill_mesh(FILL_LOWER_END), GATE_TEX)
    model("ts_cap_fill_bars_upper", _fill_bars() + post, GATE_TEX)
    model("ts_cap_fill_grille_upper", _fill_mesh(FILL_UPPER_POST[0] + 0.3) + post, GATE_TEX)
    model("ts_cap_fill_rail_bottom", _fill_rail(0.5, 2.5, FILL_LOWER_END), GATE_TEX)
    model("ts_cap_fill_rail_top_lower", _fill_rail(13.5, 15.5, FILL_LOWER_END), GATE_TEX)
    model("ts_cap_fill_rail_top_upper", _fill_rail(13.5, 15.5, 12.0), GATE_TEX)


# ------------------------------------------------------------------- HEET --
# The whole unit is authored in ONE frame (north frame, px): lane cell
# x 0..16, comb cell x 16..32 (the rider's right), y 0..32 = both storeys,
# z 0..16. NOTHING leaves that 2 x 2 box, the rotor's sweep included.
# heet_cell() moves an element list into one cell's own model coordinates:
# a block model draws from its own block, so the comb cell's parts are
# shifted by -16 in x and the upper cells' by -16 in y (before 2026-10-29 the
# comb models were written in this group frame and drew a whole block too far
# east, in a third block).
#
# Plan view: rotor hub at (12, 8); a 16-gon perforated cage R 9 wraps its
# lane side (x 2.8..7); the rider walks x ~3..10 inside the rotor's sweep
# (radius < 8, so it stays inside z 0..16); fixed comb bars run from the hub
# to the frame post at x 29..31, whose upper part is the indicator pylon
# (x 28..32 z 6..10, faces toward both approaches). The canopy (y 29..32, a 1.8-block rider walks
# under it) has a rounded nose over the cage and carries the fascia signs.
HEET_HUB = (12.0, 8.0)
CAGE_R = 9.0
NOSE_R = 9.3
CANOPY_Y = 29.0
CANOPY_Z = (0.15, 15.85)
CANOPY_X0 = 6.9
PYLON = ((28.0, 8.0, 6.0), (32.0, CANOPY_Y, 10.0))   # housing round the post, faces z 6 / z 10
# Rotor bars (must match TurnstileRenderer): y = BAR_Y0 + k * BAR_PITCH.
BAR_PITCH = 2.4
BAR_Y0 = 3.2
BAR_COUNT = 11
# Fascia sign bands on ts_sign (uv v0).
SIGN_ENTRY, SIGN_EXIT, SIGN_NO_ENTRY = 0, 4, 8


def heet_cell(els, comb, upper):
    """Shift group-frame elements into one cell's model coordinates."""
    dx, dy = (-16.0 if comb else 0.0), (-16.0 if upper else 0.0)
    out = []
    for el in els:
        el = json.loads(json.dumps(el))
        el["from"] = [round(el["from"][0] + dx, 4), round(el["from"][1] + dy, 4), round(el["from"][2], 4)]
        el["to"] = [round(el["to"][0] + dx, 4), round(el["to"][1] + dy, 4), round(el["to"][2], 4)]
        if "rotation" in el:
            o = el["rotation"]["origin"]
            el["rotation"]["origin"] = [round(o[0] + dx, 4), round(o[1] + dy, 4), round(o[2], 4)]
        out.append(el)
    return out


def ring16(r, y0, y1, thick, tex, omit=(), angles=(-45, -22.5, 0, 22.5, 45)):
    """Flat panels of a 16-gon (apothem r) around the hub on its -x side:
    authored tangent at 180 deg, rotated about y in 22.5 steps."""
    cx, cz = HEET_HUB
    half = r * math.tan(math.radians(11.25))
    return [box((cx - r - thick / 2, y0, cz - half), (cx - r + thick / 2, y1, cz + half), tex,
                omit=omit, rotation=rot((cx, 0, cz), "y", ang)) for ang in angles]


def heet_cage_lower():
    cx, cz = HEET_HUB
    # rails 0.6 thick: their outer face (R 9.3) stays under the canopy nose's edge
    return ring16(CAGE_R, 0, 1, 0.6, "dark") + \
        ring16(CAGE_R, 1, 16, 0.4, "perf", omit=("up", "down")) + \
        ring16(CAGE_R, 12, 13, 0.6, "steel") + [
            box((cx - 2, 0, cz - 2), (cx + 2, 1, cz + 2), "dark", omit=("down",)),       # bearing plate
            box((cx - 5, 0, cz - 5), (cx + 5, 0.4, cz + 5), "dark", omit=("down",)),     # floor plate
        ]


def heet_canopy(south_sign):
    """Canopy y 29..32: a box over both cells with a rounded nose (16-gon
    slabs R 9.3 about the hub) over the cage, and fascia sign plates over
    the lane: `south_sign` toward the unpaid side, EXIT toward the paid side.
    Every lid is grain-free ts_flat (the nose slabs share the box's planes)."""
    cx, cz = HEET_HUB
    half = NOSE_R * math.tan(math.radians(11.25))
    lid = {"up": ("flat", [0, 0, 16, 16]), "down": ("flat", [0, 0, 16, 16])}
    els = [box((cx - NOSE_R, CANOPY_Y, cz - half), (cx, 32, cz + half), "steel",
               override=lid, rotation=rot((cx, 0, cz), "y", ang)) for ang in (-45, -22.5, 0, 22.5, 45)]
    els.append(box((CANOPY_X0, CANOPY_Y, CANOPY_Z[0]), (32, 32, CANOPY_Z[1]), "steel", override=lid))
    els.append(plate((7, 29.25, CANOPY_Z[1]), (17, 31.75, CANOPY_Z[1] + 0.05), "south", "sign",
                     [0, south_sign, 16, south_sign + 4]))
    els.append(plate((7, 29.25, CANOPY_Z[0] - 0.05), (17, 31.75, CANOPY_Z[0]), "north", "sign",
                     [0, SIGN_EXIT, 16, SIGN_EXIT + 4]))
    return els


def comb_bars(upper):
    """Fixed comb bars from beside the spindle to the frame post, at
    half-pitch offset from the rotor bars so the wings pass between them."""
    els = []
    for k in range(BAR_COUNT):
        y = BAR_Y0 + k * BAR_PITCH + BAR_PITCH / 2
        if y + 0.5 > CANOPY_Y - 1:
            break
        if (y >= 16) == upper:
            end = 29 if y + 0.5 <= PYLON[0][1] else PYLON[0][0]   # into the post, or the pylon above it
            els.append(box((14.2, y - 0.5, 7.5), (end, y + 0.5, 8.5), "steel", omit=("east",)))
    return els


def heet_comb(upper, south_u):
    """Frame post (x 29..31 z 7..9, floor to y 8) and the indicator pylon
    housing above it (PYLON, y 8..29, hangs into the canopy), plus the comb
    bars. The pylon's 21 px face art (42 texel rows) splits at y 16: upper =
    uv v 0..6.5, lower = 6.5..10.5. `south_u` picks the unpaid (z 10) face's
    art column (0 lamps, 2 no-entry); the paid (z 6) face carries lamps."""
    (x0, y0, z0), (x1, y1, z1) = PYLON
    v0, v1, ya, yb = (0, 6.5, 16, y1) if upper else (6.5, 10.5, y0, 16)
    faces = {"south": ("heet_pylon", [south_u, v0, south_u + 2, v1]),
             "north": ("heet_pylon", [0, v0, 2, v1])}
    pylon = box((x0, ya, z0), (x1, yb, z1), "steel", override=faces,
                omit=("up", "down") if upper else ("up",))
    if upper:
        els = [pylon]
    else:
        els = [box((28, 0, 6), (32, 1, 10), "dark", omit=("down",)),            # foot
               box((29, 1, 7), (31, y0, 9), "steel", omit=("up", "down")),       # post
               pylon]
    return els + comb_bars(upper)


def heet_lamps(prefix, faces):
    """Lit-state plates on the pylon faces (group frame, written into the
    comb_upper model): GO = upper disc (y 22) + GO display, STOP = lower disc
    (y 18) + STOP display, WAIT = amber display."""
    def disc(cy, u0, face):
        r = 1.0
        z = (10.0, 10.06) if face == "south" else (5.94, 6.0)
        return plate((30 - r, cy - r, z[0]), (30 + r, cy + r, z[1]), face, "lamp", [u0, 0, u0 + 4, 4])

    def display(u0, v0, face):
        z = (10.0, 10.06) if face == "south" else (5.94, 6.0)
        return plate((28.4, 25.6, z[0]), (31.6, 26.9, z[1]), face, "lamp", [u0, v0, u0 + 8, v0 + 3])

    for state in ("go", "stop", "wait"):
        els = []
        for face in faces:
            els += {"go": [disc(22, 0, face), display(0, 4, face)],
                    "stop": [disc(18, 4, face), display(8, 4, face)],
                    "wait": [display(0, 7, face)]}[state]
        model(f"{prefix}_{state}", heet_cell(els, True, True))


def write_heet():
    model("ts_heet_lane_lower", heet_cell(heet_cage_lower(), False, False))
    upper_cage = ring16(CAGE_R, 16, CANOPY_Y, 0.4, "perf", omit=("up", "down"))
    model("ts_heet_lane_upper", heet_cell(upper_cage + heet_canopy(SIGN_ENTRY), False, True))
    model("ts_heet_exit_lane_upper", heet_cell(upper_cage + heet_canopy(SIGN_NO_ENTRY), False, True))
    for name, south_u in (("ts_heet", 0), ("ts_heet_exit", 2)):
        model(f"{name}_comb_lower", heet_cell(heet_comb(False, south_u), True, False))
        model(f"{name}_comb_upper", heet_cell(heet_comb(True, south_u), True, True))
    heet_lamps("ts_heet_lamp", ("south", "north"))     # two-way: lamps toward both approaches
    heet_lamps("ts_heet_exit_lamp", ("north",))        # exit only: paid side; unpaid face is a fixed no-entry


# ------------------------------------------------------------- blockstates --
YROT = {"north": 0, "east": 90, "south": 180, "west": 270}


def ap(mdl, facing):
    a = {"model": f"{MOD}:block/{mdl}"}
    if YROT[facing]:
        a["y"] = YROT[facing]
    return a


def turnstile_blockstate(upper_model, lamp_prefix):
    parts = []
    for facing in YROT:
        parts.append({"when": {"facing": facing, "half": "lower"}, "apply": ap("ts_cabinet", facing)})
        parts.append({"when": {"facing": facing, "half": "upper"}, "apply": ap(upper_model, facing)})
        for state in ("go", "stop", "wait"):
            parts.append({"when": {"facing": facing, "half": "upper", "indicator": state},
                          "apply": ap(f"{lamp_prefix}_{state}", facing)})
    return {"multipart": parts}


def cap_blockstate():
    parts = []
    for facing in YROT:
        parts.append({"when": {"facing": facing, "half": "lower"}, "apply": ap("ts_cap_lower", facing)})
        parts.append({"when": {"facing": facing, "half": "upper"}, "apply": ap("ts_cap_upper", facing)})
        for half in ("lower", "upper"):
            for style in ("bars", "grille"):
                parts.append({"when": {"facing": facing, "half": half, "wall": style},
                              "apply": ap(f"ts_cap_fill_{style}_{half}", facing)})
            parts.append({"when": {"facing": facing, "half": half, "wall": "bars|grille", "wall_top": "true"},
                          "apply": ap(f"ts_cap_fill_rail_top_{half}", facing)})
        parts.append({"when": {"facing": facing, "half": "lower", "wall": "bars|grille"},
                      "apply": ap("ts_cap_fill_rail_bottom", facing)})
    return {"multipart": parts}


def heet_blockstate(exit_only):
    pre = "ts_heet_exit" if exit_only else "ts_heet"
    models = {"lane_lower": "ts_heet_lane_lower", "lane_upper": f"{pre}_lane_upper",
              "comb_lower": f"{pre}_comb_lower", "comb_upper": f"{pre}_comb_upper"}
    parts = []
    for facing in YROT:
        for part, mdl in models.items():
            parts.append({"when": {"facing": facing, "part": part}, "apply": ap(mdl, facing)})
        for state in ("go", "stop", "wait"):
            parts.append({"when": {"facing": facing, "part": "comb_upper", "indicator": state},
                          "apply": ap(f"{pre}_lamp_{state}", facing)})
    return {"multipart": parts}


# ------------------------------------------------------------ loot / recipe --
def loot(block, prop, value):
    return {
        "type": "minecraft:block",
        "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": f"{MOD}:{block}"}],
                   "conditions": [
                       {"condition": "minecraft:block_state_property",
                        "block": f"{MOD}:{block}", "properties": {prop: value}},
                       {"condition": "minecraft:survives_explosion"}]}],
        "fabric:load_conditions": [{"condition": "fabric:all_mods_loaded", "values": ["mtr"]}],
    }


def recipes():
    return {
        "turnstile_exit": {
            "type": "minecraft:crafting_shapeless", "category": "redstone",
            "ingredients": [{"item": f"{MOD}:turnstile"}, {"item": "minecraft:red_dye"}],
            "result": {"item": f"{MOD}:turnstile_exit"},
            "fabric:load_conditions": [{"condition": "fabric:all_mods_loaded", "values": ["mtr"]}],
        },
        "turnstile_heet": {
            "type": "minecraft:crafting_shaped", "category": "redstone",
            "key": {"B": {"item": "minecraft:iron_bars"}, "T": {"item": f"{MOD}:turnstile"}},
            "pattern": ["BB", "TB", "BB"],
            "result": {"item": f"{MOD}:turnstile_heet"},
            "fabric:load_conditions": [{"condition": "fabric:all_mods_loaded", "values": ["mtr"]}],
        },
        "turnstile_heet_exit": {
            "type": "minecraft:crafting_shapeless", "category": "redstone",
            "ingredients": [{"item": f"{MOD}:turnstile_heet"}, {"item": "minecraft:red_dye"}],
            "result": {"item": f"{MOD}:turnstile_heet_exit"},
            "fabric:load_conditions": [{"condition": "fabric:all_mods_loaded", "values": ["mtr"]}],
        },
    }


# ------------------------------------------------------------------- verify --
# Java-side property sets — keep in sync with TurnstileBaseBlock / TurnstileBlock
# / TurnstileHeetBlock. One when-key naming a property the block lacks makes
# the client reject the whole file (the purple-box lesson).
FACINGS = {"north", "south", "east", "west"}
BOOL = {"true", "false"}
PROPS = {
    "turnstile": {"facing": FACINGS, "half": {"lower", "upper"}, "join": BOOL, "open": BOOL,
                  "indicator": {"off", "go", "stop", "wait"}},
    "turnstile_cap": {"facing": FACINGS, "half": {"lower", "upper"},
                      "wall": {"none", "bars", "grille"}, "wall_top": BOOL},
    "turnstile_heet": {"facing": FACINGS,
                       "part": {"lane_lower", "lane_upper", "comb_lower", "comb_upper"},
                       "open": BOOL, "indicator": {"off", "go", "stop", "wait"}},
}
PROPS["turnstile_exit"] = PROPS["turnstile"]
PROPS["turnstile_heet_exit"] = PROPS["turnstile_heet"]


def verify():
    seen_models = set()
    for block, props in PROPS.items():
        path = os.path.join(ASSETS, "blockstates", block + ".json")
        data = json.load(open(path))
        for part in data["multipart"]:
            when = part.get("when", {})
            for cond in when.get("OR", [when]):
                for key, value in cond.items():
                    assert key in props, f"{block}: unknown property {key}"
                    for v in str(value).split("|"):
                        assert v in props[key], f"{block}: bad value {key}={v}"
            mdl = part["apply"]["model"].split("/")[-1]
            mpath = os.path.join(ASSETS, "models/block", mdl + ".json")
            assert os.path.exists(mpath), f"{block}: missing model {mdl}"
            seen_models.add(mdl)
            mdata = json.load(open(mpath))
            for el in mdata["elements"]:
                for fname, face in el["faces"].items():
                    assert "uv" in face, f"{mdl}: face {fname} missing explicit uv"
                    u0, v0, u1, v1 = face["uv"]
                    assert 0 <= min(u0, u1) and max(u0, u1) <= 16 and \
                        0 <= min(v0, v1) and max(v0, v1) <= 16, f"{mdl}: uv off sprite {face['uv']}"
                    tex = face["texture"][1:]
                    assert tex in mdata["textures"], f"{mdl}: unknown texture key {tex}"
                if "rotation" in el:
                    assert el["rotation"]["angle"] in (-45, -22.5, 0, 22.5, 45), f"{mdl}: bad angle"
                for a, b in zip(el["from"], el["to"]):
                    assert -16 <= a <= 32 and -16 <= b <= 32, f"{mdl}: element out of range"
    print(f"verify: blockstates + {len(seen_models)} models OK")


def verify_heet_bounds():
    """Every HEET element, rotations applied and moved back into the group
    frame, must lie inside the 2 x 2 box (x 0..32, y 0..32, z 0..16)."""
    def corners(el):
        (x0, y0, z0), (x1, y1, z1) = el["from"], el["to"]
        pts = [(x, y, z) for x in (x0, x1) for y in (y0, y1) for z in (z0, z1)]
        r = el.get("rotation")
        if not r:
            return pts
        ox, oy, oz = r["origin"]
        a = math.radians(r["angle"])
        c, sn = math.cos(a), math.sin(a)
        out = []
        for x, y, z in pts:
            x, y, z = x - ox, y - oy, z - oz
            if r["axis"] == "y":
                x, z = x * c + z * sn, -x * sn + z * c
            elif r["axis"] == "x":
                y, z = y * c - z * sn, y * sn + z * c
            else:
                x, y = x * c - y * sn, x * sn + y * c
            out.append((x + ox, y + oy, z + oz))
        return out

    cells = {"lane_lower": (0, 0), "lane_upper": (0, 16), "comb_lower": (16, 0), "comb_upper": (16, 16)}
    for block in ("turnstile_heet", "turnstile_heet_exit"):
        data = json.load(open(os.path.join(ASSETS, "blockstates", block + ".json")))
        for part in data["multipart"]:
            dx, dy = cells[part["when"]["part"]]
            mdl = part["apply"]["model"].split("/")[-1]
            for el in json.load(open(os.path.join(ASSETS, "models/block", mdl + ".json")))["elements"]:
                for x, y, z in corners(el):
                    x, y = x + dx, y + dy
                    assert -1e-3 <= x <= 32 + 1e-3 and -1e-3 <= y <= 32 + 1e-3 and -1e-3 <= z <= 16 + 1e-3, \
                        f"{mdl}: element leaves the 2x2 box at ({x:.2f}, {y:.2f}, {z:.2f})"
    # the renderer's rotor (TurnstileRenderer): hub (12, 8), wing arc R 8.8 swept 50 deg, 1 px bars
    reach = 2 * 8.8 * math.sin(math.radians(25)) + 0.5
    assert HEET_HUB[1] - reach >= 0 and HEET_HUB[1] + reach <= 16 and HEET_HUB[0] - reach >= 0
    print(f"verify: HEET inside its 2x2 box (rotor reach {reach:.2f} px)")


# --------------------------------------------------------------------- main --
def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--preview", metavar="DIR", help="also write upscaled texture sheets")
    args = parser.parse_args()

    texdir = os.path.join(ASSETS, "textures/block")
    textures = {
        "ts_steel": tex_steel(),
        "ts_steel_dark": tex_steel_dark(),
        "ts_perf": tex_perf(),
        "ts_flat": tex_flat(),
        "ts_cabinet": tex_cabinet(),
        "ts_cabinet_end": tex_cabinet_end(),
        "ts_recess": tex_recess(),
        "ts_reader": tex_reader(),
        "ts_pylon": tex_pylon(False),
        "ts_pylon_exit": tex_pylon(True),
        "ts_heet_pylon": tex_heet_pylon(),
        "ts_lamp": tex_lamp(),
        "ts_sign": tex_sign(),
    }
    for name, rows in textures.items():
        pngtool.write_png(os.path.join(texdir, name + ".png"), rows)
    for name, kind in (("turnstile", "turnstile"), ("turnstile_exit", "exit"),
                       ("turnstile_heet", "heet"), ("turnstile_heet_exit", "heet_exit"),
                       ("turnstile_cap", "cap")):
        pngtool.write_png(os.path.join(ASSETS, "textures/item", name + ".png"), icon(kind))
        wj(os.path.join(ASSETS, "models/item", name + ".json"),
           {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/{name}"}})

    write_low_unit()
    write_cap()
    write_heet()

    wj(os.path.join(ASSETS, "blockstates/turnstile.json"), turnstile_blockstate("ts_upper", "ts_lamp"))
    wj(os.path.join(ASSETS, "blockstates/turnstile_exit.json"),
       turnstile_blockstate("ts_upper_exit", "ts_lamp_exit"))
    wj(os.path.join(ASSETS, "blockstates/turnstile_cap.json"), cap_blockstate())
    wj(os.path.join(ASSETS, "blockstates/turnstile_heet.json"), heet_blockstate(False))
    wj(os.path.join(ASSETS, "blockstates/turnstile_heet_exit.json"), heet_blockstate(True))

    for block in ("turnstile", "turnstile_exit", "turnstile_cap"):
        wj(os.path.join(DATA, MOD, "loot_tables/blocks", block + ".json"), loot(block, "half", "lower"))
    for block in ("turnstile_heet", "turnstile_heet_exit"):
        wj(os.path.join(DATA, MOD, "loot_tables/blocks", block + ".json"), loot(block, "part", "lane_lower"))
    for name, recipe in recipes().items():
        wj(os.path.join(DATA, MOD, "recipes", name + ".json"), recipe)

    verify()
    verify_heet_bounds()

    if args.preview:
        os.makedirs(args.preview, exist_ok=True)
        for name, rows in textures.items():
            pngtool.write_png(os.path.join(args.preview, name + ".png"), pngtool.scale_nn(rows, 8, 8))
        print(f"previews in {args.preview}")


if __name__ == "__main__":
    main()
