#!/usr/bin/env python3
"""ESI name-sign windscreen - GENERATED assets (never hand-edit the outputs).

Thomas's photo of the Astoria Blvd platform (ESI rebuild, 2019): a free-standing
windscreen of tall off-white panels in a grey square-tube frame, posts on small
foot plates, a bottom rail a little above the deck, and a black station-name
sign along the top, framed in the same grey, readable from both sides.

One block = one panel bay, TWO cells tall (door-style HALF lower/upper; the
block entity and the sign live in the upper cell). Side-by-side blocks with the
same facing merge into one screen (EsiWindscreenSignBlock: LEFT / RIGHT):
  * every block draws its LEFT post (model x 0..2), so a joint shows one post;
  * a block with nothing on its RIGHT closes the run with an end post (x 14..16);
  * the inner posts stop under the sign (mid rail), only the run's two END posts
    carry on up beside the sign - so a merged run has ONE continuous sign, and
    the renderer paints ONE name across it.

Combined height (lower y 0..16, upper y 16..32), model px, north-authored frame
(FACING north = front faces north; model +x = facing.rotateYClockwise()):
    foot plates   y 0..0.6        x -0.4..2.4   z 6.6..9.4
    posts         y 0.6..31.9     x 0..2        z 7..9   (inner posts end y 22.25)
    bottom rail   y 2..3.5        z 7.1..8.9
    panel         y 3.5..21.5     z 7.7..8.3   (off-white)
    mid rail      y 21.5..23      z 7.1..8.9
    sign          y 23..30.5      z 7.3..8.7   (black; the name is painted on it)
    top rail      y 30.5..31.8    z 7.1..8.9
Rails, panel and sign span the whole cell along x and NEVER draw their east/west
end faces: at a joint the neighbour's piece continues them, at a run end the
post (deeper and taller than every one of them) covers the open end. Only posts
(and the foot plates under them) reach the cell's x edges; nothing ends at
y 32 (a block above would z-fight it). Keep the sign numbers in step with
EsiWindscreenSignBlock (SIGN_TOP / SIGN_HEIGHT / SIGN_FRONT) and the renderer.

Run: python3 tools/gen_esi_windscreen.py
"""

import json
import os
import random
import sys

from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from atmo_common import ASSETS, DATA, MOD, write_json, upsert_lang, insert_into_tag, loot_self  # noqa: E402

NAME = "esi_windscreen_sign"
TEX_DIR = os.path.join(ASSETS, "textures/block/esi")
MODEL_DIR = os.path.join(ASSETS, "models/block/esi")
STEEL = "windscreen_steel"
PANEL = "windscreen_panel"
SIGN = "windscreen_sign"

# colours sampled from the photo (shade-corrected)
STEEL_RGB = (112, 116, 121)
PANEL_RGB = (234, 231, 224)
SIGN_RGB = (20, 20, 22)

# frame numbers, model px (see the docstring table)
POST_Z = (7.0, 9.0)
RAIL_Z = (7.1, 8.9)
PANEL_Z = (7.7, 8.3)
SIGN_Z = (7.3, 8.7)
FOOT = dict(x=(-0.4, 2.4), y=(0.0, 0.6), z=(6.6, 9.4))
BOTTOM_RAIL = (2.0, 3.5)
PANEL_Y = (3.5, 21.5)
MID_RAIL = (21.5, 23.0)
SIGN_Y = (23.0, 30.5)
TOP_RAIL = (30.5, 31.8)
POST_TOP = 31.9
INNER_POST_TOP = 22.25  # buried in the mid rail


# ---------------------------------------------------------------------------
# textures
# ---------------------------------------------------------------------------

def noise_tex(name, base, amp, seed, streak=0.0):
    rnd = random.Random(seed)
    im = Image.new("RGBA", (16, 16))
    px = im.load()
    cols = [rnd.uniform(-streak, streak) for _ in range(16)]
    for y in range(16):
        for x in range(16):
            d = rnd.uniform(-amp, amp) + cols[x]
            px[x, y] = tuple(max(0, min(255, int(round(c + d)))) for c in base) + (255,)
    os.makedirs(TEX_DIR, exist_ok=True)
    im.save(os.path.join(TEX_DIR, name + ".png"))


def textures():
    # Satin painted steel: faint vertical brushing, no stripes (uniform from any face).
    noise_tex(STEEL, STEEL_RGB, 2.5, 4401, streak=1.5)
    # Enamel panel: almost flat, a whisper of mottling so it is not a dead fill.
    noise_tex(PANEL, PANEL_RGB, 1.6, 4402)
    noise_tex(SIGN, SIGN_RGB, 1.0, 4403)


def item_icon():
    """Flat inventory icon: grey frame, black sign with a white line, two cream bays."""
    im = Image.new("RGBA", (16, 16), (0, 0, 0, 0))
    px = im.load()
    steel = STEEL_RGB + (255,)
    dark = tuple(int(c * 0.72) for c in STEEL_RGB) + (255,)
    panel = PANEL_RGB + (255,)
    shade = tuple(int(c * 0.86) for c in PANEL_RGB) + (255,)
    sign = SIGN_RGB + (255,)
    white = (235, 235, 235, 255)
    for y in range(1, 15):
        for x in range(1, 15):
            px[x, y] = steel
    for y in range(2, 6):          # sign
        for x in range(2, 14):
            px[x, y] = sign
    for x in range(2, 14):
        px[x, 2] = white if 2 <= x <= 13 else sign
    for x in (3, 4, 5, 7, 8, 9, 10):   # a hint of lettering
        px[x, 4] = white
    for y in range(7, 13):          # two bays
        for x in list(range(2, 7)) + list(range(9, 14)):
            px[x, y] = panel if x not in (6, 13) else shade
    for x in (1, 14, 7, 8):         # feet below the bottom rail
        px[x, 15] = dark
    for y in range(14, 15):
        for x in range(2, 14):
            if x not in (7, 8):
                px[x, y] = (0, 0, 0, 0)
    os.makedirs(os.path.join(ASSETS, "textures/item"), exist_ok=True)
    im.save(os.path.join(ASSETS, "textures/item", NAME + ".png"))


# ---------------------------------------------------------------------------
# models
# ---------------------------------------------------------------------------

def squeeze(a0, a1):
    """A uv window for the span a0..a1 (model px) that stays inside the sprite
    with half a texel to spare - never a sliver against the sprite edge (that
    samples the neighbouring atlas sprite)."""
    lo, hi = min(a0, a1), max(a0, a1)
    w = min(hi - lo, 15.0)
    lo = max(0.5, min(lo, 15.5 - w))
    return lo, lo + w


def face_uv(d, f, t):
    x = squeeze(f[0], t[0])
    z = squeeze(f[2], t[2])
    # vertical: v from the top of the cell (elements are already clipped to one cell)
    yv = squeeze(16 - t[1], 16 - f[1])
    if d in ("up", "down"):
        return [x[0], z[0], x[1], z[1]]
    if d in ("north", "south"):
        return [x[0], yv[0], x[1], yv[1]]
    return [z[0], yv[0], z[1], yv[1]]


def element(name, f, t, tex, faces, cull=None):
    cull = cull or {}
    out = {"name": name, "from": list(f), "to": list(t), "faces": {}}
    for d in faces:
        face = {"uv": [round(v, 4) for v in face_uv(d, f, t)], "texture": "#" + tex}
        if d in cull:
            face["cullface"] = cull[d]
        out["faces"][d] = face
    return out


def box(name, x, y, z, tex, faces, cull=None):
    return element(name, (x[0], y[0], z[0]), (x[1], y[1], z[1]), tex, faces, cull)


ALL = ["north", "south", "east", "west", "up", "down"]
NS = ["north", "south"]


def cell(lo, hi, base):
    """Clip a combined-height span to one cell; None when it misses the cell."""
    a, b = max(lo, base), min(hi, base + 16)
    return None if b <= a else (a - base, b - base)


def post(x0, top, base, foot):
    """A post (+ its foot plate in the lower cell) clipped to the cell at `base`."""
    els = []
    span = cell(FOOT["y"][1], top, base)
    if span:
        faces = ["north", "south", "east", "west"]
        if span[1] < 16 or base == 16:
            faces.append("up")          # the seam at y 16 is buried (both halves continue)
        els.append(box("post", (x0, x0 + 2), span, POST_Z, "steel", faces))
    if foot and base == 0:
        fx = (FOOT["x"][0] + x0, FOOT["x"][1] + x0)
        els.append(box("foot", fx, FOOT["y"], FOOT["z"], "steel", ALL, cull={"down": "down"}))
    return els


def run_piece(name, y, z, tex, faces, base):
    span = cell(y[0], y[1], base)
    if not span:
        return []
    faces = [f for f in faces if not (f == "down" and span[0] == 0 and base == 16)
             and not (f == "up" and span[1] == 16 and base == 0)]
    return [box(name, (0, 16), span, z, tex, faces)]


def model(name, elements):
    write_json(os.path.join(MODEL_DIR, name + ".json"), {
        "parent": "minecraft:block/block",
        "textures": {
            "particle": f"{MOD}:block/esi/{STEEL}",
            "steel": f"{MOD}:block/esi/{STEEL}",
            "panel": f"{MOD}:block/esi/{PANEL}",
            "sign": f"{MOD}:block/esi/{SIGN}",
        },
        "elements": elements,
    })
    return elements


def models():
    out = {}
    lower = []
    lower += post(0, POST_TOP, 0, True)
    lower += run_piece("bottom rail", BOTTOM_RAIL, RAIL_Z, "steel", ["north", "south", "up", "down"], 0)
    lower += run_piece("panel", PANEL_Y, PANEL_Z, "panel", NS, 0)
    out["windscreen_sign_lower"] = model("windscreen_sign_lower", lower)
    out["windscreen_sign_lower_end"] = model("windscreen_sign_lower_end", post(14, POST_TOP, 0, True))

    upper = []
    upper += run_piece("panel", PANEL_Y, PANEL_Z, "panel", NS, 16)
    upper += run_piece("mid rail", MID_RAIL, RAIL_Z, "steel", ["north", "south", "up", "down"], 16)
    upper += run_piece("sign", SIGN_Y, SIGN_Z, "sign", NS, 16)
    upper += run_piece("top rail", TOP_RAIL, RAIL_Z, "steel", ["north", "south", "up", "down"], 16)
    out["windscreen_sign_upper"] = model("windscreen_sign_upper", upper)
    # left post: full height at the run's start, a stub into the mid rail at a joint
    out["windscreen_sign_upper_post"] = model("windscreen_sign_upper_post", post(0, POST_TOP, 16, False))
    out["windscreen_sign_upper_stub"] = model("windscreen_sign_upper_stub", post(0, INNER_POST_TOP, 16, False))
    out["windscreen_sign_upper_end"] = model("windscreen_sign_upper_end", post(14, POST_TOP, 16, False))
    return out


ROT = {"north": 0, "east": 90, "south": 180, "west": 270}


def blockstate():
    parts = []

    def part(model_name, when):
        for facing, y in ROT.items():
            apply = {"model": f"{MOD}:block/esi/{model_name}"}
            if y:
                apply["y"] = y
            parts.append({"when": dict(when, facing=facing), "apply": apply})

    part("windscreen_sign_lower", {"half": "lower"})
    part("windscreen_sign_lower_end", {"half": "lower", "right": "false"})
    part("windscreen_sign_upper", {"half": "upper"})
    part("windscreen_sign_upper_post", {"half": "upper", "left": "false"})
    part("windscreen_sign_upper_stub", {"half": "upper", "left": "true"})
    part("windscreen_sign_upper_end", {"half": "upper", "right": "false"})
    write_json(os.path.join(ASSETS, "blockstates", NAME + ".json"), {"multipart": parts})


# ---------------------------------------------------------------------------
# checks
# ---------------------------------------------------------------------------

PROPS = {"facing": {"north", "east", "south", "west"}, "half": {"lower", "upper"},
         "left": {"true", "false"}, "right": {"true", "false"}}


def faces_of(e):
    f, t = e["from"], e["to"]
    planes = {"west": (0, f[0]), "east": (0, t[0]), "down": (1, f[1]), "up": (1, t[1]),
              "north": (2, f[2]), "south": (2, t[2])}
    out = []
    for d in e["faces"]:
        axis, at = planes[d]
        rect = [(f[i], t[i]) for i in range(3) if i != axis]
        out.append((d, axis, at, rect))
    return out


def verify(all_models):
    problems = []
    with open(os.path.join(ASSETS, "blockstates", NAME + ".json")) as fh:
        bs = json.load(fh)
    for p in bs["multipart"]:
        for k, v in p["when"].items():
            if k not in PROPS or not set(str(v).split("|")) <= PROPS[k]:
                problems.append(f"blockstate condition {k}={v} is not a property value")
        ref = p["apply"]["model"].split(":")[1]
        if not os.path.exists(os.path.join(ASSETS, "models", ref + ".json")):
            problems.append(f"missing model {ref}")
    # Coplanar same-facing faces with overlapping area, across every model that
    # can be drawn together in one cell (same half): those z-fight.
    groups = {
        "lower": ["windscreen_sign_lower", "windscreen_sign_lower_end"],
        "upper_start": ["windscreen_sign_upper", "windscreen_sign_upper_post", "windscreen_sign_upper_end"],
        "upper_joint": ["windscreen_sign_upper", "windscreen_sign_upper_stub", "windscreen_sign_upper_end"],
    }
    for gname, names in groups.items():
        faces = [(n, e["name"], fc) for n in names for e in all_models[n] for fc in faces_of(e)]
        for i in range(len(faces)):
            for j in range(i + 1, len(faces)):
                (_, ea, (da, axa, ata, ra)), (_, eb, (db, axb, atb, rb)) = faces[i], faces[j]
                if da != db or abs(ata - atb) > 1e-6:
                    continue
                if all(min(ra[k][1], rb[k][1]) - max(ra[k][0], rb[k][0]) > 1e-6 for k in range(2)):
                    problems.append(f"{gname}: coplanar {da} faces of '{ea}' and '{eb}' at {ata}")
    # every uv window inside the sprite with half a texel to spare
    for n, els in all_models.items():
        for e in els:
            for d, fc in e["faces"].items():
                u0, v0, u1, v1 = fc["uv"]
                if min(u0, v0, u1, v1) < 0.5 - 1e-6 or max(u0, v0, u1, v1) > 15.5 + 1e-6:
                    problems.append(f"{n} '{e['name']}' {d}: uv {fc['uv']} touches the sprite edge")
                if e["from"][1] < 0 or e["to"][1] > 16:
                    problems.append(f"{n} '{e['name']}' leaves its cell vertically")
    if problems:
        raise SystemExit("verify failed:\n  " + "\n  ".join(problems))


def main():
    textures()
    item_icon()
    all_models = models()
    blockstate()
    write_json(os.path.join(ASSETS, "models/item", NAME + ".json"),
               {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/{NAME}"}})
    loot_self(NAME, condition={"half": "lower"})
    write_json(os.path.join(DATA, MOD, "recipes", NAME + ".json"), {
        "type": "minecraft:crafting_shaped", "category": "building",
        "pattern": ["IBI", "IWI", "IWI"],
        "key": {"I": {"item": "minecraft:iron_ingot"}, "B": {"item": "minecraft:black_dye"},
                "W": {"item": "minecraft:white_concrete"}},
        "result": {"item": f"{MOD}:{NAME}", "count": 3}})
    insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json", [f"{MOD}:{NAME}"])
    upsert_lang({f"block.{MOD}.{NAME}": "ESI Windscreen with Name Sign"})
    verify(all_models)
    print("wrote", NAME, "-", len(all_models), "models")


if __name__ == "__main__":
    main()
