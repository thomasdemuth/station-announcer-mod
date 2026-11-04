#!/usr/bin/env python3
"""Station light corner — an L-turn for the MTR London Underground addon's
"Station Light" (londonunderground:station_light), so a run of those ceiling
strip lights can turn 90 degrees.

The LU light (MIT, read from its 2.2.4 jar) is two metal rails at x 6..6.5 and
9.5..10, y 14.5..16, with a white lamp strip x 6.5..9.5, y 15..16 between them,
running the whole block along z (facing=false) or x (facing=true, y=90). Light
level 15. This corner uses the same cross-section, so its arms butt straight
onto LU lights in the neighbouring cells.

The model is authored with arms NORTH and EAST; the blockstate turns it by
FACING (north 0 / east 90 / south 180 / west 270), so FACING = the first arm and
the second arm is FACING turned clockwise (StationLightCornerBlock agrees).

Textures are our own (plain greys like the LU metal, pure white lamp) so the
block does not depend on the LU addon being installed.

Generated — never hand-edit the outputs; re-run this script.
"""

import os
import random
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from atmo_common import ASSETS, MOD, write_json, tex_path, upsert_lang, insert_into_tag, loot_self, item_block  # noqa: E402
from pngtool import write_png  # noqa: E402

NAME = "station_light_corner"
METAL = "station_light_metal"
LAMP = "station_light_lamp"

# Vertical faces sample this band of the texture (interior rows, so a thin
# 1.5 px face never samples the sprite edge and bleeds a neighbouring sprite).
V0, V1 = 7.0, 8.5


def textures():
    rnd = random.Random(1729)
    rows = []
    for y in range(16):
        row = []
        for x in range(16):
            g = 196 + int(8 * (1 - abs(y - 7.5) / 7.5)) + rnd.randint(-3, 3)
            row.append((g, g, g, 255))
        rows.append(row)
    write_png(tex_path(METAL), rows)
    write_png(tex_path(LAMP), [[(255, 255, 255, 255)] * 16 for _ in range(16)])


def face_uv(direction, f, t):
    """Auto-UV-like coordinates, with vertical faces pinned to the V0..V1 band."""
    x0, y0, z0 = f
    x1, y1, z1 = t
    if direction in ("up", "down"):
        return [x0, z0, x1, z1]
    if direction in ("north", "south"):
        return [x0, V0, x1, V1]
    return [z0, V0, z1, V1]


def element(name, f, t, tex, faces, shade=True, cull=None):
    cull = cull or {}
    out = {"name": name, "from": f, "to": t, "faces": {}}
    if not shade:
        out["shade"] = False
    for d in faces:
        face = {"uv": face_uv(d, f, t), "texture": "#" + tex}
        if d in cull:
            face["cullface"] = cull[d]
        out["faces"][d] = face
    return out


def model():
    # Faces buried against another element of this model are left out
    # (no coplanar pairs facing the same way anywhere).
    els = [
        # Outer rail: down the north arm's west side, round the outside corner.
        element("outer rail N", [6, 14.5, 0], [6.5, 16, 10], "metal",
                ["north", "south", "east", "west", "up", "down"], cull={"north": "north"}),
        element("outer rail E", [6.5, 14.5, 9.5], [16, 16, 10], "metal",
                ["north", "south", "east", "up", "down"], cull={"east": "east"}),
        # Inner rail: the north arm's east side, then the east arm's north side.
        element("inner rail N", [9.5, 14.5, 0], [10, 16, 6.5], "metal",
                ["north", "south", "east", "west", "up", "down"], cull={"north": "north"}),
        element("inner rail E", [10, 14.5, 6], [16, 16, 6.5], "metal",
                ["north", "south", "east", "up", "down"], cull={"east": "east"}),
        # Lamp strip, two pieces meeting at the bend.
        element("lamp N", [6.5, 15, 0], [9.5, 16, 6.5], "light",
                ["north", "up", "down"], shade=False, cull={"north": "north"}),
        element("lamp E", [6.5, 15, 6.5], [16, 16, 9.5], "light",
                ["east", "up", "down"], shade=False, cull={"east": "east"}),
    ]
    write_json(os.path.join(ASSETS, "models/block", NAME + ".json"), {
        "parent": "minecraft:block/block",
        "textures": {
            "particle": f"{MOD}:block/{METAL}",
            "metal": f"{MOD}:block/{METAL}",
            "light": f"{MOD}:block/{LAMP}",
        },
        "elements": els,
    })


def blockstate():
    rot = {"north": 0, "east": 90, "south": 180, "west": 270}
    variants = {}
    for facing, y in rot.items():
        v = {"model": f"{MOD}:block/{NAME}"}
        if y:
            v["y"] = y
        variants[f"facing={facing}"] = v
    write_json(os.path.join(ASSETS, "blockstates", NAME + ".json"), {"variants": variants})


def main():
    textures()
    model()
    blockstate()
    item_block(NAME)
    loot_self(NAME)
    insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json", [f"{MOD}:{NAME}"])
    upsert_lang({f"block.{MOD}.{NAME}": "Station Light Corner"})
    print("wrote", NAME)


if __name__ == "__main__":
    main()
