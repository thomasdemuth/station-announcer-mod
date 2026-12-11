#!/usr/bin/env python3
"""Nudge tool (2026-12-08): item icon + model + lang. Behaviour is Java
(block/Nudge, block/Nudges, item/NudgeToolItem, client/render/NudgeClient + SnugModel).
Lang is upserted, idempotent.

Run from anywhere:  python3 tools/gen_nudge_assets.py
"""

import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import pngtool
import pixel_kit as pk
import atmo_common as common

ASSETS = common.ASSETS
MOD = common.MOD

LANG = {
    "item.station_announcer.nudge_tool": "Nudge Tool",
    "tooltip.station_announcer.nudge_tool.push": "Right-click a block: push it one pixel away from you",
    "tooltip.station_announcer.nudge_tool.pull": "Sneak + right-click: pull it one pixel toward you",
    "tooltip.station_announcer.nudge_tool.reset": "Left-click: back on the grid",
    "tooltip.station_announcer.nudge_tool.select": "Sneak + left-click: select several blocks, then push, pull or reset any one of them to move them all",
    "tooltip.station_announcer.nudge_tool.clear": "Sneak + right-click the air: let the selection go",
    "msg.station_announcer.nudge.selection_added": "%s selected — push or pull one of them to move them all",
    "msg.station_announcer.nudge.selection_removed": "Taken out — %s selected",
    "msg.station_announcer.nudge.selection_cleared": "Selection let go (%s blocks)",
    "msg.station_announcer.nudge.selection_moved": "Moved %s blocks",
    "msg.station_announcer.nudge.selection_reset": "%s blocks back on the grid",
    "msg.station_announcer.nudge.selection_full": "A selection holds %s blocks at most",
    "msg.station_announcer.nudge.selection_box_big": "That box is too big to search — select it in parts",
    "msg.station_announcer.nudge.not_allowed": "Only creative players and operators can nudge blocks",
    "msg.station_announcer.nudge.not_this": "Full solid cubes, air and fluids cannot be nudged",
    "msg.station_announcer.nudge.moved": "Moved to x %s, y %s, z %s pixels — left-click to reset",
    "msg.station_announcer.nudge.reset": "Back on the grid",
    "msg.station_announcer.nudge.on_grid": "This block is already on the grid",
}

CLEAR = (0, 0, 0, 0)
GRID = (120, 124, 132, 255)
BLOCK = (232, 176, 56, 255)
BLOCK_DARK = (176, 124, 30, 255)
ARROW = (240, 244, 248, 255)
ARROW_DARK = (60, 64, 72, 255)


def icon():
    rows = pk.canvas(16, 16, CLEAR)
    # the grid cell the block left: a dotted square
    for i in range(1, 11, 2):
        rows[4][i] = GRID
        rows[14][i] = GRID
        rows[4 + i - 1 + 1 if 4 + i < 15 else 14][0] = GRID
        rows[min(14, 4 + i)][10] = GRID
    # the block, pushed up and to the right of its cell
    pk.rect(rows, 5, 2, 13, 10, BLOCK)
    for x in range(5, 14):
        rows[10][x] = BLOCK_DARK
    for y in range(2, 11):
        rows[y][13] = BLOCK_DARK
    # a small arrow showing the push
    for i in range(4):
        rows[13 - i][2 + i] = ARROW
    rows[10][3] = ARROW
    rows[10][4] = ARROW
    rows[11][5] = ARROW
    rows[12][5] = ARROW_DARK
    return rows


def main():
    item = "nudge_tool"
    pngtool.write_png(os.path.join(ASSETS, f"textures/item/{item}.png"), icon())
    common.write_json(os.path.join(ASSETS, f"models/item/{item}.json"),
                      {"parent": "minecraft:item/handheld", "textures": {"layer0": f"{MOD}:item/{item}"}})
    common.upsert_lang(LANG)
    print("nudge assets written")


if __name__ == "__main__":
    main()
