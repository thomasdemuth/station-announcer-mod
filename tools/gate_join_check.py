#!/usr/bin/env python3
"""Truth table + previews for the fare-control JOIN RULE (GateSection.ownsPost,
GateWallBlock.withNeighbours, the doors' withNeighbours).

This is a line-for-line Python mirror of the Java rule, run three ways:

  1. a pair table: every pairing of bars / grille / door / track gate, every
     facing pairing, BOTH placement orders - who draws the post on the shared
     boundary, and that it is exactly one;
  2. random runs (mixed kinds and facings, corners and crosses) placed in random
     orders through a vanilla-style neighbour-update cascade - the settled
     states must not depend on the order, and no boundary may hold two posts;
  3. previews: the settled states are resolved through the GENERATED blockstate
     files and rendered (tools/previews/gate_reversed_*.png, gate_cross_*.png).

    python3 tools/gate_join_check.py [--no-render]
"""
import itertools
import os
import random
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

KIND_POOL = ["bars", "bars", "grille", "grille", "door", "staff", "gate"]
N, E, S, W = "north", "east", "south", "west"
VEC = {N: (0, -1), E: (1, 0), S: (0, 1), W: (-1, 0)}
CW = {N: E, E: S, S: W, W: N}
CCW = {v: k for k, v in CW.items()}
OPP = {N: S, S: N, E: W, W: E}
AXIS = {N: "z", S: "z", E: "x", W: "x"}   # the facing's axis (the run is across it)

# kind -> (block id, is wall, postEvery)
KINDS = {
    "bars": ("gate_scroll", True, 1),
    "grille": ("gate_grille", True, 3),
    "door": ("emergency_exit_door", False, 0),
    "staff": ("employee_door_mesh", False, 0),
    "gate": ("track_warning_sign_gate", False, 0),
}


def off(pos, d, n=1):
    return (pos[0] + VEC[d][0] * n, pos[1], pos[2] + VEC[d][1] * n)


class World:
    """pos -> cell {kind, facing, hinge}; states pos -> property dict."""

    def __init__(self):
        self.cells = {}
        self.states = {}

    # ---- GateSection
    def joins(self, pos, facing):
        c = self.cells.get(pos)
        return c is not None and AXIS[c["facing"]] == AXIS[facing]

    def owns_post(self, door, facing, toward, pos):
        c = self.cells[pos]
        other = c["facing"]
        if c["kind"] == "gate":
            hinge_edge = CCW[other] if c["hinge"] == "left" else CW[other]
            return hinge_edge != OPP[toward]
        other_door = not KINDS[c["kind"]][1]
        if door != other_door:
            return door
        if other == facing:
            return toward == CCW[facing]
        return facing in (N, E)

    # ---- GateWallBlock
    def bend_of(self, pos):
        return self.states.get(pos, {}).get("bend", "none")

    def corner_arm_reaches(self, pos, facing, toward):
        c = self.cells.get(pos)
        if c is None or not KINDS[c["kind"]][1] or AXIS[c["facing"]] == AXIS[facing]:
            return False
        bend, front = self.bend_of(pos), c["facing"]
        return (bend in ("front", "both") and front == OPP[toward]) or \
               (bend in ("back", "both") and front == toward)

    def run_continues(self, pos, facing, toward):
        return self.joins(pos, facing) or self.corner_arm_reaches(pos, facing, toward)

    def perpendicular(self, pos, facing):
        c = self.cells.get(pos)
        return c is not None and AXIS[c["facing"]] != AXIS[facing]

    def wall_draws(self, every, facing, toward, pos, spaced):
        c = self.cells.get(pos)
        if self.corner_arm_reaches(pos, facing, toward) or (
                self.joins(pos, facing) and KINDS[c["kind"]][1] and self.bend_of(pos) != "none"):
            return every == 1
        if not self.joins(pos, facing):
            return True
        if not self.owns_post(False, facing, toward, pos):
            return False
        return c["kind"] == "gate" or spaced

    def compute(self, pos):
        c = self.cells[pos]
        facing = c["facing"]
        right, left = CW[facing], CCW[facing]
        _, wall, every = KINDS[c["kind"]]
        if c["kind"] == "gate":
            return {"facing": facing, "hinge": c["hinge"], "open": "false"}
        if not wall:
            draw_l = not self.joins(off(pos, left), facing) or self.owns_post(True, facing, left, off(pos, left))
            draw_r = not self.joins(off(pos, right), facing) or self.owns_post(True, facing, right, off(pos, right))
            return {"facing": facing, "left_post": b(draw_l), "right": b(not draw_r)}
        distance = 0
        while distance < 48 and self.joins(off(pos, left, distance + 1), facing):
            distance += 1
        front = self.perpendicular(off(pos, facing), facing)
        back = self.perpendicular(off(pos, OPP[facing]), facing)
        bend = ("both" if back else "front") if front else ("back" if back else "none")
        draw_l = self.wall_draws(every, facing, left, off(pos, left), distance % every == 0)
        draw_r = self.wall_draws(every, facing, right, off(pos, right), (distance + 1) % every == 0)
        right_flag = (not draw_r) if bend == "none" else self.run_continues(off(pos, right), facing, right)
        up, down = (pos[0], pos[1] + 1, pos[2]), (pos[0], pos[1] - 1, pos[2])
        return {"facing": facing, "up": b(self.joins(up, facing)), "down": b(self.joins(down, facing)),
                "left": b(self.run_continues(off(pos, left), facing, left)), "right": b(right_flag),
                "post": b(draw_l), "bend": bend}

    # ---- vanilla-style placement: own state, then neighbour updates cascade
    def place(self, pos, kind, facing, hinge="left"):
        self.cells[pos] = {"kind": kind, "facing": facing, "hinge": hinge}
        self.states[pos] = self.compute(pos)
        queue = [pos]
        while queue:
            p = queue.pop(0)
            for d in (N, E, S, W):
                for q in (off(p, d),):
                    if q in self.cells:
                        new = self.compute(q)
                        if new != self.states[q]:
                            self.states[q] = new
                            queue.append(q)
            for q in ((p[0], p[1] + 1, p[2]), (p[0], p[1] - 1, p[2])):
                if q in self.cells:
                    new = self.compute(q)
                    if new != self.states[q]:
                        self.states[q] = new
                        queue.append(q)
        self.respace(pos)

    def respace(self, pos):
        """GateSection.respace: re-space the walls of the runs through pos."""
        for d in (N, E, S, W):
            cell = pos
            for _ in range(48):
                cell = off(cell, d)
                if cell not in self.cells:
                    break
                if KINDS[self.cells[cell]["kind"]][1]:
                    self.states[cell] = self.compute(cell)

    # ---- which posts stand on which boundary: {(boundary): [who]}
    def posts(self):
        out = {}
        for pos, c in self.cells.items():
            st, facing = self.states[pos], c["facing"]
            sides = []
            if c["kind"] == "gate":
                sides.append(CCW[facing] if c["hinge"] == "left" else CW[facing])
            elif KINDS[c["kind"]][1]:
                if st["bend"] == "none":
                    if st["post"] == "true":
                        sides.append(CCW[facing])
                    if st["right"] == "false":
                        sides.append(CW[facing])
            else:
                if st["left_post"] == "true":
                    sides.append(CCW[facing])
                if st["right"] == "false":
                    sides.append(CW[facing])
            for d in sides:
                q = off(pos, d)
                out.setdefault(tuple(sorted((pos, q))), []).append(c["kind"] + "@" + str(pos[0]))
        return out


def b(v):
    return "true" if v else "false"


def build(order, spec):
    w = World()
    for i in order:
        w.place(*spec[i])
    return w


def pair_table():
    print("PAIR TABLE - run along x, A at x=0 (west), B at x=1 (east); 'N'/'S' = facing")
    print("%-9s %-9s  %-22s %s" % ("A", "B", "post on shared boundary", "orders agree"))
    variants = [("bars", "left"), ("grille", "left"), ("door", "left"), ("gate", "left"), ("gate", "right")]
    bad = 0
    for (ka, ha), (kb, hb) in itertools.product(variants, repeat=2):
        for fa, fb in itertools.product((N, S), repeat=2):
            spec = [((0, 0, 0), ka, fa, ha), ((1, 0, 0), kb, fb, hb)]
            w1, w2 = build((0, 1), spec), build((1, 0), spec)
            same = w1.states == w2.states
            who = w1.posts().get(((0, 0, 0), (1, 0, 0)), [])
            name = lambda k, f, h: "%s%s %s" % (k, "/" + h[0].upper() if k == "gate" else "", f[0].upper())
            if ka == "gate" and kb == "gate":
                ok = len(who) <= 2            # two hinge posts are two real posts, 2 px apart
            elif "grille" in (ka, kb) and "door" not in (ka, kb) and "gate" not in (ka, kb):
                ok = len(who) <= 1            # grille posts only every third block
            else:
                ok = len(who) == 1
            bad += (not ok) or (not same)
            print("%-9s %-9s  %-22s %s%s" % (name(ka, fa, ha), name(kb, fb, hb),
                                             ", ".join(who) or "-", "yes" if same else "NO",
                                             "" if ok else "   <-- WRONG COUNT"))
    return bad


def random_runs(rounds=4000, seed=7):
    rng = random.Random(seed)
    bad = 0
    for _ in range(rounds):
        spec = []
        n = rng.randint(2, 7)
        for x in range(n):
            kind = rng.choice(KIND_POOL)
            spec.append(((x, 0, 0), kind, rng.choice((N, S)), rng.choice(("left", "right"))))
        # sometimes a crossing run through a wall cell (corner / T / cross)
        if rng.random() < 0.5:
            cx = rng.randrange(n)
            if KINDS[spec[cx][1]][1]:
                for dz in rng.choice(((-1,), (1,), (-1, 1), (-2, -1, 1), (-2, -1, 1, 2))):
                    spec.append(((cx, 0, dz), rng.choice([k for k in KIND_POOL if KINDS[k][1]]), rng.choice((E, W)), "left"))
        orders = [list(range(len(spec)))] + [rng.sample(range(len(spec)), len(spec)) for _ in range(3)]
        worlds = [build(o, spec) for o in orders]
        if any(w.states != worlds[0].states for w in worlds[1:]):
            bad += 1
            print("ORDER DEPENDENT:", spec)
            continue
        for boundary, who in worlds[0].posts().items():
            kinds = [worlds[0].cells[p]["kind"] for p in boundary if p in worlds[0].cells]
            limit = 2 if kinds == ["gate", "gate"] else 1
            if len(who) > limit:
                bad += 1
                print("DOUBLE POST", boundary, who, spec)
        # a door always stands between two posts
        for pos, c in worlds[0].cells.items():
            if c["kind"] in ("door", "staff"):
                for d in (CW[c["facing"]], CCW[c["facing"]]):
                    if len(worlds[0].posts().get(tuple(sorted((pos, off(pos, d)))), [])) != 1:
                        bad += 1
                        print("DOOR WITHOUT ITS POST", pos, d, spec)
    print("random runs: %d layouts x 4 placement orders, %d problems" % (rounds, bad))
    return bad


# --------------------------------------------------------------------------- previews

def scene_of(world, extra=None):
    import render_scene as R
    scene = []
    for pos, c in world.cells.items():
        props = dict(world.states[pos])
        block = KINDS[c["kind"]][0]
        if c["kind"] in ("door", "staff"):
            props.update(half=c.get("half", "lower"), open="false", powered="false", alarm="false")
        R.place(scene, block, props, pos)
    return scene


def stacked(spec, height=2):
    """Walls stacked `height` high; doors take their two halves."""
    w = World()
    for pos, kind, facing, hinge in spec:
        for y in range(height):
            if kind == "gate" and y:
                continue
            w.place((pos[0], y, pos[2]), kind, facing, hinge)
            if kind in ("door", "staff"):
                w.cells[(pos[0], y, pos[2])]["half"] = "upper" if y else "lower"
    return w


def previews():
    import render_scene as R
    out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "previews")
    run = lambda kinds: [((x, 0, 0), k, f, "left") for x, (k, f) in enumerate(kinds)]
    shots = {
        "gate_reversed_bars_door": run([("bars", N)] * 3 + [("door", S)] + [("bars", N)] * 3),
        "gate_reversed_grille_staff": run([("grille", N)] * 3 + [("staff", S)] + [("grille", N)] * 4),
        "gate_reversed_walls": run([("bars", N)] * 2 + [("bars", S)] * 2 + [("grille", N)] * 3 + [("grille", S)] * 3),
        "gate_reversed_doors": run([("bars", N), ("door", N), ("door", S), ("staff", S), ("staff", N), ("bars", S)]),
    }
    for kind in ("bars", "grille"):
        cross = [((x, 0, 0), kind, N, "left") for x in range(-2, 3)]
        cross += [((0, 0, z), kind, E, "left") for z in (-2, -1, 1, 2)]
        shots["gate_cross_" + kind] = cross
    for name, spec in shots.items():
        w = stacked(spec)
        scene = scene_of(w)
        for view, (yaw, pitch) in (("", (205, 20)), ("_back", (25, 20)), ("_top", (200, 78))):
            if view == "_top" and "cross" not in name:
                continue
            path = os.path.join(out, name + view + ".png")
            R.render(scene, path, yaw=yaw, pitch=pitch, size=1400)
            print("wrote", path)


if __name__ == "__main__":
    problems = pair_table() + random_runs()
    print("JOIN RULE:", "OK" if not problems else "%d PROBLEMS" % problems)
    if "--no-render" not in sys.argv:
        previews()
    sys.exit(1 if problems else 0)
