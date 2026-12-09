#!/usr/bin/env python3
"""Assets for the trackside signals (signal_automatic, signal_home, signal_dwarf)
and the signal pole.

The signals are drawn by their block entity renderer (housing, mount
hardware, lamps, timer plate), so their block model is particle-only, except
mount=pole, which shows the pole the signal clamped onto (the stop marker
pole's model: same gauge and finish as signal_pole). A pole-mounted signal
drops the pole too. The inventory shows a flat icon. Also writes blockstates,
loot, recipes, lang, hints and the pickaxe tag.

Generated - never hand-edit the outputs. Run from the repo root:
    python3 tools/gen_signal_assets.py
"""
import os
import sys

sys.path.insert(0, os.path.dirname(__file__))
import pngtool  # noqa: E402
import atmo_common as ac  # noqa: E402

RED, YELLOW, GREEN = (236, 48, 36), (250, 190, 30), (44, 226, 104)
HOUSING, EDGE, STEEL = (30, 31, 35), (12, 12, 14), (96, 100, 108)

SIGNALS = {
    "signal_automatic": ("NYC Automatic Signal", "minecraft:redstone_lamp"),
    "signal_home": ("NYC Home Signal", "minecraft:repeater"),
    "signal_dwarf": ("NYC Dwarf Signal", "minecraft:redstone_torch"),
}


def canvas():
    return [[(0, 0, 0, 0) for _ in range(16)] for _ in range(16)]


def rect(px, x0, y0, x1, y1, color):
    for y in range(y0, y1):
        for x in range(x0, x1):
            px[y][x] = (*color, 255)


def lamp(px, x, y, color, lit):
    c = color if lit else tuple(v // 4 for v in color)
    rect(px, x, y, x + 2, y + 2, c)


def head(px, x, y, lit):
    """A 4 wide, 10 tall three-lamp head with its top-left corner at x, y."""
    rect(px, x, y, x + 4, y + 10, EDGE)
    rect(px, x, y, x + 4, y + 9, HOUSING)
    for i, color in enumerate((GREEN, YELLOW, RED)):
        lamp(px, x + 1, y + 1 + i * 3, color, lit == i)


def icon(name):
    px = canvas()
    if name == "signal_automatic":
        head(px, 6, 1, 0)
        rect(px, 7, 11, 9, 15, STEEL)
        rect(px, 5, 15, 11, 16, STEEL)
    elif name == "signal_home":
        # Two heads side by side would misread; stack them, three lamps each, 2 px pitch.
        for top, lit in ((0, 0), (8, 1)):
            rect(px, 6, top, 10, top + 7, HOUSING)
            for i, color in enumerate((GREEN, YELLOW, RED)):
                c = color if lit == i else tuple(v // 4 for v in color)
                rect(px, 7, top + 1 + i * 2, 9, top + 2 + i * 2, c)
        rect(px, 7, 7, 9, 8, STEEL)
        rect(px, 7, 15, 9, 16, STEEL)
    else:
        rect(px, 3, 9, 13, 15, EDGE)
        rect(px, 3, 9, 13, 14, HOUSING)
        for i, color in enumerate((GREEN, YELLOW, RED)):
            lamp(px, 4 + i * 3, 11, color, i == 2)
        rect(px, 2, 15, 14, 16, STEEL)
    pngtool.write_png(ac.tex_path(name, "item"), px)


MOUNTS = ("floor", "ceiling", "wall_left", "wall_right", "wall_back", "pole")  # SignalBlock.Mount
POLE_MODEL = f"{ac.MOD}:block/stop_marker_pole"


def loot_signal(name):
    """The signal itself, plus the pole it took when it was clamped onto one."""
    survives = {"condition": "minecraft:survives_explosion"}
    ac.write_json(os.path.join(ac.DATA, ac.MOD, "loot_tables/blocks", name + ".json"), {
        "type": "minecraft:block",
        "pools": [
            {"rolls": 1, "entries": [{"type": "minecraft:item", "name": f"{ac.MOD}:{name}"}],
             "conditions": [survives]},
            {"rolls": 1, "entries": [{"type": "minecraft:item", "name": f"{ac.MOD}:signal_pole"}],
             "conditions": [survives, {"condition": "minecraft:block_state_property",
                                       "block": f"{ac.MOD}:{name}", "properties": {"mount": "pole"}}]},
        ],
    })


def signal_pole(lang):
    name = "signal_pole"
    ac.write_json(os.path.join(ac.ASSETS, "blockstates", name + ".json"), {"variants": {
        "axis=y": {"model": POLE_MODEL},
        "axis=z": {"model": POLE_MODEL, "x": 90},
        "axis=x": {"model": POLE_MODEL, "x": 90, "y": 90},
    }})
    ac.item_block(name, "stop_marker_pole")
    ac.loot_self(name)
    ac.write_json(os.path.join(ac.DATA, ac.MOD, "recipes", name + ".json"), {
        "type": "minecraft:crafting_shaped",
        "pattern": ["I", "B", "I"],  # three iron ingots in a column is already an el column
        "key": {"I": {"item": "minecraft:iron_ingot"}, "B": {"item": "minecraft:iron_bars"}},
        "result": {"item": f"{ac.MOD}:{name}", "count": 8},
    })
    lang[f"block.{ac.MOD}.{name}"] = "Signal Pole"
    lang[f"hint.{ac.MOD}.{name}"] = ("Stand signals and car-stop markers on it, hang them under it,\n"
                                    "or click its side with one to clamp it onto the pole")


def main():
    lang = {}
    signal_pole(lang)
    for name, (title, part) in SIGNALS.items():
        icon(name)
        ac.item_flat(name)
        ac.write_json(os.path.join(ac.ASSETS, "blockstates", name + ".json"),
                      {"variants": {f"mount={m}": {"model": POLE_MODEL if m == "pole" else f"{ac.MOD}:block/signal_empty"}
                                    for m in MOUNTS}})
        loot_signal(name)
        ac.write_json(os.path.join(ac.DATA, ac.MOD, "recipes", name + ".json"), {
            "type": "minecraft:crafting_shaped",
            "pattern": [" I ", "IPI", " I "],
            "key": {"I": {"item": "minecraft:iron_ingot"}, "P": {"item": part}},
            "result": {"item": f"{ac.MOD}:{name}", "count": 2},
        })
        lang[f"block.{ac.MOD}.{name}"] = title
        lang[f"hint.{ac.MOD}.{name}"] = ("Click a floor, ceiling or wall to mount it; click the side of a pole to clamp it on\n"
                                        "MTR Brush: timer, posted speed, links")
    ac.write_json(os.path.join(ac.ASSETS, "models/block/signal_empty.json"),
                  {"textures": {"particle": "minecraft:block/iron_block"}})
    ac.upsert_lang(lang)
    ac.insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json",
                       [f"{ac.MOD}:{name}" for name in SIGNALS] + [f"{ac.MOD}:signal_pole"])


if __name__ == "__main__":
    main()
