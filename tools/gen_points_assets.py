#!/usr/bin/env python3
"""Assets for the point machine block: the lineside switch control cabinet.

The motor box and blades beside every switch are drawn by the turnout renderer
(client/mtr/points, PR 1526 port); this block is only the controller (throw
time, priority track, hand / redstone throw), so it looks like a NYC relay case:
a grey steel cabinet on a concrete plinth with a roof, a door, a louvre, a
throw lever on the side and an indication lamp that lights while powered.
Textures are authored in model space (auto-UV samples them 1:1).
Also writes blockstate, item model, loot, recipe, lang and the pickaxe tag.

Generated - never hand-edit the outputs. Run from the repo root:
    python3 tools/gen_points_assets.py
"""
import os
import random
import sys

sys.path.insert(0, os.path.dirname(__file__))
import atmo_common as ac  # noqa: E402
import pngtool  # noqa: E402

NAME = "point_machine"


GREY = (104, 110, 106)


def steel(seed, base=GREY, amp=5):
    """Painted steel: fine, tileable grain only (no low-frequency tone)."""
    rnd = random.Random(seed)
    rows = []
    for _ in range(16):
        row = []
        for _ in range(16):
            d = rnd.randint(-amp, amp)
            row.append((base[0] + d, base[1] + d, base[2] + d, 255))
        rows.append(row)
    return rows


def shade(rows, x, v, k):
    r, g, b, a = rows[v][x]
    rows[v][x] = (max(0, min(255, int(r * k))), max(0, min(255, int(g * k))), max(0, min(255, int(b * k))), a)


def door_texture():
    """The cabinet front, in model space: the face spans x 4..12, y 1..13 (v 3..15)."""
    rows = steel(11)
    for v in range(3, 15):  # door edges
        shade(rows, 5, v, 0.62)
        shade(rows, 11, v, 0.62)
    for x in range(5, 12):
        shade(rows, x, 3, 0.62)
        shade(rows, x, 14, 0.62)
    for v in (5, 7, 9):  # louvre slats
        for x in range(7, 10):
            shade(rows, x, v, 0.45)
            shade(rows, x, v + 1, 1.18)
    for v in (10, 11):  # handle
        shade(rows, 10, v, 0.35)
    shade(rows, 10, 12, 1.25)
    return rows


def lamp_texture(lit):
    rnd = random.Random(5 if lit else 6)
    rows = []
    for v in range(16):
        row = []
        for x in range(16):
            if lit:
                c = (255, 214 + rnd.randint(-8, 8), 96, 255)
            else:
                c = (58 + rnd.randint(-4, 4), 44, 30, 255)
            row.append(c)
        rows.append(row)
    return rows


def el(x0, y0, z0, x1, y1, z1, tex, skip=(), lamp=False):
    faces = {}
    for face in ("north", "south", "east", "west", "up", "down"):
        if face in skip:
            continue
        faces[face] = {"texture": tex}
    return {"from": [x0, y0, z0], "to": [x1, y1, z1], "faces": faces}


def model(lamp_tex):
    elements = [
        el(3, 0, 4.5, 13, 1, 12.5, "#plinth"),                        # concrete plinth
        el(4, 1, 6, 12, 13, 11, "#body", skip=("down", "south")),     # cabinet
        el(4, 1, 11, 12, 13, 11.01, "#door", skip=("down", "north", "up", "east", "west")),
        el(3.5, 13, 5.5, 12.5, 14, 11.5, "#roof"),                     # roof
        el(7, 10.5, 11.01, 9, 12, 11.6, "#lamp", skip=("north",)),    # indication lamp
        el(12, 4, 7.5, 12.8, 6, 9.5, "#roof", skip=("west",)),        # lever quadrant
        el(12.8, 5, 8, 13.6, 11, 9, "#roof", skip=("west",)),         # lever
        el(12.6, 11, 7.8, 13.8, 12.6, 9.2, "#grip"),                  # handle
        el(5, 1, 4.8, 7, 2.5, 6, "#roof", skip=("down", "south")),    # conduit into the back
    ]
    return {
        "parent": "minecraft:block/block",
        "textures": {
            "particle": f"{ac.MOD}:block/{NAME}_body",
            "plinth": "minecraft:block/smooth_stone",
            "body": f"{ac.MOD}:block/{NAME}_body",
            "door": f"{ac.MOD}:block/{NAME}_door",
            "roof": f"{ac.MOD}:block/{NAME}_roof",
            "lamp": lamp_tex,
            "grip": "minecraft:block/yellow_concrete",
        },
        "elements": elements,
    }


def main():
    pngtool.write_png(ac.tex_path(NAME + "_body"), steel(3))
    pngtool.write_png(ac.tex_path(NAME + "_roof"), steel(4, (74, 78, 76), 4))
    pngtool.write_png(ac.tex_path(NAME + "_door"), door_texture())
    pngtool.write_png(ac.tex_path(NAME + "_lamp"), lamp_texture(False))
    pngtool.write_png(ac.tex_path(NAME + "_lamp_on"), lamp_texture(True))
    ac.write_json(os.path.join(ac.ASSETS, "models/block", NAME + ".json"), model(f"{ac.MOD}:block/{NAME}_lamp"))
    ac.write_json(os.path.join(ac.ASSETS, "models/block", NAME + "_on.json"), model(f"{ac.MOD}:block/{NAME}_lamp_on"))
    variants = {}
    for facing, y in (("north", 0), ("east", 90), ("south", 180), ("west", 270)):
        for powered in ("false", "true"):
            variant = {"model": f"{ac.MOD}:block/{NAME}" + ("_on" if powered == "true" else "")}
            if y:
                variant["y"] = y
            variants[f"facing={facing},powered={powered}"] = variant
    ac.write_json(os.path.join(ac.ASSETS, "blockstates", NAME + ".json"), {"variants": variants})
    ac.write_json(os.path.join(ac.ASSETS, "models/item", NAME + ".json"), {"parent": f"{ac.MOD}:block/{NAME}"})
    ac.loot_self(NAME)
    ac.write_json(os.path.join(ac.DATA, ac.MOD, "recipes", NAME + ".json"), {
        "type": "minecraft:crafting_shaped",
        "pattern": ["ILI", "IPI"],
        "key": {"I": {"item": "minecraft:iron_ingot"}, "L": {"item": "minecraft:lever"},
                "P": {"item": "minecraft:piston"}},
        "result": {"item": f"{ac.MOD}:{NAME}", "count": 2},
    })
    ac.upsert_lang({f"block.{ac.MOD}.{NAME}": "Point Machine"})
    ac.insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json", [f"{ac.MOD}:{NAME}"])


if __name__ == "__main__":
    main()
