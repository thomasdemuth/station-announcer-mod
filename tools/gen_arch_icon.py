#!/usr/bin/env python3
"""Item icon + model for the Arch Bridge Creator (a braced half-through steel arch over water)."""
import math, os, sys
sys.path.insert(0, os.path.dirname(__file__))
import pixel_kit as K
import pngtool

ROOT = os.path.join(os.path.dirname(__file__), "..", "src/main/resources/assets/station_announcer")
STEEL = (44, 44, 52, 255)
STEEL_L = (96, 96, 110, 255)
HANGER = (150, 150, 160, 255)
DECK = (150, 144, 136, 255)
DECK_D = (100, 96, 90, 255)
WATER = (52, 108, 190, 255)
WATER_L = (92, 150, 220, 255)
GROUND = (88, 140, 60, 255)
GOLD = (255, 214, 60, 255)
GOLD_D = (120, 90, 20, 255)


def arch_y(x, top):
    # parabola: feet at x=1 / x=30 on y=27, crown at x=15.5 on y=top
    t = (x - 1) / 29.0
    return 27 - (27 - top) * 4 * t * (1 - t)


def main():
    r = K.canvas(32, 32, (0, 0, 0, 0))
    K.rect(r, 0, 25, 32, 32, WATER)
    for x in range(2, 32, 7):
        K.rect(r, x, 27, x + 3, 28, WATER_L)
    K.rect(r, 0, 23, 4, 32, GROUND)
    K.rect(r, 28, 21, 32, 32, GROUND)
    # deck
    K.rect(r, 0, 15, 32, 17, DECK)
    K.rect(r, 0, 17, 32, 18, DECK_D)
    # hangers (between the arch and the deck)
    for x in range(7, 26, 4):
        lo = int(round(arch_y(x, 4)))
        if lo + 2 < 15:
            K.rect(r, x, lo + 2, x + 1, 15, HANGER)
    # twin chords with lacing
    prev = None
    for x in range(1, 31):
        up = int(round(arch_y(x, 3)))
        lo = int(round(arch_y(x, 6)))
        K.rect(r, x, up, x + 1, up + 1, STEEL)
        K.rect(r, x, lo, x + 1, lo + 1, STEEL)
        if x % 4 == 1 or x % 4 == 3:
            K.rect(r, x, min(up, lo), x + 1, max(up, lo) + 1, STEEL_L if x % 4 == 3 else STEEL)
    # gear badge = "creator"
    K.rect(r, 26, 25, 31, 30, GOLD)
    K.rect(r, 27, 26, 30, 29, GOLD_D)
    icon_dir = os.path.join(ROOT, "textures/item")
    os.makedirs(icon_dir, exist_ok=True)
    pngtool.write_png(os.path.join(icon_dir, "arch_bridge_creator.png"), [[K.rgba(px) for px in row] for row in r])
    with open(os.path.join(ROOT, "models/item/arch_bridge_creator.json"), "w") as f:
        f.write('{\n  "parent": "minecraft:item/generated",\n  "textures": {\n    "layer0": "station_announcer:item/arch_bridge_creator"\n  }\n}\n')
    print("wrote arch_bridge_creator icon + model")


if __name__ == "__main__":
    main()
