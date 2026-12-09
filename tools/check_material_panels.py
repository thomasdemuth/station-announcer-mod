#!/usr/bin/env python3
"""Offline check + previews of the thin material panels (material_panel, material_panel_edge).

    python3 tools/check_material_panels.py <faces.json>

faces.json is written by tools/material_test/.../PanelGeometryDump.java, i.e. it holds
the faces the REAL client code (PanelGeometry + Geo.rotate) produces for every shape.

Per shape (16 centred connection sets, 4 facings x 5 edge shapes):
  * every face is an axis-aligned rectangle with an outward normal;
  * the faces are EXACTLY the surface of the intended solid (unit-quad comparison
    against a voxel model built here from the spec) - nothing missing (a hole),
    nothing extra (a face inside the solid), nothing twice (coplanar overlap);
  * a face has a cull side if and only if it lies on that side of the block.
Scenes (placement replayed with a port of MaterialPanelEdgeBlock.autoShape and the
pane connection rule): the walls of each scene form ONE connected body - corners,
T junctions and pillar cladding close without a gap - and no two cells overlap.
Then tools/previews/material_panel_*.png are rendered from the same solids.
"""
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

THICK = 2
DIRS = {"north": (0, -1), "east": (1, 0), "south": (0, 1), "west": (-1, 0)}
ORDER = ["north", "east", "south", "west"]
NORMALS = {"north": (0, 0, -1), "south": (0, 0, 1), "west": (-1, 0, 0), "east": (1, 0, 0), "up": (0, 1, 0), "down": (0, -1, 0)}


def cw(d):
    return ORDER[(ORDER.index(d) + 1) % 4]


def ccw(d):
    return ORDER[(ORDER.index(d) + 3) % 4]


def opp(d):
    return ORDER[(ORDER.index(d) + 2) % 4]


# ------------------------------------------------------------------ the spec (independent of the Java)

def edge_boxes(facing, shape):
    """Footprint boxes (x0, z0, x1, z1) of an edge panel, world frame of the cell."""
    walls, posts = [], []
    left, right = ccw(facing), cw(facing)
    if shape == "straight":
        walls = [facing]
    elif shape == "inner_left":
        walls = [facing, left]
    elif shape == "inner_right":
        walls = [facing, right]
    elif shape == "outer_left":
        posts = [(facing, left)]
    elif shape == "outer_right":
        posts = [(facing, right)]

    def strip(side):
        return {"north": (0, 0, 16, THICK), "south": (0, 16 - THICK, 16, 16),
                "west": (0, 0, THICK, 16), "east": (16 - THICK, 0, 16, 16)}[side]

    out = [strip(w) for w in walls]
    for a, b in posts:
        sa, sb = strip(a), strip(b)
        out.append((max(sa[0], sb[0]), max(sa[1], sb[1]), min(sa[2], sb[2]), min(sa[3], sb[3])))
    return out


def centre_boxes(joined):
    out = [(7, 7, 9, 9)]
    arm = {"north": (7, 0, 9, 7), "south": (7, 9, 9, 16), "west": (0, 7, 7, 9), "east": (9, 7, 16, 9)}
    return out + [arm[d] for d in joined]


def footprint(boxes):
    cells = set()
    for x0, z0, x1, z1 in boxes:
        for x in range(x0, x1):
            for z in range(z0, z1):
                cells.add((x, z))
    return cells


def expected_surface(boxes):
    """Unit quads (axis, plane, a, b, sign) of the solid's surface; the solid is full height."""
    fp = footprint(boxes)
    quads = set()
    for (x, z) in fp:
        for y in range(16):
            if (x - 1, z) not in fp:
                quads.add(("x", x, y, z, -1))
            if (x + 1, z) not in fp:
                quads.add(("x", x + 1, y, z, 1))
            if (x, z - 1) not in fp:
                quads.add(("z", z, x, y, -1))
            if (x, z + 1) not in fp:
                quads.add(("z", z + 1, x, y, 1))
        quads.add(("y", 0, x, z, -1))
        quads.add(("y", 16, x, z, 1))
    return quads


# ------------------------------------------------------------------ checks on the dumped faces

def face_quads(face, errors, name):
    v = face["v"]
    pts = [(v[i], v[i + 1], v[i + 2]) for i in range(0, 12, 3)]
    n = tuple(face["n"])
    axis = [i for i in range(3) if n[i] != 0]
    if len(axis) != 1 or abs(n[axis[0]]) != 1:
        errors.append(f"{name}: normal {n} not axis-aligned")
        return []
    ax = axis[0]
    plane = {p[ax] for p in pts}
    if len(plane) != 1:
        errors.append(f"{name}: face not flat on its normal axis: {pts}")
        return []
    plane = plane.pop()
    others = [i for i in range(3) if i != ax]
    lo = [min(p[i] for p in pts) for i in others]
    hi = [max(p[i] for p in pts) for i in others]
    if {(p[others[0]], p[others[1]]) for p in pts} != {(lo[0], lo[1]), (lo[0], hi[1]), (hi[0], lo[1]), (hi[0], hi[1])}:
        errors.append(f"{name}: face is not a rectangle: {pts}")
        return []
    if any(abs(c - round(c)) > 1e-4 for c in lo + hi + [plane]):
        errors.append(f"{name}: off the pixel grid: {pts}")
        return []
    if n != NORMALS[face["face"]]:
        errors.append(f"{name}: texture side {face['face']} does not match normal {n}")
    # cull side <=> on the block boundary, facing out
    on_side = None
    for side, sn in NORMALS.items():
        if sn == n and plane == (16 if sum(sn) > 0 else 0):
            on_side = side
    if face["cull"] != on_side:
        errors.append(f"{name}: cull {face['cull']} but the face lies on side {on_side}")
    sign = n[ax]
    out = []
    lo = [int(round(c)) for c in lo]
    hi = [int(round(c)) for c in hi]
    plane = int(round(plane))
    for a in range(lo[0], hi[0]):
        for b in range(lo[1], hi[1]):
            if ax == 0:      # others = (y, z)
                out.append(("x", plane, a, b, sign))
            elif ax == 1:    # others = (x, z)
                out.append(("y", plane, a, b, sign))
            else:            # others = (x, y)
                out.append(("z", plane, a, b, sign))
    return out


def check_shape(name, faces, boxes, errors):
    got = []
    for f in faces:
        got += face_quads(f, errors, name)
    seen = set()
    for q in got:
        if q in seen or (q[0], q[1], q[2], q[3], -q[4]) in seen:
            errors.append(f"{name}: coplanar overlapping faces at {q}")
            break
        seen.add(q)
    want = expected_surface(boxes)
    if seen - want:
        errors.append(f"{name}: {len(seen - want)} unit quads drawn that are not surface (inside the solid / stray), e.g. {sorted(seen - want)[0]}")
    if want - seen:
        errors.append(f"{name}: {len(want - seen)} unit quads of surface missing (a hole), e.g. {sorted(want - seen)[0]}")


# ------------------------------------------------------------------ scenes (port of the Java rules)

class EdgeWorld:
    """Edge panels placed one by one, as MaterialPanelEdgeBlock places them."""

    def __init__(self):
        self.cells = {}  # (x, z) -> [facing, shape]

    def has_wall(self, pos, side):
        c = self.cells.get(pos)
        if not c:
            return False
        facing, shape = c
        if shape == "straight":
            return side == facing
        if shape == "inner_left":
            return side in (facing, ccw(facing))
        if shape == "inner_right":
            return side in (facing, cw(facing))
        return False

    def auto(self, pos, facing):
        left, right = ccw(facing), cw(facing)
        fx, fz = DIRS[facing]
        front = (pos[0] + fx, pos[1] + fz)
        for side in (left, right):
            ox, oz = DIRS[opp(side)]
            if self.has_wall(front, side) and not self.has_wall((pos[0] + ox, pos[1] + oz), facing):
                return "outer_left" if side == left else "outer_right"
        behind = (pos[0] - fx, pos[1] - fz)
        if self.has_wall(behind, left):
            return "inner_left"
        if self.has_wall(behind, right):
            return "inner_right"
        return "straight"

    def place(self, pos, facing):
        existing = self.cells.get(pos)
        if existing:  # a second panel in the cell: the corner
            assert existing[1] == "straight" and facing in (ccw(existing[0]), cw(existing[0])), (pos, existing, facing)
            existing[1] = "inner_left" if facing == ccw(existing[0]) else "inner_right"
        else:
            self.cells[pos] = [facing, self.auto(pos, facing)]
        for d in ORDER:
            n = (pos[0] + DIRS[d][0], pos[1] + DIRS[d][1])
            c = self.cells.get(n)
            if c and c[1] == "straight":
                c[1] = self.auto(n, c[0])

    def remove(self, pos):
        del self.cells[pos]
        for d in ORDER:
            n = (pos[0] + DIRS[d][0], pos[1] + DIRS[d][1])
            c = self.cells.get(n)
            if c and c[1].startswith("outer") and self.auto(n, c[0]) == "straight":
                c[1] = "straight"

    def boxes(self):
        return {pos: edge_boxes(f, s) for pos, (f, s) in self.cells.items()}


def centre_world(cells, solids=()):
    """Pane rule: an arm toward every neighbour that is a panel or a solid block."""
    out = {}
    for (x, z) in cells:
        joined = [d for d in ORDER if (x + DIRS[d][0], z + DIRS[d][1]) in cells or (x + DIRS[d][0], z + DIRS[d][1]) in solids]
        out[(x, z)] = centre_boxes(joined)
    return out


def connected(cell_boxes, extra=()):
    """Number of 4-connected components of the union footprint (px), incl. `extra` solid cells."""
    px = set()
    for (cx, cz), boxes in cell_boxes.items():
        for (x, z) in footprint(boxes):
            px.add((cx * 16 + x, cz * 16 + z))
    for (cx, cz) in extra:
        for x in range(16):
            for z in range(16):
                px.add((cx * 16 + x, cz * 16 + z))
    comps = 0
    todo = set(px)
    while todo:
        comps += 1
        stack = [todo.pop()]
        while stack:
            x, z = stack.pop()
            for dx, dz in ((1, 0), (-1, 0), (0, 1), (0, -1)):
                n = (x + dx, z + dz)
                if n in todo:
                    todo.remove(n)
                    stack.append(n)
    return comps


def scene_centre():
    # a run with a T (branch at x=2), a corner (x=4), a cross (x=7) and one lone post
    cells = {(x, 0) for x in range(0, 10)} | {(2, 1), (2, 2)} | {(7, -1), (7, 1), (7, -2)} | {(9, 1), (9, 2)}
    lone = {(0, 3)}
    return cells, lone


def scene_edge():
    w = EdgeWorld()
    # a room: interior cells x 0..4, z 0..3, panels flush on the room's outer edge.
    for x in range(0, 5):
        w.place((x, 0), "north")
    for z in range(1, 4):
        w.place((0, z), "west")       # corner cell (0,0) turns by itself
    for z in range(1, 4):
        w.place((4, z), "east")
    for x in range(1, 4):
        w.place((x, 3), "south")
    # (the south-west / south-east corner cells have turned by themselves by now)
    # a T: a partition running south from the north wall along the west edge of column 2
    w.place((2, 1), "west")
    # cladding round a pillar at (8, 1): four faces, then the four corner posts
    pillar = (8, 1)
    w.place((8, 0), "south")
    w.place((8, 2), "north")
    w.place((7, 1), "east")
    w.place((9, 1), "west")
    w.place((7, 0), "east")   # clicked on the end of the north cladding
    w.place((9, 0), "south")  # clicked on the end of the east cladding
    w.place((7, 2), "north")
    w.place((9, 2), "west")
    return w, pillar


# ------------------------------------------------------------------ previews

def element(box, tex="#t"):
    x0, z0, x1, z1 = box
    return {"from": [x0, 0, z0], "to": [x1, 16, z1],
            "faces": {f: {"texture": tex} for f in ("north", "south", "east", "west", "up", "down")}}


def render_scenes(centre, lone, edge_world, pillar):
    import render_scene as R
    wood = "station_announcer:block/el_deck_wood"
    floor = "station_announcer:block/el2_concrete"
    prev = os.path.join(os.path.dirname(os.path.abspath(__file__)), "previews")

    def build(cell_boxes, solids, xs, zs):
        scene = []
        for x in xs:
            for z in zs:
                scene.append((R.cube(floor), (x, -1, z), 0))
        for (x, z), boxes in cell_boxes.items():
            scene.append(({"textures": {"t": wood}, "elements": [element(b) for b in boxes]}, (x, 0, z), 0))
        for (x, z) in solids:
            scene.append((R.cube("minecraft:block/smooth_stone"), (x, 0, z), 0))
        return scene

    cb = centre_world(centre)
    cb.update(centre_world(lone))
    scene = build(cb, [], range(-1, 11), range(-3, 5))
    R.render(scene, os.path.join(prev, "material_panel_centre.png"), yaw=205, pitch=38, size=1200)
    R.render(scene, os.path.join(prev, "material_panel_centre_top.png"), yaw=180, pitch=89.9, size=1200)
    eb = edge_world.boxes()
    scene = build(eb, [pillar], range(-1, 11), range(-1, 5))
    R.render(scene, os.path.join(prev, "material_panel_edge.png"), yaw=205, pitch=38, size=1200)
    R.render(scene, os.path.join(prev, "material_panel_edge_top.png"), yaw=180, pitch=89.9, size=1200)


def main():
    faces = json.load(open(sys.argv[1]))
    errors = []
    n = 0
    for key, fs in faces["centre"].items():
        joined = [{"n": "north", "e": "east", "s": "south", "w": "west"}[c] for c in key]
        check_shape(f"centre[{key or 'post'}]", fs, centre_boxes(joined), errors)
        n += 1
    for key, fs in faces["edge"].items():
        facing, shape = key.split("/")
        check_shape(f"edge[{key}]", fs, edge_boxes(facing, shape), errors)
        n += 1
    print(f"{n} shapes checked against their solids")

    centre, lone = scene_centre()
    comps = connected(centre_world(centre))
    if comps != 1:
        errors.append(f"centred scene: {comps} separate bodies, expected 1")
    w, pillar = scene_edge()
    room = {p: b for p, b in w.boxes().items() if p[0] <= 4}
    clad = {p: b for p, b in w.boxes().items() if p[0] >= 7}
    if connected(room) != 1:
        errors.append(f"edge room (inner corners, T stub): {connected(room)} separate bodies, expected 1")
    # cladding must be one closed ring by itself (the pillar is not allowed to bridge a gap)
    if connected(clad) != 1:
        errors.append(f"edge cladding (outer corners): {connected(clad)} separate bodies, expected 1")
    shapes = {p: tuple(c) for p, c in w.cells.items()}
    want = {(0, 0): ("north", "inner_left"), (4, 0): ("north", "inner_right"), (0, 3): ("west", "inner_left"),
            (4, 3): ("east", "inner_right"), (2, 0): ("north", "inner_left"),
            (7, 0): ("east", "outer_right"), (9, 0): ("south", "outer_right"),
            (7, 2): ("north", "outer_right"), (9, 2): ("west", "outer_right")}
    for pos, exp in want.items():
        if shapes.get(pos) != exp:
            errors.append(f"edge scene: cell {pos} is {shapes.get(pos)}, expected {exp}")
    straight = [p for p, c in shapes.items() if c[1] == "straight"]
    print(f"edge scene: {len(shapes)} panels, {len(shapes) - len(straight)} corners; "
          + ", ".join(f"{p}={c[0]}/{c[1]}" for p, c in sorted(shapes.items()) if c[1] != "straight"))
    # removing a cladding face lets its corner posts fall back to straight walls
    w2, _ = scene_edge()
    w2.remove((8, 0))
    for pos in ((7, 0), (9, 0)):
        if w2.cells[pos][1] != "straight" and w2.auto(pos, w2.cells[pos][0]) == "straight":
            errors.append(f"edge scene: post {pos} did not fall back after its wall was removed")

    # a second panel in a cell that holds a straight one: the corner, in that cell
    w3 = EdgeWorld()
    w3.place((0, 0), "north")
    w3.place((0, 0), "west")
    w3.place((5, 0), "south")
    w3.place((5, 0), "west")
    if tuple(w3.cells[(0, 0)]) != ("north", "inner_left") or tuple(w3.cells[(5, 0)]) != ("south", "inner_right"):
        errors.append(f"second panel in a cell: {w3.cells}")

    if errors:
        print("FAILED")
        for e in errors:
            print("  " + e)
        sys.exit(1)
    print("all checks passed")
    if "--no-render" not in sys.argv:
        render_scenes(centre, lone, w, pillar)
        print("previews written to tools/previews/material_panel_*.png")


if __name__ == "__main__":
    main()
