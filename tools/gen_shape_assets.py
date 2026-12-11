#!/usr/bin/env python3
"""Shape Block (2026-12-09, free-form phase 3): item icon + item model + loot table + lang.
The block has NO blockstate / block model file: its one state is drawn in code
(client/shape/FreeShapeModel, registered with a BlockStateResolver). Behaviour is Java
(block/shape/*). Lang is upserted, idempotent.

Run from anywhere:  python3 tools/gen_shape_assets.py
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pngtool
import pixel_kit as pk
import atmo_common as common

ASSETS = common.ASSETS
MOD = common.MOD
DATA = os.path.join(os.path.dirname(os.path.dirname(ASSETS)), "data", MOD)

LANG = {
    "block.station_announcer.shape_block": "Shape Block",
    "tooltip.station_announcer.shape_block.carries": "Carries a shape in %s: placing it pastes a copy",
    "tooltip.station_announcer.shape_block.edit": "Shape Wand: fill and carve it in 3D. MTR brush: quick cross-section editor",
    "tooltip.station_announcer.shape_block.turn": "Sneak + brush: quarter turn",
    "tooltip.station_announcer.shape_block.copy": "Pick block copies a shape; placed on a solid block it takes that texture",
    "msg.station_announcer.shape.turned": "Turned a quarter turn",
    "msg.station_announcer.shape.pick": "Right-click the block whose texture this shape should wear",
    "msg.station_announcer.shape.material": "Texture: %s",
    "item.station_announcer.shape_wand": "Shape Wand",
    "tooltip.station_announcer.shape_wand.corners": "Right-click to select in pixels: a box, a flat face or an outline",
    "tooltip.station_announcer.shape_wand.menu": "Right-click the air: menu (fill, carve, paint, undo). Sneak + right-click the air: next mode",
    "tooltip.station_announcer.shape_wand.texture": "Sneak + right-click a block: use its texture",
    "msg.station_announcer.shape.corner": "First corner set: right-click the opposite corner",
    "msg.station_announcer.shape.not_allowed": "Only creative players and operators can use the Shape Wand",
    "msg.station_announcer.shape.too_big": "Selection too big (at most %s blocks a side)",
    "msg.station_announcer.shape.edited": "Changed %s blocks",
    "msg.station_announcer.shape.edited_skipped": "Changed %s blocks, left %s alone (not air, a solid block or a shape)",
    "msg.station_announcer.shape.nothing_to_undo": "Nothing to undo",
    "msg.station_announcer.shape.nothing": "Nothing to change there",
    "msg.station_announcer.shape.no_face": "Only solid blocks and shapes have a face to take",
    "msg.station_announcer.shape.mode": "Shape Wand: %s",
    "msg.station_announcer.shape.point": "Point %s set",
    "msg.station_announcer.shape.undone": "Undone (%s blocks)",
    "item.station_announcer.copy_tool": "Copy Tool",
    "tooltip.station_announcer.copy_tool.copy": "Right-click two corner blocks, then Copy: blocks, shapes, contents and nudges",
    "tooltip.station_announcer.copy_tool.paste": "Paste: right-click where it goes. On a curve: right-click points, then Build",
    "tooltip.station_announcer.copy_tool.menu": "Right-click the air: menu (turn, mirror, undo). Sneak + right-click the air: next mode",
    "block.station_announcer.combo_block": "Combined Block",
    "msg.station_announcer.combo.added": "%s things share this block now (left-click takes one out)",
    "msg.station_announcer.combo.removed": "Took out %s (%s left)",
    "msg.station_announcer.combo.full": "This block is full (%s things)",
    "msg.station_announcer.copy.copied": "Copied %s × %s × %s blocks (%s not empty)",
    "msg.station_announcer.copy.empty": "Copy something first",
    "msg.station_announcer.copy.no_curve": "A curve needs at least two points",
    "msg.station_announcer.copy.too_big": "Too big: a copy is at most %s blocks a side, a curve %s blocks long",
    "msg.station_announcer.copy.mode": "Copy Tool: %s",
}

CLEAR = (0, 0, 0, 0)
LIGHT = (214, 216, 222, 255)
MID = (168, 171, 180, 255)
DARK = (112, 116, 126, 255)
EDGE = (64, 67, 76, 255)
PAINT = (232, 176, 56, 255)


def icon():
    """A stepped (pixelated) diagonal profile, lit from the top left, with one painted pixel."""
    rows = pk.canvas(16, 16, CLEAR)
    for step in range(4):
        x0 = 1 + step * 3
        y0 = 2 + step * 3
        for y in range(y0, 15):
            for x in range(x0, x0 + 3):
                rows[y][x] = MID
        for x in range(x0, x0 + 3):
            rows[y0][x] = LIGHT
        for y in range(y0, min(15, y0 + 3)):
            rows[y][x0 + 2] = DARK if step < 3 else MID
    for y in range(11, 15):
        rows[y][13] = DARK
    for x in range(1, 14):
        rows[14][x] = EDGE
    rows[4][10] = PAINT
    rows[4][11] = PAINT
    rows[5][10] = PAINT
    rows[5][11] = PAINT
    return rows


def wand_icon():
    """A rod with a dotted selection box at its tip."""
    rows = pk.canvas(16, 16, CLEAR)
    for i in range(8):
        rows[14 - i][1 + i] = DARK
        rows[13 - i][1 + i] = MID
    for i in range(9, 15, 2):
        rows[1][i] = PAINT
        rows[7][i] = PAINT
        rows[i - 8][8] = PAINT
        rows[i - 8][14] = PAINT
    rows[7][14] = PAINT
    rows[1][8] = PAINT
    pk.rect(rows, 10, 3, 12, 5, LIGHT)
    return rows


def copy_icon():
    """Two overlapping sheets (copy) over a curved dotted line."""
    rows = pk.canvas(16, 16, CLEAR)
    pk.rect(rows, 2, 1, 9, 8, DARK)
    pk.rect(rows, 3, 2, 8, 7, MID)
    pk.rect(rows, 6, 4, 13, 11, EDGE)
    pk.rect(rows, 7, 5, 12, 10, LIGHT)
    for x, y in ((1, 14), (3, 13), (5, 13), (7, 14), (9, 14), (11, 13), (13, 13), (14, 12)):
        rows[y][x] = PAINT
    return rows


def main():
    pngtool.write_png(os.path.join(ASSETS, "textures/item/copy_tool.png"), copy_icon())
    common.write_json(os.path.join(ASSETS, "models/item/copy_tool.json"),
                      {"parent": "minecraft:item/handheld", "textures": {"layer0": f"{MOD}:item/copy_tool"}})
    pngtool.write_png(os.path.join(ASSETS, "textures/item/shape_wand.png"), wand_icon())
    common.write_json(os.path.join(ASSETS, "models/item/shape_wand.json"),
                      {"parent": "minecraft:item/handheld", "textures": {"layer0": f"{MOD}:item/shape_wand"}})
    name = "shape_block"
    pngtool.write_png(os.path.join(ASSETS, f"textures/item/{name}.png"), icon())
    common.write_json(os.path.join(ASSETS, f"models/item/{name}.json"),
                      {"parent": "minecraft:item/generated", "textures": {"layer0": f"{MOD}:item/{name}"}})
    common.write_json(os.path.join(DATA, f"loot_tables/blocks/{name}.json"), {
        "type": "minecraft:block",
        "pools": [{
            "rolls": 1,
            "entries": [{"type": "minecraft:item", "name": f"{MOD}:{name}"}],
            "conditions": [{"condition": "minecraft:survives_explosion"}],
        }],
    })
    common.upsert_lang(LANG)
    print("shape assets written")


if __name__ == "__main__":
    main()
