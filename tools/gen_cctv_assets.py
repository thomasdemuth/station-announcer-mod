#!/usr/bin/env python3
"""Regenerates every CCTV asset (CCTV_PLAN.md): textures, block + item models,
blockstates, loot tables, recipes, lang, pickaxe tag.

Run from anywhere:  python3 tools/gen_cctv_assets.py [--preview DIR]

Everything written here is GENERATED - never hand-edit the outputs.

WHAT IT IS
----------
NYC conductors on curved platforms watch ceiling-hung CCTV monitors: a boxy
CRT in a dark sheet-steel enclosure with a sun hood (plus a modern flat-panel
variant), fed by small box cameras. The picture itself and the camera HEAD are
drawn by Java (block-entity renderers); this file only makes the static parts.

MODEL SPACE
-----------
Authored for FACING=north: the screen faces -z (picture on the low-z side), the
back / wall at z=16. Blockstate y rotation: north 0, east 90, south 180,
west 270 (y=90 maps model -z to world +x).

PICTURE RECTANGLES (contract with the Java screen renderer)
  CRT hanging / wall : x 2..14,  y 3.5..12.5,   plane z 0.98  (bezel face z 1)
  LCD hanging        : x 1..15,  y 2.75..13.25, plane z 6.98  (panel front z 7)
  LCD wall           : x 1..15,  y 2.75..13.25, plane z 13.98 (panel front z 14)

Z-FIGHTING RULES APPLIED
------------------------
* Only faces pointing the SAME way can z-fight; verify() checks every model and
  every multipart combination for same-direction coplanar faces with
  overlapping area (must be zero).
* Faces buried against another element are omitted (shell top under the hood,
  hood side plates' backs against the bezel, housings' fronts, ...).
* The ceiling rail is split into a left half (x0..8) and right half (x8..16);
  neither half ever draws a face at x=8, and a JOINED half draws no face at the
  block edge (it meets the neighbour's rail there).
* The hood top is 0.1 px wider than the shell on each side and 0.1 px deeper,
  so its edges never sit flush in a shell plane.
* LCD panels span x 0.05..15.95 (not 0..16): two merged panels never share a
  plane, so their side faces are KEPT and a 0.1 px dark seam separates them.

UV RULES
--------
Every face carries an explicit uv. Default = vanilla's auto-UV for that face
(1:1 texels, textures designed in model space), shifted back on-sprite when an
element pokes outside 0..16 (the hood reaches z -2), and re-centred when a
window narrower than 1 unit would press against the sprite edge (the
atlas-bleed lesson). The CRT and LCD fronts map their face onto the texture at
EXACTLY the model-space window, so a texel at (u, v) is model point
(16-u, 16-v): the textures are drawn in model coordinates.
"""

import json
import math
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import pngtool  # noqa: E402
import atmo_common as AC  # noqa: E402

ROOT = os.path.dirname(HERE)
ASSETS = os.path.join(ROOT, "src/main/resources/assets/station_announcer")
DATA = os.path.join(ROOT, "src/main/resources/data")
MODELS = os.path.join(ASSETS, "models/block")
ITEM_MODELS = os.path.join(ASSETS, "models/item")
BLOCKSTATES = os.path.join(ASSETS, "blockstates")
TEX_BLOCK = os.path.join(ASSETS, "textures/block")
TEX_ITEM = os.path.join(ASSETS, "textures/item")
MOD = "station_announcer"

FACINGS = {"north": 0, "east": 90, "south": 180, "west": 270}
BOOL = ["true", "false"]

# The properties the Java blocks declare - blockstate keys may use only these.
PROPS = {
    "cctv_camera": {"mount": ["ceiling", "wall", "pole"], "facing": list(FACINGS),
                    "rotation": [str(i) for i in range(16)]},
    "cctv_crt_hanging": {"facing": list(FACINGS), "left": BOOL, "right": BOOL},
    "cctv_crt_wall": {"facing": list(FACINGS), "left": BOOL, "right": BOOL},
    "cctv_lcd_hanging": {"facing": list(FACINGS), "left": BOOL, "right": BOOL},
    "cctv_lcd_wall": {"facing": list(FACINGS), "left": BOOL, "right": BOOL},
}
BLOCKS = list(PROPS)

# ======================================================================= noise


def h2(x, y, seed=0):
    n = (x * 374761393 + y * 668265263 + seed * 2147483647) & 0xFFFFFFFF
    n = ((n ^ (n >> 13)) * 1274126177) & 0xFFFFFFFF
    return ((n ^ (n >> 16)) & 0xFFFF) / 65535.0


def clamp(v):
    return max(0, min(255, int(round(v))))


def rgba(c, a=255):
    return (clamp(c[0]), clamp(c[1]), clamp(c[2]), a)


def shade(c, d):
    return (c[0] + d, c[1] + d, c[2] + d)


def mix(a, b, t):
    return tuple(a[i] + (b[i] - a[i]) * t for i in range(3))


def write_tex(name, rows, kind="block"):
    d = TEX_BLOCK if kind == "block" else TEX_ITEM
    os.makedirs(d, exist_ok=True)
    for r in rows:
        for p in r:
            assert len(p) == 4, name
    pngtool.write_png(os.path.join(d, name + ".png"), rows)


# ==================================================================== textures


def tex_steel():
    """Dark grey painted steel: flat paint, faint per-column drift + speckle."""
    n = 32
    base = (60, 62, 66)
    rows = []
    for y in range(n):
        row = []
        for x in range(n):
            d = (h2(x, 0, 11) - 0.5) * 5 + (h2(x, y, 12) - 0.5) * 5
            row.append(rgba(shade(base, d)))
        rows.append(row)
    return rows


def tex_shell():
    """Graphite sheet metal, vertical brushed variation ONLY (per column), so a
    stack or a wide face never shows horizontal bands."""
    n = 32
    base = (52, 53, 56)
    col = [(h2(x, 0, 21) - 0.5) * 4 + (h2(x // 3, 0, 22) - 0.5) * 2.5 for x in range(n)]
    rows = []
    for y in range(n):
        row = []
        for x in range(n):
            d = col[x] + (h2(x, y, 23) - 0.5) * 2.0
            row.append(rgba(shade(base, d)))
        rows.append(row)
    return rows


def model_space(n):
    """texel (px, py) -> model point (x, y) for a face mapped at u=16-x, v=16-y."""
    k = n / 16.0
    return lambda px, py: (16 - (px + 0.5) / k, 16 - (py + 0.5) / k)


def tex_crt_front():
    """64 px, 4 texels per model px, drawn in model space (u=16-x, v=16-y).
    Face window: x 0.5..15.5, y 1.5..14  ->  texels x 2..61, y 8..57.
    Picture (covered by Java at z 0.98): x 2..14, y 3.5..12.5 -> texels 8..55 x 14..49."""
    n = 64
    to_m = model_space(n)
    bezel = (40, 40, 43)
    rows = [[None] * n for _ in range(n)]
    for py in range(n):
        for px in range(n):
            x, y = to_m(px, py)
            c = shade(bezel, (h2(px, py, 31) - 0.5) * 3 + (y - 8) * 0.25)
            # screen opening + bevel
            inx = 2 <= x <= 14
            iny = 3.5 <= y <= 12.5
            if inx and iny:
                # near-black glass, darker corners (tube curvature), faint reflection
                cx, cy = (x - 8) / 6.0, (y - 8) / 4.5
                r2 = cx * cx + cy * cy
                g = (17, 19, 21)
                g = shade(g, 4 * (1 - min(1.0, r2 * 0.6)) - 5 * max(0.0, r2 - 1.1))
                # diagonal reflection band, upper left of the viewer (= high x, high y)
                t = (x - 8) * 0.35 + (y - 8) * 0.9
                band = math.exp(-((t - 3.2) ** 2) / 0.8)
                g = mix(g, (44, 50, 56), band * 0.35)
                c = g
            elif (1.5 <= x <= 14.5) and (3.0 <= y <= 13.0):
                # 0.5 px recessed bevel around the glass: shadow on top, lit lip below
                if y > 12.5:
                    c = shade(bezel, -14)
                elif y < 3.5:
                    c = shade(bezel, 12)
                elif x > 14:
                    c = shade(bezel, -8)      # viewer's left side
                else:
                    c = shade(bezel, 4)
            # panel edge definition: 1 texel highlight along the top, shadow along the bottom
            if 8 == py:
                c = shade(c, 10)
            if 57 == py:
                c = shade(c, -10)
            rows[py][px] = c
    # control strip under the screen: y 1.9..2.9 (texels rows 53..56), x 3..13
    for py in range(53, 57):
        for px in range(12, 52):
            rows[py][px] = shade((30, 30, 32), (h2(px, py, 33) - 0.5) * 2)
    # two knobs on the viewer's right (low x = high texel x)
    for kx in (42, 48):
        for py in range(51, 59):
            for px in range(kx - 3, kx + 4):
                dx, dy = px - kx, py - 54.5
                d = math.hypot(dx, dy)
                if d <= 2.6:
                    k = (118, 118, 122) if d <= 1.9 else (70, 70, 74)
                    if d <= 1.9:
                        k = shade(k, (-dx - dy) * 6)        # lit from top-left
                    rows[py][px] = k
        rows[53][kx] = (36, 36, 38)  # pointer mark
    # three small push buttons
    for bx in (24, 28, 32):
        for py in (54, 55):
            for px in (bx, bx + 1, bx + 2):
                rows[py][px] = (74, 74, 78) if py == 54 else (56, 56, 60)
    # green power LED on the viewer's left with a dim halo
    for py in range(53, 57):
        for px in range(13, 18):
            if 54 <= py <= 55 and 14 <= px <= 16:
                rows[py][px] = (26, 70, 34)
    rows[54][15] = (90, 240, 110)
    rows[55][15] = (60, 200, 80)
    rows[54][14] = rows[54][16] = (50, 150, 64)
    # small vent slots in the top bezel strip (y 13.2..13.7), centred
    for px in range(20, 44):
        if (px // 2) % 2 == 0:
            rows[10][px] = shade(bezel, -6)
            rows[11][px] = shade(bezel, -4)
    return [[rgba(c) for c in r] for r in rows]


def tex_lcd_front():
    """64 px in model space. Face window: x 0.05..15.95, y 2..14 -> texels x 0..63, y 8..55.
    Picture x 1..15, y 2.75..13.25 -> texels x 4..59, y 11..52."""
    n = 64
    to_m = model_space(n)
    bezel = (20, 20, 23)
    rows = [[None] * n for _ in range(n)]
    for py in range(n):
        for px in range(n):
            x, y = to_m(px, py)
            c = shade(bezel, (h2(px, py, 41) - 0.5) * 2)
            if 1 <= x <= 15 and 2.75 <= y <= 13.25:
                g = (9, 10, 13)
                t = (x - 8) * 0.25 + (y - 8) * 0.8
                band = math.exp(-((t - 2.6) ** 2) / 1.2)
                c = mix(g, (30, 34, 42), band * 0.4)
            elif px in (0, 63) or py in (8, 55):
                c = shade(bezel, 10)            # bezel rim catches the light
            rows[py][px] = c
    # tiny power LED on the bottom bezel, viewer's right (low x = high texel x)
    rows[54][56] = (80, 160, 255)
    rows[54][55] = rows[54][57] = (34, 60, 96)
    return [[rgba(c) for c in r] for r in rows]


def tex_lcd_back():
    """32 px matte black plastic; vents + VESA screws where the housing's back
    (x 3..13, y 4..12 -> texels 6..26 x 8..24) samples it."""
    n = 32
    base = (31, 31, 34)
    rows = []
    for py in range(n):
        row = []
        for px in range(n):
            c = shade(base, (h2(px, py, 51) - 0.5) * 3)
            if py in (10, 12, 14) and 10 <= px <= 21:
                c = (16, 16, 18)
            if (px, py) in ((12, 18), (19, 18), (12, 22), (19, 22)):
                c = (66, 66, 70)
            row.append(rgba(c))
        rows.append(row)
    return rows


def tex_cam_body():
    n = 32
    base = (214, 214, 208)
    return [[rgba(shade(base, (h2(x, y, 61) - 0.5) * 6 + (h2(x // 4, y // 4, 62) - 0.5) * 3))
             for x in range(n)] for y in range(n)]


def tex_cam_dark():
    n = 32
    base = (27, 28, 31)
    return [[rgba(shade(base, (h2(x, y, 71) - 0.5) * 4)) for x in range(n)] for y in range(n)]


def tex_cam_lens():
    """Dark glass with a soft blue glint; mostly uniform so any window reads as lens."""
    n = 32
    rows = []
    for y in range(n):
        row = []
        for x in range(n):
            c = shade((14, 18, 28), (h2(x, y, 81) - 0.5) * 3 - y * 0.12)
            t = (x + y) / n                      # diagonal 0..2
            band = math.exp(-((t - 0.55) ** 2) / 0.02)
            c = mix(c, (70, 112, 180), band * 0.45)
            if math.hypot(x - 9, y - 8) < 2.2:
                c = mix(c, (170, 205, 245), 0.7)
            row.append(rgba(c))
        rows.append(row)
    return rows


# ------------------------------------------------------------------ item icons

def icon_from(grid, pal):
    return [[pal[ch] for ch in row] for row in grid]


ICON_PAL = {
    ".": (0, 0, 0, 0),
    "k": (34, 36, 40, 255),     # outline
    "s": (84, 88, 94, 255),     # steel
    "S": (124, 128, 134, 255),  # steel lit
    "w": (238, 238, 232, 255),  # housing
    "W": (204, 204, 200, 255),  # housing shade
    "g": (170, 170, 166, 255),  # hood edge
    "d": (18, 22, 32, 255),     # lens
    "b": (110, 160, 230, 255),  # glint
    "r": (226, 46, 40, 255),    # tally light
}

CAMERA_ICON = [
    "................",
    "........kkkkkkk.",
    "........kSSSSsk.",
    "........kkksskk.",
    "..........kssk..",
    "..........kssk..",
    "..kkkkkkkkkssk..",
    ".kggggggggggggk.",
    "kdkwwwwwwwwwwwk.",
    "kbdwwwwwwwwwwwk.",
    "kddwwwwwwwwwwwk.",
    "kdkWWWWWWWWWrWk.",
    ".kkkkkkkkkkkkkk.",
    "................",
    "................",
    "................",
]


def icon_link():
    """Coax cable loop with a BNC plug at each end."""
    n = 16
    px = [[(0, 0, 0, 0)] * n for _ in range(n)]
    cable, cable_hi = (30, 30, 36, 255), (78, 80, 92, 255)

    def bez(t, p):
        (x0, y0), (x1, y1), (x2, y2), (x3, y3) = p
        u = 1 - t
        return (u ** 3 * x0 + 3 * u * u * t * x1 + 3 * u * t * t * x2 + t ** 3 * x3,
                u ** 3 * y0 + 3 * u * u * t * y1 + 3 * u * t * t * y2 + t ** 3 * y3)

    curve = [((4.5, 4.5), (14, 2), (15, 11), (8.5, 9.5)),
             ((8.5, 9.5), (3, 8), (6, 15), (11.5, 12.5))]
    for seg in curve:
        for i in range(200):
            x, y = bez(i / 199, seg)
            for yy in range(n):
                for xx in range(n):
                    d = math.hypot(xx + 0.5 - x, yy + 0.5 - y)
                    if d < 0.95:
                        px[yy][xx] = cable
    # highlight pass (1 px up-left of the line where it is still cable)
    for yy in range(1, n):
        for xx in range(1, n):
            if px[yy][xx] == cable and px[yy - 1][xx][3] == 0 and px[yy][xx - 1][3] == 0:
                px[yy][xx] = cable_hi

    def plug(cx, cy):
        for yy in range(cy - 2, cy + 2):
            for xx in range(cx - 2, cx + 2):
                edge = yy in (cy - 2, cy + 1) or xx in (cx - 2, cx + 1)
                px[yy][xx] = (120, 124, 130, 255) if edge else (196, 198, 204, 255)
        px[cy - 1][cx - 1] = (232, 190, 70, 255)   # gold centre pin
        px[cy][cx] = (150, 152, 158, 255)
    plug(3, 3)
    plug(13, 13)
    return px


# ====================================================================== models

AUTO = {
    "north": lambda a, b: [16 - b[0], 16 - b[1], 16 - a[0], 16 - a[1]],
    "south": lambda a, b: [a[0], 16 - b[1], b[0], 16 - a[1]],
    "west": lambda a, b: [a[2], 16 - b[1], b[2], 16 - a[1]],
    "east": lambda a, b: [16 - b[2], 16 - b[1], 16 - a[2], 16 - a[1]],
    "up": lambda a, b: [a[0], a[2], b[0], b[2]],
    "down": lambda a, b: [a[0], 16 - b[2], b[0], 16 - a[2]],
}
DIRS = list(AUTO)


def fix_uv(uv):
    """Shift an auto-UV window back on-sprite; re-centre slivers off the edges."""
    u0, v0, u1, v1 = uv
    out = []
    for a, b in ((u0, u1), (v0, v1)):
        lo, hi = min(a, b), max(a, b)
        w = hi - lo
        assert w <= 16 + 1e-9
        if lo < 0:
            lo, hi = 0.0, w
        if hi > 16:
            lo, hi = 16 - w, 16.0
        if w < 1 and (lo < 0.5 or hi > 15.5):
            lo, hi = 8 - w / 2, 8 + w / 2
        out.append((lo, hi) if a <= b else (hi, lo))
    return [round(out[0][0], 4), round(out[1][0], 4), round(out[0][1], 4), round(out[1][1], 4)]


def box(frm, to, tex, omit=(), cull=None, uv=None, texmap=None):
    """One element with every face uv explicit. `tex` is a texture variable name;
    texmap overrides it per face; uv overrides the computed window per face."""
    cull = cull or {}
    uv = uv or {}
    texmap = texmap or {}
    faces = {}
    for d in DIRS:
        if d in omit:
            continue
        f = {"uv": uv.get(d) or fix_uv(AUTO[d](frm, to)), "texture": "#" + texmap.get(d, tex)}
        if d in cull:
            f["cullface"] = cull[d]
        faces[d] = f
    return {"from": [round(c, 4) for c in frm], "to": [round(c, 4) for c in to], "faces": faces}


def model(textures, elements, parent="minecraft:block/block"):
    tx = {"particle": f"{MOD}:block/" + textures[next(iter(textures))]}
    tx.update({k: f"{MOD}:block/{v}" for k, v in textures.items()})
    return {"parent": parent, "textures": tx, "elements": elements}


ALL_MODELS = {}


def put_model(name, m):
    ALL_MODELS[name] = m


# --- camera mounts ---------------------------------------------------------

STEEL = {"steel": "cctv_steel"}


def build_camera_mounts():
    put_model("cctv_camera_mount_ceiling", model(STEEL, [
        box((5, 15, 5), (11, 16, 11), "steel", cull={"up": "up"}),
        box((7.25, 11.5, 7.25), (8.75, 15, 8.75), "steel", omit=("up",)),
    ]))
    # The arm and the short drop share y 10.5..12, so they are ONE element
    # (z 7.25..15): identical geometry, no buried joint faces.
    put_model("cctv_camera_mount_wall", model(STEEL, [
        box((5.5, 8, 15), (10.5, 14, 16), "steel", cull={"south": "south"}),
        box((7.25, 10.5, 7.25), (8.75, 12, 15), "steel", omit=("south",)),
    ]))
    put_model("cctv_camera_mount_pole", model(STEEL, [
        box((6.5, 0, 6.5), (9.5, 1.5, 9.5), "steel", cull={"down": "down"}),
        box((7.25, 1.5, 7.25), (8.75, 5, 8.75), "steel", omit=("down",)),
    ]))


# --- CRT -------------------------------------------------------------------

CRT_TEX = {"shell": "cctv_crt_shell", "front": "cctv_crt_front"}
CRT_PICTURE = ((2, 3.5), (14, 12.5), 0.98)


def crt_body_elements():
    shell_from, shell_to = (0.5, 1.5, 1), (15.5, 14, 9)
    return [
        # front shell; bezel face mapped at its exact model-space window
        box(shell_from, shell_to, "shell", omit=("up",),          # buried under the hood top
            texmap={"north": "front"}, uv={"north": [0.5, 2, 15.5, 14.5]}),
        # rear tube housing, two steps (fronts buried against the step in front)
        box((2.5, 3, 9), (13.5, 12.5, 12), "shell", omit=("north",)),
        box((4, 4.5, 12), (12, 11, 14.5), "shell", omit=("north",)),
        # sun hood top: 0.1 wider than the shell each side, 0.1 deeper at the back
        box((0.4, 14, -2), (15.6, 14.5, 9.1), "shell"),
        # hood side plates standing on the bezel face (outside the picture x2..14)
        box((0.5, 4, -2), (1, 14, 1), "shell", omit=("up", "south")),
        box((15, 4, -2), (15.5, 14, 1), "shell", omit=("up", "south")),
    ]


def build_crt():
    put_model("cctv_crt_body", model(CRT_TEX, crt_body_elements()))
    put_model("cctv_crt_yoke", model(STEEL, [crt_yoke()]))
    put_model("cctv_crt_wall_bracket", model(STEEL, crt_wall_bracket()))


def crt_yoke():
    # sits on the hood top (down face kept: opposite-facing, cannot z-fight) up to the rail
    return box((6, 14.5, 6.5), (10, 15, 9.5), "steel")


def crt_wall_bracket():
    return [
        box((5, 4, 15), (11, 12, 16), "steel", cull={"south": "south"}),
        box((7, 7, 14.5), (9, 9, 15), "steel", omit=("north", "south")),
    ]


# --- ceiling rail (shared by both hanging monitors) -------------------------

def rail(x0, x1, ends):
    omit = [d for d in ("west", "east") if d not in ends]
    return box((x0, 15, 7), (x1, 16, 9), "steel", omit=omit, cull={"up": "up"})


def build_rails():
    put_model("cctv_rail_left_join", model(STEEL, [rail(0, 8, ())]))
    put_model("cctv_rail_left_end", model(STEEL, [rail(1, 8, ("west",))]))
    put_model("cctv_rail_right_join", model(STEEL, [rail(8, 16, ())]))
    put_model("cctv_rail_right_end", model(STEEL, [rail(8, 15, ("east",))]))


# --- LCD -------------------------------------------------------------------

LCD_TEX = {"back": "cctv_lcd_back", "front": "cctv_lcd_front", "steel": "cctv_steel"}
LCD_X = (0.05, 15.95)


def lcd_panel(z0, z1):
    # rims sample a plain strip of the back texture (u 0.5..2 / v 0.5..2), away
    # from the vents and screws the housing shows
    d = z1 - z0
    rim_side = [0.5, 2, 0.5 + d, 14]
    rim_flat = [LCD_X[0], 0.5, LCD_X[1], 0.5 + d]
    return box((LCD_X[0], 2, z0), (LCD_X[1], 14, z1), "back",
               texmap={"north": "front"},
               uv={"north": [LCD_X[0], 2, 16 - LCD_X[0], 14], "east": rim_side, "west": rim_side,
                   "up": rim_flat, "down": rim_flat})


def build_lcd():
    put_model("cctv_lcd_hanging_body", model(LCD_TEX, [
        lcd_panel(7, 8.5),
        box((3, 4, 8.5), (13, 12, 9.5), "back", omit=("north",)),
        # yoke: its top lies wholly under the rail (omitted); its bottom overhangs
        # the panel's back edge (z 8.5..9), so it is kept
        box((6, 14, 7.5), (10, 15, 9), "steel", omit=("up",)),
    ]))
    put_model("cctv_lcd_wall_body", model(LCD_TEX, [
        lcd_panel(14, 15.5),
        box((3, 4, 15.5), (13, 12, 16), "back", omit=("north",), cull={"south": "south"}),
    ]))


# --- item models (combined geometry) -----------------------------------------

def elements_of(*names):
    out = []
    for n in names:
        out += json.loads(json.dumps(ALL_MODELS[n]["elements"]))
    return out


def build_item_models():
    tx_crt = {**CRT_TEX, **STEEL}
    put_model("cctv_crt_hanging_item", model(tx_crt, elements_of(
        "cctv_crt_body", "cctv_crt_yoke", "cctv_rail_left_end", "cctv_rail_right_end")))
    put_model("cctv_crt_wall_item", model(tx_crt, elements_of("cctv_crt_body", "cctv_crt_wall_bracket")))
    put_model("cctv_lcd_hanging_item", model(LCD_TEX, elements_of(
        "cctv_lcd_hanging_body", "cctv_rail_left_end", "cctv_rail_right_end")))
    put_model("cctv_lcd_wall_item", model(LCD_TEX, elements_of("cctv_lcd_wall_body")))


def display(gui_scale=0.6, gui_y=0.0):
    return {
        "gui": {"rotation": [30, 225, 0], "translation": [0, gui_y, 0], "scale": [gui_scale] * 3},
        "ground": {"rotation": [0, 0, 0], "translation": [0, 3, 0], "scale": [0.25] * 3},
        "fixed": {"rotation": [0, 0, 0], "translation": [0, 0, 0], "scale": [0.6] * 3},
        "head": {"rotation": [0, 0, 0], "translation": [0, 0, 0], "scale": [0.8] * 3},
        "thirdperson_righthand": {"rotation": [75, 45, 0], "translation": [0, 2.5, 0], "scale": [0.375] * 3},
        "thirdperson_lefthand": {"rotation": [75, 45, 0], "translation": [0, 2.5, 0], "scale": [0.375] * 3},
        "firstperson_righthand": {"rotation": [0, 45, 0], "translation": [0, 0, 0], "scale": [0.4] * 3},
        "firstperson_lefthand": {"rotation": [0, 225, 0], "translation": [0, 0, 0], "scale": [0.4] * 3},
    }


ITEMS = {
    "cctv_crt_hanging": {"parent": f"{MOD}:block/cctv_crt_hanging_item", "display": display(0.58, -0.5)},
    "cctv_crt_wall": {"parent": f"{MOD}:block/cctv_crt_wall_item", "display": display(0.6, 0.5)},
    "cctv_lcd_hanging": {"parent": f"{MOD}:block/cctv_lcd_hanging_item", "display": display(0.62, -0.5)},
    "cctv_lcd_wall": {"parent": f"{MOD}:block/cctv_lcd_wall_item", "display": display(0.62, 0.5)},
    "cctv_camera": {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/cctv_camera"}},
    "cctv_link": {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/cctv_link"}},
}

# ================================================================= blockstates


def mref(name, y=0):
    d = {"model": f"{MOD}:block/{name}"}
    if y:
        d["y"] = y
    return d


def blockstates():
    bs = {}
    v = {"mount=ceiling": mref("cctv_camera_mount_ceiling"),
         "mount=pole": mref("cctv_camera_mount_pole")}
    for f, y in FACINGS.items():
        v[f"mount=wall,facing={f}"] = mref("cctv_camera_mount_wall", y)
    bs["cctv_camera"] = {"variants": v}

    def hanging(body_parts):
        parts = []
        for f, y in FACINGS.items():
            for p in body_parts:
                parts.append({"when": {"facing": f}, "apply": mref(p, y)})
            for side in ("left", "right"):
                for val, kind in (("true", "join"), ("false", "end")):
                    parts.append({"when": {"facing": f, side: val},
                                  "apply": mref(f"cctv_rail_{side}_{kind}", y)})
        return {"multipart": parts}

    def wall(body_parts):
        return {"multipart": [{"when": {"facing": f}, "apply": mref(p, y)}
                              for f, y in FACINGS.items() for p in body_parts]}

    bs["cctv_crt_hanging"] = hanging(["cctv_crt_body", "cctv_crt_yoke"])
    bs["cctv_crt_wall"] = wall(["cctv_crt_body", "cctv_crt_wall_bracket"])
    bs["cctv_lcd_hanging"] = hanging(["cctv_lcd_hanging_body"])
    bs["cctv_lcd_wall"] = wall(["cctv_lcd_wall_body"])
    return bs


# =================================================================== data files

def recipe(result, pattern, key, count=1):
    k = {c: {"item": i} for c, i in key.items()}
    return {"type": "minecraft:crafting_shaped", "category": "redstone", "key": k,
            "pattern": pattern, "result": {"item": f"{MOD}:{result}", "count": count}}


RECIPES = {
    "cctv_camera": recipe("cctv_camera", ["III", "IGR"],
                          {"I": "minecraft:iron_ingot", "G": "minecraft:glass_pane", "R": "minecraft:redstone"}, 2),
    "cctv_crt_hanging": recipe("cctv_crt_hanging", [" I ", "BGB", "IRI"],
                               {"I": "minecraft:iron_ingot", "G": "minecraft:glass", "B": "minecraft:black_dye",
                                "R": "minecraft:redstone"}),
    "cctv_crt_wall": recipe("cctv_crt_wall", ["BGB", "IRI"],
                            {"I": "minecraft:iron_ingot", "G": "minecraft:glass", "B": "minecraft:black_dye",
                             "R": "minecraft:redstone"}),
    "cctv_lcd_hanging": recipe("cctv_lcd_hanging", [" I ", "GGG", "IRI"],
                               {"I": "minecraft:iron_ingot", "G": "minecraft:glass_pane", "R": "minecraft:redstone"}),
    "cctv_lcd_wall": recipe("cctv_lcd_wall", ["GGG", "IRI"],
                            {"I": "minecraft:iron_ingot", "G": "minecraft:glass_pane", "R": "minecraft:redstone"}),
    "cctv_link": recipe("cctv_link", ["CS ", "SRS", " SC"],
                        {"C": "minecraft:copper_ingot", "S": "minecraft:string", "R": "minecraft:redstone"}),
}

LANG = {
    "block.station_announcer.cctv_camera": "CCTV Camera",
    "block.station_announcer.cctv_crt_hanging": "CCTV Monitor (CRT, Hanging)",
    "block.station_announcer.cctv_crt_wall": "CCTV Monitor (CRT, Wall)",
    "block.station_announcer.cctv_lcd_hanging": "CCTV Monitor (Flat Panel, Hanging)",
    "block.station_announcer.cctv_lcd_wall": "CCTV Monitor (Flat Panel, Wall)",
    "item.station_announcer.cctv_link": "CCTV Link",
}

# ==================================================================== verify


def tex_file(ref):
    ns, path = ref.split(":")
    return os.path.join(ROOT, "src/main/resources/assets", ns, "textures", path + ".png")


def model_file(ref):
    ns, path = ref.split(":")
    return os.path.join(ROOT, "src/main/resources/assets", ns, "models", path + ".json")


def faces_world(elements):
    """(dir, plane, rect) for every face of unrotated elements."""
    out = []
    axes = {"north": (2, 0, 0, 1), "south": (2, 1, 0, 1), "west": (0, 0, 1, 2), "east": (0, 1, 1, 2),
            "down": (1, 0, 0, 2), "up": (1, 1, 0, 2)}
    for e in elements:
        assert "rotation" not in e
        a, b = e["from"], e["to"]
        for d in e["faces"]:
            ax, hi, p, q = axes[d]
            plane = (b if hi else a)[ax]
            out.append((d, plane, (a[p], b[p], a[q], b[q])))
    return out


def coplanar(elements, label, errors):
    fs = faces_world(elements)
    for i in range(len(fs)):
        for j in range(i + 1, len(fs)):
            d1, p1, r1 = fs[i]
            d2, p2, r2 = fs[j]
            if d1 != d2 or abs(p1 - p2) > 1e-6:
                continue
            ox = min(r1[1], r2[1]) - max(r1[0], r2[0])
            oy = min(r1[3], r2[3]) - max(r1[2], r2[2])
            if ox > 1e-6 and oy > 1e-6:
                errors.append(f"{label}: coplanar {d1} faces at {p1} overlap {r1} / {r2}")


def verify(bs):
    errors = []
    # models: textures exist, particle set, uv on-sprite, no slivers on edges
    for name, m in ALL_MODELS.items():
        tx = m["textures"]
        if "particle" not in tx:
            errors.append(f"{name}: no particle")
        for k, ref in tx.items():
            if not os.path.exists(tex_file(ref)):
                errors.append(f"{name}: texture {ref} missing")
        for e in m["elements"]:
            for d, f in e["faces"].items():
                if "uv" not in f:
                    errors.append(f"{name}: face {d} without uv")
                    continue
                u0, v0, u1, v1 = f["uv"]
                for c in (u0, v0, u1, v1):
                    if c < -1e-9 or c > 16 + 1e-9:
                        errors.append(f"{name}: {d} uv {f['uv']} off-sprite")
                for lo, hi in (sorted((u0, u1)), sorted((v0, v1))):
                    if hi - lo < 1 and (lo < 0.5 or hi > 15.5):
                        errors.append(f"{name}: {d} sliver {f['uv']} against the sprite edge")
                if f["texture"][1:] not in tx:
                    errors.append(f"{name}: {d} uses undefined #{f['texture'][1:]}")
        coplanar(m["elements"], name, errors)
    # blockstates: keys within the Java property set, models exist
    for block, data in bs.items():
        props = PROPS[block]
        refs = []
        for key, ap in data.get("variants", {}).items():
            for kv in key.split(","):
                k, v = kv.split("=")
                if k not in props or v not in props[k]:
                    errors.append(f"{block}: variant key {kv} not a declared property")
            refs.append(ap["model"])
        for part in data.get("multipart", []):
            for k, v in part.get("when", {}).items():
                for vv in str(v).split("|"):
                    if k not in props or vv not in props[k]:
                        errors.append(f"{block}: when {k}={vv} not a declared property")
            refs.append(part["apply"]["model"])
        for r in refs:
            if not os.path.exists(model_file(r)):
                errors.append(f"{block}: model {r} missing")
        # every state resolves to at least one model (variants: exactly one)
        if "variants" in data:
            import itertools
            keys = list(props)
            for combo in itertools.product(*[props[k] for k in keys]):
                st = dict(zip(keys, combo))
                hits = [key for key in data["variants"]
                        if all(st[kv.split("=")[0]] == kv.split("=")[1] for kv in key.split(","))]
                if len(hits) != 1:
                    errors.append(f"{block}: state {st} matches {hits}")
                    break
    # multipart combinations: no coplanar faces across parts
    for body in (["cctv_crt_body", "cctv_crt_yoke"], ["cctv_lcd_hanging_body"]):
        for l in ("join", "end"):
            for r in ("join", "end"):
                parts = body + [f"cctv_rail_left_{l}", f"cctv_rail_right_{r}"]
                coplanar(elements_of(*parts), "+".join(parts), errors)
    coplanar(elements_of("cctv_crt_body", "cctv_crt_wall_bracket"), "crt wall", errors)
    # item models
    for name, it in ITEMS.items():
        if not os.path.exists(model_file(it["parent"])) and not it["parent"].startswith("minecraft:"):
            errors.append(f"item {name}: parent {it['parent']} missing")
        for ref in it.get("textures", {}).values():
            if not os.path.exists(tex_file(ref)):
                errors.append(f"item {name}: texture {ref} missing")
    # picture rectangles stay clear of every front-facing part in front of them
    for name, (x0, x1, y0, y1, zplane) in {
        "cctv_crt_body": (2, 14, 3.5, 12.5, 0.98),
        "cctv_lcd_hanging_body": (1, 15, 2.75, 13.25, 6.98),
        "cctv_lcd_wall_body": (1, 15, 2.75, 13.25, 13.98),
    }.items():
        for e in ALL_MODELS[name]["elements"]:
            a, b = e["from"], e["to"]
            if a[2] < zplane and a[0] < x1 and b[0] > x0 and a[1] < y1 and b[1] > y0:
                errors.append(f"{name}: element {a}..{b} sits in front of the picture")
    if errors:
        for e in errors:
            print("VERIFY:", e)
        raise SystemExit(1)
    print(f"verify OK: {len(ALL_MODELS)} models, {len(bs)} blockstates")


# ===================================================================== preview

def preview(out_dir):
    import render_scene as R
    os.makedirs(out_dir, exist_ok=True)
    R._model_cache.clear()
    R._tex_cache.clear()
    floor = R.cube("minecraft:block/smooth_stone", 1)
    # a bank of three hanging CRTs on one rail + a wall CRT + LCDs + cameras
    scene = []
    for i, (l, r) in enumerate((("false", "true"), ("true", "true"), ("true", "false"))):
        R.place(scene, "cctv_crt_hanging", {"facing": "north", "left": l, "right": r}, (2 - i, 2, 0))
    R.place(scene, "cctv_crt_wall", {"facing": "north", "left": "false", "right": "false"}, (-2, 1, 0))
    R.place(scene, "cctv_lcd_hanging", {"facing": "north", "left": "false", "right": "true"}, (5, 2, 0))
    R.place(scene, "cctv_lcd_hanging", {"facing": "north", "left": "true", "right": "false"}, (4, 2, 0))
    R.place(scene, "cctv_lcd_wall", {"facing": "north", "left": "false", "right": "false"}, (-4, 1, 0))
    R.place(scene, "cctv_camera", {"mount": "ceiling", "facing": "north"}, (7, 2, 0))
    R.place(scene, "cctv_camera", {"mount": "wall", "facing": "north"}, (8, 2, 0))
    R.place(scene, "cctv_camera", {"mount": "pole", "facing": "north"}, (9, 1, 0))
    scene.append(("pids_pole", (1, 3, 0), 0))
    for x in range(-5, 11):
        scene.append((floor, (x, 0, 0), 0))
    R.render(scene, os.path.join(out_dir, "cctv_front.png"), yaw=200, pitch=12, size=1400)
    R.render(scene, os.path.join(out_dir, "cctv_back.png"), yaw=35, pitch=20, size=1400)
    # close-ups
    one = []
    R.place(one, "cctv_crt_hanging", {"facing": "north", "left": "false", "right": "false"}, (0, 0, 0))
    R.render(one, os.path.join(out_dir, "crt_close.png"), yaw=205, pitch=10, size=800)
    R.render(one, os.path.join(out_dir, "crt_side.png"), yaw=260, pitch=-15, size=800)
    lcd = []
    R.place(lcd, "cctv_lcd_hanging", {"facing": "north", "left": "false", "right": "false"}, (0, 0, 0))
    R.render(lcd, os.path.join(out_dir, "lcd_close.png"), yaw=205, pitch=10, size=800)
    # icons, upscaled
    from PIL import Image
    for n in ("cctv_camera", "cctv_link"):
        Image.open(os.path.join(TEX_ITEM, n + ".png")).resize((256, 256), Image.NEAREST).save(
            os.path.join(out_dir, "icon_" + n + ".png"))
    print("previews in", out_dir)


# ======================================================================== main

def main():
    write_tex("cctv_steel", tex_steel())
    write_tex("cctv_crt_shell", tex_shell())
    write_tex("cctv_crt_front", tex_crt_front())
    write_tex("cctv_lcd_front", tex_lcd_front())
    write_tex("cctv_lcd_back", tex_lcd_back())
    write_tex("cctv_cam_body", tex_cam_body())
    write_tex("cctv_cam_dark", tex_cam_dark())
    write_tex("cctv_cam_lens", tex_cam_lens())
    write_tex("cctv_camera", icon_from(CAMERA_ICON, ICON_PAL), "item")
    write_tex("cctv_link", icon_link(), "item")

    build_camera_mounts()
    build_crt()
    build_rails()
    build_lcd()
    build_item_models()
    for name, m in ALL_MODELS.items():
        AC.write_json(os.path.join(MODELS, name + ".json"), m)
    for name, it in ITEMS.items():
        AC.write_json(os.path.join(ITEM_MODELS, name + ".json"), it)
    bs = blockstates()
    for name, data in bs.items():
        AC.write_json(os.path.join(BLOCKSTATES, name + ".json"), data)
    for b in BLOCKS:
        AC.loot_self(b)
    for name, r in RECIPES.items():
        AC.write_json(os.path.join(DATA, MOD, "recipes", name + ".json"), r)
    AC.upsert_lang(LANG)
    AC.insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json", [f"{MOD}:{b}" for b in BLOCKS])
    verify(bs)
    if "--preview" in sys.argv:
        preview(sys.argv[sys.argv.index("--preview") + 1])


if __name__ == "__main__":
    main()
