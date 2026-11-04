#!/usr/bin/env python3
"""Item icons for the rail items' modes (2026-10-31 handrail rework).

Every rail item (four subway handrails, six ramp rails) cycles modes by
right-clicking the air — Auto, Run, then each shape — and its icon follows the
mode through the item model predicate ``station_announcer:rail_mode`` (mode /
10, registered in client/rail/RailClient). This writes one 16x16 icon per item
per mode and the item model with its overrides.

Called from gen_stair_assets.py (subway handrails) and gen_ramp_rail_assets.py
(ramp rails); run on its own to redo just the icons:
    python3 tools/gen_rail_icons.py

Side views climb to the RIGHT; corners are seen from above, entering from the
bottom edge. Auto = the whole profile plus a small "A"; Run = a dotted rail
between a green start and an orange end.
"""

import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pngtool
import pixel_kit as pk

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS = os.path.join(HERE, "..", "src", "main", "resources", "assets", "station_announcer")
MOD = "station_announcer"

CLEAR = (0, 0, 0, 0)
STEEL = ((214, 217, 220, 255), (170, 173, 176, 255), (120, 123, 126, 255))
MSD = ((240, 240, 246, 255), (223, 223, 233, 255), (176, 176, 188, 255))
GLASS = (196, 232, 244, 200)
WALL = (96, 98, 102, 255)
START = (92, 200, 92, 255)
END = (236, 150, 40, 255)
BADGE = (250, 214, 64, 255)
INK = (24, 24, 28, 255)

SUBWAY_MODES = ["auto", "run", "flat", "slope", "slope_bottom", "slope_top", "corner_left", "corner_right"]
RAMP_MODES = ["auto", "run", "flat", "start", "slope", "end", "corner_outer", "corner_inner"]

SUBWAY = {f"subway_handrail_{s}": s for s in ("standing", "wall", "double", "floating")}
RAMP = {"ramp_handrail_standing": "standing", "ramp_handrail_wall": "wall",
        "ramp_handrail_double": "double", "ramp_handrail_floating": "floating",
        "ramp_railing_glass": "glass", "ramp_railing_pickets": "pickets"}


# ------------------------------------------------------------ side-view paths
# a path maps x -> top row of the rail (None = no rail in that column)

def flat(y):
    return lambda x: y


def climb(x0, y0, x1, y1):
    """Straight climb from (x0, y0) to (x1, y1), flat outside it."""
    def f(x):
        if x <= x0:
            return y0
        if x >= x1:
            return y1
        return round(y0 + (y1 - y0) * (x - x0) / (x1 - x0))
    return f


def clip(path, x0, x1):
    return lambda x: path(x) if x0 <= x < x1 else None


SUBWAY_PATHS = {
    "flat": flat(6),
    "slope": climb(0, 13, 15, 1),
    "slope_bottom": climb(7, 11, 15, 3),
    "slope_top": climb(0, 11, 8, 3),
    "auto": climb(4, 11, 11, 4),
    "run": flat(7),
}
RAMP_PATHS = {
    "flat": flat(6),
    "slope": climb(0, 9, 15, 4),
    "start": clip(climb(7, 9, 15, 6), 2, 16),
    "end": clip(climb(0, 9, 8, 6), 0, 14),
    "auto": climb(3, 9, 12, 5),
    "run": flat(7),
}


def side_icon(kind, path, colours, ends=()):
    """Rail along ``path`` dressed for its style; ``ends`` = x of terminal posts."""
    rows = pk.canvas(16, 16, CLEAR)
    lit, mid, dark = colours
    cols = [x for x in range(16) if path(x) is not None]

    def ground(x):
        return min(15, path(x) + 9)

    def rail(dy=0, thick=2):
        for x in cols:
            y = path(x) + dy
            for t in range(thick):
                if 0 <= y + t < 16:
                    rows[y + t][x] = lit if t == 0 else (mid if t < thick - 1 or thick == 2 else dark)

    def post(x, top_dy=2):
        if path(x) is None:
            return
        for y in range(path(x) + top_dy, ground(x)):
            rows[y][x] = mid
            if x + 1 < 16:
                rows[y][x + 1] = dark
        pk.rect(rows, x - 1, ground(x), x + 3, ground(x) + 1, dark)

    if kind == "glass":
        for x in cols:
            for y in range(path(x) + 2, ground(x)):
                rows[y][x] = GLASS
        for x in cols:
            rows[ground(x)][x] = dark
    if kind == "pickets":
        for x in cols:
            rows[min(15, path(x) + 7)][x] = mid
            if x % 3 == 1:
                for y in range(path(x) + 2, min(15, path(x) + 7)):
                    rows[y][x] = mid
    if kind == "double":
        rail(4, 2)
    rail(0, 3 if kind == "floating" else 2)
    if kind == "standing":
        for x in (3, 11):
            if x in cols:
                post(x)
    if kind == "double":
        x = cols[len(cols) // 2]
        post(x, 6)
    if kind == "wall":
        for x in (4, 11):
            if x in cols:
                y = path(x) + 2
                rows[y][x] = mid
                pk.rect(rows, x - 1, y + 1, x + 2, y + 2, dark)
    for x in ends:
        if path(x) is None:
            continue
        if kind in ("glass", "pickets"):
            pk.rect(rows, x, path(x) - 1, x + 2, ground(x) + 1, dark)
        else:
            post(x, 0)
    return rows


def corner_icon(kind, legs, colours, posts=()):
    """Top view: ``legs`` are (x0, y0, x1, y1) rectangles of rail."""
    rows = pk.canvas(16, 16, CLEAR)
    lit, mid, dark = colours
    if kind == "wall":
        pk.rect(rows, 0, 0, 16, 2, WALL)
        pk.rect(rows, 0, 0, 2, 16, WALL)
    for (x0, y0, x1, y1) in legs:
        pk.rect(rows, x0, y0, x1, y1, mid)
        # lit edge on the top / left of each leg
        if x1 - x0 > y1 - y0:
            pk.rect(rows, x0, y0, x1, y0 + 1, lit)
        else:
            pk.rect(rows, x0, y0, x0 + 1, y1, lit)
    for (x, y) in posts:
        pk.rect(rows, x - 1, y - 1, x + 2, y + 2, dark)
    if kind == "glass":
        for (x0, y0, x1, y1) in legs:
            if x1 - x0 > y1 - y0:
                pk.rect(rows, x0, y1, x1, y1 + 1, GLASS)
            else:
                pk.rect(rows, x1, y0, x1 + 1, y1, GLASS)
    return rows


def subway_corner(kind, left):
    if kind == "wall":
        # the wall corner hugs two walls: along the top wall, then down the left
        legs = [(3, 3, 16, 5), (3, 5, 5, 16)]
        icon = corner_icon(kind, legs, STEEL)
        return icon if left else pk.mirror_x(icon)
    if kind == "double":
        legs = [(5, 3, 7, 16), (0, 3, 5, 5), (10, 10, 12, 16), (0, 10, 10, 12)]
        icon = corner_icon(kind, legs, STEEL, posts=[(8, 8)])
    else:
        legs = [(7, 7, 9, 16), (0, 7, 7, 9)]
        icon = corner_icon(kind, legs, STEEL, posts=[(8, 8)] if kind == "standing" else ())
    return icon if left else pk.mirror_x(icon)


def ramp_corner(kind, outer):
    colours = MSD if kind in ("glass", "pickets") else STEEL
    if kind == "double":
        legs = ([(3, 3, 5, 16), (5, 3, 16, 5), (9, 9, 11, 16), (11, 9, 16, 11)] if outer
                else [(3, 11, 5, 16), (0, 11, 3, 13), (9, 5, 11, 16), (0, 5, 9, 7)])
        return corner_icon(kind, legs, colours)
    legs = [(3, 3, 5, 16), (5, 3, 16, 5)] if outer else [(3, 11, 5, 16), (0, 11, 3, 13)]
    post = (4, 4) if outer else (4, 12)
    return corner_icon(kind, legs, colours, posts=[post] if kind in ("standing", "glass", "pickets") else ())


def badge_auto(rows):
    pk.rect(rows, 11, 10, 16, 16, INK)
    pk.text(rows, 12, 10, "A", BADGE)


def mark_run(rows, path):
    # dots along a dashed rail: start green, end orange
    for x in range(16):
        if x % 3 == 2:
            for y in range(16):
                if rows[y][x] != CLEAR and y < path(x) + 3:
                    rows[y][x] = CLEAR
    y = path(1)
    pk.rect(rows, 0, y - 1, 3, y + 3, START)
    y = path(14)
    pk.rect(rows, 13, y - 1, 16, y + 3, END)


def subway_icon(kind, mode):
    if mode in ("corner_left", "corner_right"):
        return subway_corner(kind, mode == "corner_left")
    path = SUBWAY_PATHS[mode]
    ends = ()
    rows = side_icon(kind, path, STEEL, ends)
    if mode == "auto":
        badge_auto(rows)
    if mode == "run":
        mark_run(rows, path)
    return rows


def ramp_icon(kind, mode):
    colours = MSD if kind in ("glass", "pickets") else STEEL
    if mode in ("corner_outer", "corner_inner"):
        return ramp_corner(kind, mode == "corner_outer")
    path = RAMP_PATHS[mode]
    ends = {"start": (2,), "end": (12,)}.get(mode, ())
    rows = side_icon(kind, path, colours, ends)
    if mode == "auto":
        badge_auto(rows)
    if mode == "run":
        mark_run(rows, path)
    return rows


def write_json(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as fh:
        json.dump(obj, fh, indent=2)
        fh.write("\n")


def write_item(block, kind, modes, draw):
    """Icons + item model: the base model is Auto, each later mode an override."""
    overrides = []
    for k, mode in enumerate(modes):
        name = block if k == 0 else f"{block}__{mode}"
        pngtool.write_png(os.path.join(ASSETS, f"textures/item/{name}.png"), draw(kind, mode))
        if k > 0:
            write_json(os.path.join(ASSETS, f"models/item/{name}.json"),
                       {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/{name}"}})
            overrides.append({"predicate": {f"{MOD}:rail_mode": round((k - 0.5) / 10, 3)},
                              "model": f"{MOD}:item/{name}"})
    write_json(os.path.join(ASSETS, f"models/item/{block}.json"),
               {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/{block}"},
                "overrides": overrides})


def write_subway():
    for block, kind in SUBWAY.items():
        write_item(block, kind, SUBWAY_MODES, subway_icon)


def write_ramp():
    for block, kind in RAMP.items():
        write_item(block, kind, RAMP_MODES, ramp_icon)


def contact_sheet(path):
    """All icons, 8x scaled, one row per item (for checking by eye)."""
    rows_out = []
    items = [(b, k, SUBWAY_MODES, subway_icon) for b, k in SUBWAY.items()] + \
            [(b, k, RAMP_MODES, ramp_icon) for b, k in RAMP.items()]
    scale, pad = 6, 2
    w = 8 * (16 * scale + pad) + pad
    h = len(items) * (16 * scale + pad) + pad
    sheet = pk.canvas(w, h, (60, 64, 72, 255))
    for r, (block, kind, modes, draw) in enumerate(items):
        for c, mode in enumerate(modes):
            icon = draw(kind, mode)
            ox, oy = pad + c * (16 * scale + pad), pad + r * (16 * scale + pad)
            for y in range(16):
                for x in range(16):
                    px = icon[y][x]
                    if px[3]:
                        pk.rect(sheet, ox + x * scale, oy + y * scale, ox + (x + 1) * scale, oy + (y + 1) * scale, px)
    pngtool.write_png(path, sheet)


if __name__ == "__main__":
    write_subway()
    write_ramp()
    if len(sys.argv) > 1:
        contact_sheet(sys.argv[1])
    print("rail icons: %d items x 8 modes" % (len(SUBWAY) + len(RAMP)))
