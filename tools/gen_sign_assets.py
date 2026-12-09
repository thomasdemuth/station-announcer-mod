#!/usr/bin/env python3
"""MTA-style sign blocks (`mta_sign` full height, `mta_sign_half`): models,
blockstates, textures, item icons, loot, recipes. Never hand-edit the output.

The panel is a plain black plate; the sign itself (bullets, text, arrows) is
painted by StationDecorRenderer.paintMtaSign through SignLayout, over the
plate's front (and, for hanging/standing mounts, back) face. The PLATE TABLE
below is a three-way contract with the renderer and MtaSignBlock's outline
shapes - change all three together.

Authored FACING north (viewer on -z, +z is "behind"; model +x is the
viewer's LEFT). Run merging: LEFT = neighbour at -x, RIGHT = neighbour at +x;
hanger rods / standing posts only at run ends (left=false / right=false).

    size  mount     plate y     plate z    double-sided
    full  wall      0..16       15..16     no
    half  wall      4..12       15..16     no
    full  hanging   0..16       7..9       yes
    half  hanging   4..12       7..9       yes   (rods 12..16 at the ends)
    full  standing  0..16       7..9       yes
    half  standing  8..16       7..9       yes   (posts 0..8 at the ends)

POLE (`mta_sign_pole`, MtaSignPoleBlock): ONE block for both mounts - stack it
on top of a hanging sign up to the ceiling, or under a standing sign down to
the floor. Its shaft is the sign's own 1 px end rod (x 1.5..2.5 / 13.5..14.5,
z 7.5..8.5, same steel uv), so a rod or post continues it without a step.
SIDE left / right / both picks which rod(s); UP / DOWN = a pole or a sign
continues it that way. A free top end gets a ceiling flange, a free bottom
end a foot plate; the shaft never draws its own up/down faces.

WALL ARM (`mta_sign_arm`, MtaSignArmBlock): the L-bracket. A horizontal bar in
the cell ABOVE a hanging sign (or on top of a pole stack), running along the
sign's length; the sign's rods / the pole's shaft meet its underside (bar y
0..1.5, z 7.25..8.75, rods end at the cell boundary). Authored along x
(y 0 = axis x, y 90 = axis z: model +x -> world +z). Each end is `join` (the
next arm cell continues it), `wall` (a solid face there: bolted flange plate)
or `open` (the bar stops just past the outer rod with a collar).
"""
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gen_el2_assets as K  # noqa: E402
import pngtool  # noqa: E402
import atmo_common as A  # noqa: E402

MOD = K.MOD

PLATES = {
    ("full", "wall"): (0, 16, 15, 16, False),
    ("half", "wall"): (4, 12, 15, 16, False),
    ("full", "hanging"): (0, 16, 7, 9, True),
    ("half", "hanging"): (4, 12, 7, 9, True),
    ("full", "standing"): (0, 16, 7, 9, True),
    ("half", "standing"): (8, 16, 7, 9, True),
}

BLOCK_ID = {"full": "mta_sign", "half": "mta_sign_half"}


# ---------------------------------------------------------------- textures

def tex_plate():
    rows = K.canvas(16, (16, 16, 18))
    for y in range(16):
        for x in range(16):
            # faint enamel sheen on the top rows, nothing that would repeat across a run
            d = 4 if y < 2 else 0
            K.put(rows, x, y, K.shade((16, 16, 18), d))
    return rows


def tex_steel():
    rows = K.canvas(16, (74, 76, 80))
    for y in range(16):
        for x in range(16):
            d = {0: -18, 1: -8, 6: 10, 7: 14, 8: 10, 14: -8, 15: -18}.get(x, 0)
            K.put(rows, x, y, K.shade((74, 76, 80), d))
    return rows


# ------------------------------------------------------------------ models

def plate(y0, y1, z0, z1, wall):
    faces = ["north", "up", "down", "east", "west"] if wall else None
    cull = ["south"] if not wall else None
    el = K.box(0, y0, z0, 16, y1, z1, "#plate", uv=[0, 16 - y1, 16, 16 - y0], faces=faces,
               cull=None)
    if wall:
        # back is against the wall: keep it but cull it, so a floating plate still closes
        el["faces"]["south"] = {"uv": [0, 16 - y1, 16, 16 - y0], "texture": "#plate", "cullface": "south"}
    # the run: end faces only exist where the neighbour does not continue the plate,
    # but a coplanar end face buried inside the neighbour never shows, so keep them
    return [el]


def rod(x0, y0, y1):
    return [K.box(x0, y0, 7.5, x0 + 1, y1, 8.5, "#steel", uv=[0, 0, 1, y1 - y0])]


def build_models():
    tex = {"plate": "mta_sign_plate", "steel": "mta_sign_steel"}
    for (size, mount), (y0, y1, z0, z1, double) in PLATES.items():
        K.model(f"mta_sign_{size}_{mount}", plate(y0, y1, z0, z1, mount == "wall"), tex)
    # end fittings
    K.model("mta_sign_half_hanging_rod_neg", rod(1.5, 12, 16), tex)
    K.model("mta_sign_half_hanging_rod_pos", rod(13.5, 12, 16), tex)
    K.model("mta_sign_half_standing_post_neg", rod(1.5, 0, 8), tex)
    K.model("mta_sign_half_standing_post_pos", rod(13.5, 0, 8), tex)
    # item models: a hanging plate with both rods / the full plate
    K.model("mta_sign_item", plate(0, 16, 7, 9, False), tex)
    K.model("mta_sign_half_item", plate(4, 12, 7, 9, False) + rod(1.5, 12, 16) + rod(13.5, 12, 16), tex)


SIGN_PROPS = {"facing": ["north", "east", "south", "west"], "mount": ["wall", "hanging", "standing"],
              "left": ["true", "false"], "right": ["true", "false"], "plate": ["true", "false"]}


def verify_sign(parts):
    """Every when-key/value must exist on MtaSignBlock, and every model must exist."""
    for part in parts:
        for key, val in part["when"].items():
            assert key in SIGN_PROPS and val in SIGN_PROPS[key], (key, val)
        name = part["apply"]["model"].split("/")[-1]
        assert os.path.exists(os.path.join(K.ASSETS, "models/block", name + ".json")), name


def build_blockstates():
    for size, block in BLOCK_ID.items():
        parts = []
        for facing, rot in (("north", 0), ("east", 90), ("south", 180), ("west", 270)):
            def ap(m):
                a = {"model": f"{MOD}:block/{m}"}
                if rot:
                    a["y"] = rot
                return a
            for mount in ("wall", "hanging", "standing"):
                # plate=false: the saved sign has a resized / moved panel, the renderer draws the plate
                parts.append({"when": {"facing": facing, "mount": mount, "plate": "true"},
                              "apply": ap(f"mta_sign_{size}_{mount}")})
            if size == "half":
                parts.append({"when": {"facing": facing, "mount": "hanging", "left": "false"},
                              "apply": ap("mta_sign_half_hanging_rod_neg")})
                parts.append({"when": {"facing": facing, "mount": "hanging", "right": "false"},
                              "apply": ap("mta_sign_half_hanging_rod_pos")})
                parts.append({"when": {"facing": facing, "mount": "standing", "left": "false"},
                              "apply": ap("mta_sign_half_standing_post_neg")})
                parts.append({"when": {"facing": facing, "mount": "standing", "right": "false"},
                              "apply": ap("mta_sign_half_standing_post_pos")})
        verify_sign(parts)
        K.write_json(os.path.join(K.BLOCKSTATES, f"{block}.json"), {"multipart": parts})
        K.write_json(os.path.join(K.ITEM_MODELS, f"{block}.json"), {
            "parent": "minecraft:item/generated",
            "textures": {"layer0": f"{MOD}:item/{block}"}})
        K.write_json(os.path.join(K.DATA, f"loot_tables/blocks/{block}.json"), {
            "type": "minecraft:block",
            "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": f"{MOD}:{block}"}],
                       "conditions": [{"condition": "minecraft:survives_explosion"}]}]})
        K.write_json(os.path.join(K.DATA, f"recipes/{block}.json"), {
            "type": "minecraft:crafting_shaped", "category": "building",
            "key": {"I": {"item": "minecraft:iron_ingot"}, "B": {"item": "minecraft:black_dye"},
                    "P": {"item": "minecraft:paper"}},
            "pattern": ["IBI", "IPI"] if size == "full" else ["I I", "BPB"],
            "result": {"item": f"{MOD}:{block}", "count": 2}})


# -------------------------------------------------------------- item icons

BLACK_I = (18, 18, 20, 255)
WHITE_I = (240, 240, 240, 255)
STEEL_I = (120, 122, 126, 255)
RED_I = (238, 53, 46, 255)
GREEN_I = (0, 147, 60, 255)
CLEAR = (0, 0, 0, 0)


def icon(size):
    r = [[CLEAR] * 32 for _ in range(32)]

    def rect(x0, y0, x1, y1, c):
        for y in range(max(0, y0), min(32, y1)):
            for x in range(max(0, x0), min(32, x1)):
                r[y][x] = c

    def disc(cx, cy, rad, c):
        for y in range(32):
            for x in range(32):
                if (x + 0.5 - cx) ** 2 + (y + 0.5 - cy) ** 2 <= rad * rad:
                    r[y][x] = c

    if size == "full":
        rect(2, 3, 30, 29, BLACK_I)
        disc(9, 11, 4.2, RED_I)
        disc(19, 11, 4.2, GREEN_I)
        rect(5, 19, 21, 21, WHITE_I)
        rect(5, 24, 15, 26, WHITE_I)
        rect(24, 19, 28, 21, WHITE_I)     # arrow shaft
        rect(26, 17, 28, 23, WHITE_I)     # arrow head (blocky)
    else:
        rect(4, 2, 5, 10, STEEL_I)
        rect(27, 2, 28, 10, STEEL_I)
        rect(2, 10, 30, 24, BLACK_I)
        disc(9, 17, 4.2, RED_I)
        rect(16, 15, 26, 17, WHITE_I)
        rect(16, 19, 22, 20, WHITE_I)
    return r


def build_icons():
    icon_dir = os.path.join(K.ASSETS, "textures/item")
    os.makedirs(icon_dir, exist_ok=True)
    for size, block in BLOCK_ID.items():
        pngtool.write_png(os.path.join(icon_dir, f"{block}.png"), icon(size))


# ------------------------------------------------------------------- pole

ROD_X = (1.5, 2.5)          # left rod, model px (right = mirror_x: 13.5..14.5)
ROD_Z = (7.5, 8.5)
PLATE_X = (0.2, 3.8)        # flange / foot plate, never touching the cell edge
PLATE_Z = (6.2, 9.8)
COLLAR_X = (1.0, 3.0)
COLLAR_Z = (7.0, 9.0)


def _mid(w, h):
    """A uv window in the lit middle columns of mta_sign_steel."""
    return [5, 4, 5 + w, 4 + h]


def _slab(x, y0, y1, z, faces, cull=None):
    w, d, h = x[1] - x[0], z[1] - z[0], y1 - y0
    uv = {"up": _mid(w, d), "down": _mid(w, d), "north": _mid(w, h), "south": _mid(w, h),
          "east": _mid(d, h), "west": _mid(d, h)}
    return K.box(x[0], y0, z[0], x[1], y1, z[1], "#steel", uv=uv, faces=faces, cull=cull)


def pole_parts():
    sides4 = ["north", "south", "east", "west"]
    shaft = [K.box(ROD_X[0], 0, ROD_Z[0], ROD_X[1], 16, ROD_Z[1], "#steel", uv=[0, 0, 1, 16], faces=sides4)]
    # ceiling flange: plate flush with the cell top (culled against a ceiling), collar under it
    flange = [_slab(PLATE_X, 15.2, 16, PLATE_Z, ["up", "down", "north", "south", "east", "west"], cull=["up"]),
              _slab(COLLAR_X, 14.4, 15.2, COLLAR_Z, ["down", "north", "south", "east", "west"])]
    # foot plate on the floor, collar on it
    foot = [_slab(PLATE_X, 0, 0.8, PLATE_Z, ["up", "down", "north", "south", "east", "west"], cull=["down"]),
            _slab(COLLAR_X, 0.8, 1.6, COLLAR_Z, ["up", "north", "south", "east", "west"])]
    return {"shaft": shaft, "flange": flange, "foot": foot}


POLE_PROPS = {"facing": ["north", "east", "south", "west"], "side": ["left", "right", "both"],
              "up": ["true", "false"], "down": ["true", "false"]}


def build_pole():
    tex = {"steel": "mta_sign_steel"}
    parts = pole_parts()
    for name, els in parts.items():
        K.model(f"mta_sign_pole_{name}_left", els, tex)
        K.model(f"mta_sign_pole_{name}_right", [K.mirror_x(e) for e in els], tex)
    every = parts["shaft"] + parts["flange"] + parts["foot"]
    K.model("mta_sign_pole_item", every + [K.mirror_x(e) for e in every], tex)
    states = []
    for facing, rot in (("north", 0), ("east", 90), ("south", 180), ("west", 270)):
        for side in ("left", "right"):
            def ap(m):
                a = {"model": f"{MOD}:block/mta_sign_pole_{m}_{side}"}
                if rot:
                    a["y"] = rot
                return a
            when = {"facing": facing, "side": f"{side}|both"}
            states.append({"when": dict(when), "apply": ap("shaft")})
            states.append({"when": dict(when, up="false"), "apply": ap("flange")})
            states.append({"when": dict(when, down="false"), "apply": ap("foot")})
    K.write_json(os.path.join(K.BLOCKSTATES, "mta_sign_pole.json"), {"multipart": states})
    verify_pole(states)
    K.write_json(os.path.join(K.ITEM_MODELS, "mta_sign_pole.json"), {
        "parent": f"{MOD}:block/mta_sign_pole_item",
        "display": {"gui": {"rotation": [30, 225, 0], "translation": [0, 0, 0], "scale": [0.9, 0.9, 0.9]}}})
    K.write_json(os.path.join(K.DATA, "loot_tables/blocks/mta_sign_pole.json"), {
        "type": "minecraft:block",
        "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": f"{MOD}:mta_sign_pole"}],
                   "conditions": [{"condition": "minecraft:survives_explosion"}]}]})
    K.write_json(os.path.join(K.DATA, "recipes/mta_sign_pole.json"), {
        "type": "minecraft:crafting_shaped", "category": "building",
        "key": {"N": {"item": "minecraft:iron_nugget"}, "D": {"item": "minecraft:gray_dye"}},
        "pattern": ["N", "D", "N"], "result": {"item": f"{MOD}:mta_sign_pole", "count": 6},
        "fabric:load_conditions": [{"condition": "fabric:all_mods_loaded", "values": ["mtr"]}]})
    A.upsert_lang({
        "block.station_announcer.mta_sign_pole": "Subway Sign Pole",
        "hint.station_announcer.mta_sign_pole": "Stack above a hanging Subway Sign up to the ceiling,\n"
                                                "or below a standing one down to the floor\n"
                                                "Alone: click left/right third for one rod"})
    A.insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json", [f"{MOD}:mta_sign_pole"])


def verify_pole(states):
    """Every when-key/value must exist on MtaSignPoleBlock, and every model must exist."""
    for part in states:
        for key, val in part["when"].items():
            assert key in POLE_PROPS, key
            for v in val.split("|"):
                assert v in POLE_PROPS[key], (key, v)
        name = part["apply"]["model"].split("/")[-1]
        assert os.path.exists(os.path.join(K.ASSETS, "models/block", name + ".json")), name


# -------------------------------------------------------------------- arm

ARM_Y = (0, 1.5)
ARM_Z = (7.25, 8.75)
ARM_PROPS = {"axis": ["x", "z"], "neg": ["join", "wall", "open"], "pos": ["join", "wall", "open"]}


def _bar(x0, x1, faces):
    return _slab((x0, x1), ARM_Y[0], ARM_Y[1], ARM_Z, faces)


def arm_parts():
    """Pieces for the NEG end (x 0..3); the pos end is mirror_x. Core x 3..13."""
    sides = ["up", "down", "north", "south"]
    core = [_bar(3, 13, sides)]
    join = [_bar(0, 3, sides)]
    # wall: flange plate on the wall face, bolted collar, bar into it
    wall = [_slab((0, 0.8), -1.25, 2.75, (5.75, 10.25), ["up", "down", "north", "south", "east", "west"], cull=["west"]),
            _slab((0.8, 1.6), -0.25, 1.75, (7.0, 9.0), ["up", "down", "north", "south", "east"]),
            _bar(1.6, 3, sides)]
    # open: bar ends 1 px past the outer rod (x 1.5..2.5) in a collar
    open_ = [_slab((0.6, 1.4), -0.25, 1.75, (7.0, 9.0), ["up", "down", "north", "south", "east", "west"]),
             _bar(1.4, 3, sides)]
    return {"core": core, "join": join, "wall": wall, "open": open_}


def build_arm():
    tex = {"steel": "mta_sign_steel"}
    parts = arm_parts()
    K.model("mta_sign_arm_core", parts["core"], tex)
    for end in ("join", "wall", "open"):
        K.model(f"mta_sign_arm_neg_{end}", parts[end], tex)
        K.model(f"mta_sign_arm_pos_{end}", [K.mirror_x(e) for e in parts[end]], tex)
    K.model("mta_sign_arm_item", parts["core"] + parts["wall"] + [K.mirror_x(e) for e in parts["open"]], tex)
    states = []
    for axis, rot in (("x", 0), ("z", 90)):
        def ap(m):
            a = {"model": f"{MOD}:block/mta_sign_arm_{m}"}
            if rot:
                a["y"] = rot
            return a
        states.append({"when": {"axis": axis}, "apply": ap("core")})
        for end in ("join", "wall", "open"):
            states.append({"when": {"axis": axis, "neg": end}, "apply": ap(f"neg_{end}")})
            states.append({"when": {"axis": axis, "pos": end}, "apply": ap(f"pos_{end}")})
    K.write_json(os.path.join(K.BLOCKSTATES, "mta_sign_arm.json"), {"multipart": states})
    for part in states:
        for key, val in part["when"].items():
            assert key in ARM_PROPS and val in ARM_PROPS[key], (key, val)
        name = part["apply"]["model"].split("/")[-1]
        assert os.path.exists(os.path.join(K.ASSETS, "models/block", name + ".json")), name
    K.write_json(os.path.join(K.ITEM_MODELS, "mta_sign_arm.json"), {
        "parent": f"{MOD}:block/mta_sign_arm_item",
        "display": {"gui": {"rotation": [30, 225, 0], "translation": [0, 4, 0], "scale": [0.9, 0.9, 0.9]}}})
    K.write_json(os.path.join(K.DATA, "loot_tables/blocks/mta_sign_arm.json"), {
        "type": "minecraft:block",
        "pools": [{"rolls": 1, "entries": [{"type": "minecraft:item", "name": f"{MOD}:mta_sign_arm"}],
                   "conditions": [{"condition": "minecraft:survives_explosion"}]}]})
    K.write_json(os.path.join(K.DATA, "recipes/mta_sign_arm.json"), {
        "type": "minecraft:crafting_shaped", "category": "building",
        "key": {"N": {"item": "minecraft:iron_nugget"}, "D": {"item": "minecraft:gray_dye"}},
        "pattern": ["NDN"], "result": {"item": f"{MOD}:mta_sign_arm", "count": 6},
        "fabric:load_conditions": [{"condition": "fabric:all_mods_loaded", "values": ["mtr"]}]})
    A.upsert_lang({
        "block.station_announcer.mta_sign_arm": "Subway Sign Wall Arm",
        "hint.station_announcer.mta_sign_arm": "Click a wall just above a hanging Subway Sign:\n"
                                               "the arm sticks out of the wall, the sign hangs from it\n"
                                               "Click the arm's end to make it longer"})
    A.insert_into_tag("minecraft/tags/blocks/mineable/pickaxe.json", [f"{MOD}:mta_sign_arm"])


def main():
    K.write_png("mta_sign_plate", tex_plate())
    K.write_png("mta_sign_steel", tex_steel())
    build_models()
    build_blockstates()
    build_icons()
    build_pole()
    build_arm()
    print("mta sign assets written")


if __name__ == "__main__":
    main()
