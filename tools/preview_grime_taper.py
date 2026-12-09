#!/usr/bin/env python3
"""Offline previews of grime decal runs/patches, read straight from the
generated blockstates + textures on disk (so it shows exactly what the game
would pick). Flat, unfolded views: a floor seen from above with the north
wall folded up above it, or a ceiling seen from below with the wall below.

    python3 tools/preview_grime_taper.py OUT_PREFIX [--no-runs]

writes OUT_PREFIX_wallbase.png, _ceiling.png, _floor.png. --no-runs ignores
the run_* properties (what the old blockstates saw: no taper information).

Multipart pick: like vanilla, every selector draws from a Random seeded by the
position alone, so equal-total lists pick the same index (the generator
decorrelates them). The pick here is a stand-in hash, not vanilla's exact
sequence - it shows the same kind of variety, not the same cells.
"""
import json
import os
import random
import zlib
import sys

import numpy as np
from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "src/main/resources/assets/station_announcer")
PX = 128                   # screen px per block
HORIZ = ["north", "east", "south", "west"]
OFFS = {"north": (0, -1), "east": (1, 0), "south": (0, 1), "west": (-1, 0)}
OPP = {"north": "south", "south": "north", "east": "west", "west": "east"}
_cache = {}


def tex(path):
    if path not in _cache:
        ns, p = path.split(":")
        im = Image.open(os.path.join(ASSETS, "textures", p + ".png")).convert("RGBA")
        _cache[path] = np.asarray(im, dtype=float)
    return _cache[path]


def model_tex(model):
    ns, p = model.split(":")
    with open(os.path.join(ASSETS, "models", p + ".json")) as f:
        m = json.load(f)
    el = m["elements"][0]
    face = next(iter(el["faces"].values()))
    uv = face["uv"]
    mirrored = uv[0] > uv[2]
    return tex(m["textures"]["d"]), mirrored


def background(name, tint=1.0):
    im = Image.open(os.path.join(ASSETS, "textures/block", name + ".png")).convert("RGB").resize((PX, PX), Image.NEAREST)
    return np.asarray(im, dtype=float) * tint


def matches(when, state):
    for k, v in when.items():
        if str(state.get(k, "__missing__")) not in v.split("|"):
            return False
    return True


def pick(block, state, pos):
    with open(os.path.join(ASSETS, "blockstates", block + ".json")) as f:
        bs = json.load(f)
    out = []
    seed = zlib.crc32(repr((pos, block)).encode())
    for p in bs["multipart"]:
        if not matches(p["when"], state):
            continue
        lst = p["apply"] if isinstance(p["apply"], list) else [p["apply"]]
        rng = random.Random(seed)
        tot = sum(e.get("weight", 1) for e in lst)
        r = rng.random() * tot
        for e in lst:
            r -= e.get("weight", 1)
            if r <= 0:
                break
        out.append(e)
    return out


def face_of(model):
    name = model.split("/")[-1]
    for k in ("floor", "ceiling", "wall", "sheet"):
        if f"_{k}" in name:
            return k
    return "?"


def world_image(entry):
    """The decal as it lies in the world: floor/ceiling -> seen from ABOVE
    (row 0 north, col 0 west); wall (north wall only here) -> seen from the
    south (row 0 top, col 0 west)."""
    t, mirrored = model_tex(entry["model"])
    if mirrored:
        t = t[:, ::-1]
    k = entry.get("y", 0) // 90
    return t, k


def comp(dst, rgba):
    a = rgba[..., 3:4] / 255.0
    dst[:] = rgba[..., :3] * a + dst * (1 - a)


def up(a):
    return np.asarray(Image.fromarray(a.astype(np.uint8)).resize((PX, PX), Image.NEAREST), dtype=float)


def runs_for(cells, pos, block):
    """Python mirror of GrimeDecalBlock.Tapered.withRuns."""
    me = cells[pos][1]
    out = {}
    for d in HORIZ:
        dx, dz = OFFS[d]
        n = (pos[0] + dx, pos[1], pos[2] + dz)
        ok = False
        if n in cells and cells[n][0] == block:
            other = cells[n][1]
            ok = True
            anyf = False
            for f in HORIZ + ["up", "down"]:
                if f in (d, OPP[d]):
                    continue
                a, b = me.get(f) == "true", other.get(f) == "true"
                if a != b:
                    ok = False
                anyf |= a
            ok = ok and anyf
        out["run_" + d] = "on" if ok else "end"
    return out


def full_state(faces):
    s = {f: "false" for f in HORIZ + ["up", "down"]}
    for f in faces:
        s[f] = "true"
    return s


def render_rows(cells, view, w, d, h, use_runs):
    """view 'floor': floor (w x d, z 0..d-1 from the north wall) below a wall
    of h rows. view 'ceiling': wall h rows below... ceiling seen from below
    above it (z 0 next to the wall at the bottom of the ceiling area)."""
    states = {}
    for pos, (block, faces) in cells.items():
        s = full_state(faces)
        cells[pos] = (block, s)
    for pos, (block, s) in cells.items():
        st = dict(s)
        if use_runs:
            st.update(runs_for(cells, pos, block))
        states[pos] = (block, st)
    W, H = w * PX, (d + h) * PX
    img = np.zeros((H, W, 3))
    wall_bg = background("subway_tile_white", 0.93)
    floor_bg = background("platform_tile_floor_clean_top_0")
    for x in range(w):
        for r in range(h + d):
            is_wall = r < h if view == "floor" else r >= d
            img[r * PX:(r + 1) * PX, x * PX:(x + 1) * PX] = wall_bg if is_wall else floor_bg
    for pos, (block, st) in states.items():
        x, y, z = pos
        for e in pick(block, st, pos):
            kind = face_of(e["model"])
            t, k = world_image(e)
            if view == "floor" and kind == "floor" and y == 0:
                a = np.rot90(t, -k, axes=(0, 1))
                r0 = h + z
            elif view == "floor" and kind == "wall" and z == 0 and st["north"] == "true" and e.get("y", 0) == 0:
                a = t
                r0 = h - 1 - y
            elif view == "ceiling" and kind == "ceiling" and y == h - 1:
                a = np.rot90(t, -k, axes=(0, 1))[::-1]        # seen from below, north (wall) at the bottom
                r0 = d - 1 - z
            elif view == "ceiling" and kind == "wall" and z == 0 and st["north"] == "true" and e.get("y", 0) == 0:
                a = t
                r0 = d + (h - 1 - y)
            else:
                continue
            sl = img[r0 * PX:(r0 + 1) * PX, x * PX:(x + 1) * PX]
            comp(sl, up(a))
    # thin fold line between wall and floor/ceiling
    fold = h * PX if view == "floor" else d * PX
    img[fold - 1:fold + 1] *= 0.55
    return Image.fromarray(np.clip(img, 0, 255).astype(np.uint8))


def scene_wallbase():
    # 7 wide: a 5-cell wall-base run x 1..5 (floor + north wall), a ragged floor
    # spread in front of it, and a lone cell further out
    cells = {}
    for x in range(1, 6):
        cells[(x, 0, 0)] = ("grime_dust", ["down", "north"])
    for x, z in ((2, 1), (3, 1), (4, 1), (3, 2), (6, 3)):
        cells[(x, 0, z)] = ("grime_dust", ["down"])
    return cells, ("floor", 8, 4, 2)


def scene_ceiling():
    cells = {}
    for x in range(1, 6):
        cells[(x, 2, 0)] = ("grime_soot", ["up", "north"])
    for x, z in ((1, 1), (2, 1), (3, 1), (4, 1), (2, 2), (3, 2), (6, 2)):
        cells[(x, 2, z)] = ("grime_soot", ["up"])
    for x in range(2, 5):
        cells[(x, 1, 0)] = ("grime_soot", ["north"])
    return cells, ("ceiling", 8, 4, 3)


def scene_floor():
    cells = {}
    rng = random.Random(5)
    soot = {(2, 1), (3, 1), (4, 1), (1, 2), (2, 2), (3, 2), (4, 2), (5, 2), (2, 3), (3, 3), (4, 3), (3, 4), (6, 3)}
    for x, z in soot:
        cells[(x, 0, z)] = ("grime_soot", ["down"])
    dust = {(8, 4), (9, 4), (8, 5), (9, 5), (10, 5), (9, 6), (11, 2)}
    for x, z in dust:
        cells[(x, 0, z)] = ("grime_dust", ["down"])
    return cells, ("floor", 13, 8, 0)


def main():
    prefix = sys.argv[1]
    use_runs = "--no-runs" not in sys.argv
    for name, fn in (("wallbase", scene_wallbase), ("ceiling", scene_ceiling), ("floor", scene_floor)):
        cells, (view, w, d, h) = fn()
        im = render_rows(cells, view, w, d, h, use_runs)
        im.save(f"{prefix}_{name}.png")
        print(f"{prefix}_{name}.png")


if __name__ == "__main__":
    main()
