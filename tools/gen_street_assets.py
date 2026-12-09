#!/usr/bin/env python3
"""Map+ streets (2026-12-08): Street Namer item icon + model, recipe, lang.
Behaviour is Java (mtraddon/dispatch/Streets, StreetNamerItem; client StreetsClient,
StreetNamerScreen). Lang is upserted, idempotent.

Run from anywhere:  python3 tools/gen_street_assets.py
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pngtool
import pixel_kit as pk
import atmo_common as common

ASSETS = common.ASSETS
DATA = common.DATA
MOD = common.MOD

LANG = {
    "item.station_announcer.street_namer": "Street Namer",
    "place_category.station_announcer.water": "Water",
    "tooltip.station_announcer.street_namer.points": "%s points clicked",
    "tooltip.station_announcer.street_namer.use": "Right-click blocks along a road (sneak-click takes the last point back)",
    "tooltip.station_announcer.street_namer.name": "Right-click the air to name it for Map+ · sneak-right-click the air to clear",
    "tooltip.station_announcer.street_namer.edit": "With no points: right-click the air beside a named street to rename or remove it",
    "msg.station_announcer.streets.not_allowed": "Only creative players and operators can name streets",
    "msg.station_announcer.streets.first": "Point %s — keep clicking along the road",
    "msg.station_announcer.streets.point": "Point %s — right-click the air to name the street",
    "msg.station_announcer.streets.undo": "%s points left",
    "msg.station_announcer.streets.full": "A street takes at most %s points — name this one and start the next",
    "msg.station_announcer.streets.cleared": "Points cleared",
    "msg.station_announcer.streets.hint": "Click blocks along a road, then right-click the air to name it",
    "msg.station_announcer.streets.too_few": "Click at least two points along the street",
    "msg.station_announcer.streets.bad_name": "Give the street a name",
    "msg.station_announcer.streets.saved": "%s is on the map",
    "msg.station_announcer.streets.removed": "Removed %s from the map",
}

CLEAR = (0, 0, 0, 0)
POST = (96, 98, 104, 255)
POST_DARK = (62, 64, 70, 255)
SIGN = (34, 120, 64, 255)        # green street-name blade
SIGN_DARK = (22, 84, 44, 255)
WHITE = (236, 240, 236, 255)
ROAD = (70, 70, 74, 255)
LANE = (240, 200, 60, 255)


def icon():
    rows = pk.canvas(16, 16, CLEAR)
    # a strip of road along the bottom with a dashed centre line
    pk.rect(rows, 0, 13, 15, 15, ROAD)
    for x in range(1, 16, 4):
        rows[14][x] = LANE
        if x + 1 < 16:
            rows[14][x + 1] = LANE
    # the street-name post
    for y in range(3, 13):
        rows[y][7] = POST
        rows[y][8] = POST_DARK
    # two crossed name blades (green, white lettering dots)
    pk.rect(rows, 1, 2, 14, 4, SIGN)
    for x in range(1, 15):
        rows[4][x] = SIGN_DARK
    for x in range(3, 13, 2):
        rows[3][x] = WHITE
    pk.rect(rows, 4, 6, 11, 7, SIGN)
    for x in range(5, 11, 2):
        rows[6][x] = WHITE
    return rows


def main():
    item = "street_namer"
    pngtool.write_png(os.path.join(ASSETS, f"textures/item/{item}.png"), icon())
    common.write_json(os.path.join(ASSETS, f"models/item/{item}.json"),
                      {"parent": "minecraft:item/handheld", "textures": {"layer0": f"{MOD}:item/{item}"}})
    common.write_json(os.path.join(DATA, MOD, f"recipes/{item}.json"), {
        "type": "minecraft:crafting_shaped",
        "category": "tools",
        "key": {"G": {"item": "minecraft:green_dye"}, "S": {"item": "minecraft:stick"}, "P": {"item": "minecraft:paper"}},
        "pattern": ["PGP", " S ", " S "],
        "result": {"item": f"{MOD}:{item}", "count": 1},
    })
    common.upsert_lang(LANG)
    print("street assets written")


if __name__ == "__main__":
    main()
