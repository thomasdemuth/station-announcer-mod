#!/usr/bin/env python3
"""ESI canopy roofs - GENERATED assets (never hand-edit the output). Called
from gen_esi_theme.build(); run gen_el2_assets.py (which runs everything).

Thomas (2026-10-31, with photos of 39 Av - Dutch Kills and Astoria Blvd):
"the roof should look more like this, and we should have a flat roof variant".
The ESI canopies are NOT the classic 22.5-degree gable recoloured:

  - a very shallow pitch (here 2.5 px per block, ~9 degrees) or flat,
  - a clean honey wood soffit, planks along the platform - no grid of ties,
  - the Warren lattice frieze along the LONG sides, under a deep silver fascia,
  - open run ends: just the deck edge and a silver barge board (no truss panel),
  - steel cross frames only where posts carry them (BEAM), and a hanger rod
    down to the cell bottom over a hung fixture (HANG) - see mtr/EsiCanopy.

Block model elements can only rotate by 0 / 22.5 / 45 degrees, so a shallow
slope cannot be one rotated slab. The deck is a HEIGHTFIELD of 2 px bands,
each flat, one step (RISE/8 = 0.31 px) apart. The bands sit exactly on the
soffit's plank joints (4 texels of a 32 px sprite = 2 px), so from below the
steps vanish into the board lines; from above they are faint lines across the
standing seams. Hips, peaks and valleys are the same heightfield with min/max
of the two slopes, which the generic tiler handles for free.

Frame: authored for AXIS = x (ridge along x, slope across z); a `pos` cell
descends toward +z (eave + frieze at z = 16), `neg` = mirror, `crown` peaks
on its centre line. Axis z = the same models turned y=90 (ElRoofBlock maps
pos/neg onto world directions). Heights: eave underside BASE = 6 px like the
classic roof, so posts, walls and fixtures line up with both kits.
"""

import os

import gen_el2_assets as K

MOD = K.MOD
BASE = 6.0
RISE = 2.5            # px per block of run; EsiRoofBlock.PITCH = atan(2.5 / 16)
T = 1.2               # deck thickness
MAX_LEVEL = 3
OVER = 3.0            # eave overhang past the block (deck, then fascia)
GABLE = 2.0           # gable-end overhang (run ends)
FASCIA_Y0 = 3.0       # deep fascia band
FASCIA_D = 0.8        # fascia thickness

TEX = {"roof": "esi_roof", "soffit": "esi_soffit", "trim": "esi_trim", "steel": "esi_steel",
       "lattice": "esi_lattice"}


# ---------------------------------------------------------------------------
# heightfield deck
# ---------------------------------------------------------------------------

def edges(a, b, step=2.0):
    """Band edges from a to b on the even-px grid (so bands align with the plank joints)."""
    out = [a]
    v = (int(a // step) + 1) * step
    while v < b - 1e-6:
        out.append(v)
        v += step
    out.append(b)
    return out


def wrap(a, b):
    """A uv window inside 0..16 for a span that may lie in an overhang."""
    if a < 0:
        return a + 16, b + 16
    if b > 16:
        return a - 16, b - 16
    return a, b


def tiles(hfun, xr, zr):
    """Flat boxes approximating the surface h(x, z) (deck UNDERSIDE height) on
    2 px bands, merged along x then along z; never merged across the block
    edges 0 / 16 (overhang boxes keep their own uv windows)."""
    rows = []
    xe, ze = edges(*xr), edges(*zr)
    for z0, z1 in zip(ze, ze[1:]):
        runs = []
        for x0, x1 in zip(xe, xe[1:]):
            h = round(hfun((x0 + x1) / 2, (z0 + z1) / 2), 4)
            if runs and runs[-1][2] == h and runs[-1][1] == x0 and x0 not in (0, 16):
                runs[-1][1] = x1
            else:
                runs.append([x0, x1, h])
        rows.append((z0, z1, runs))
    boxes, open_ = [], {}
    for z0, z1, runs in rows:
        new = {}
        for x0, x1, h in runs:
            key = (x0, x1, h)
            b = open_.get(key)
            if b is not None and b[3] == z0 and z0 not in (0, 16):
                b[3] = z1
            else:
                b = [x0, x1, z0, z1, h]
                boxes.append(b)
            new[key] = b
        open_ = new
    return boxes


FACE_DIR = {"north": (0, -1), "south": (0, 1), "west": (-1, 0), "east": (1, 0)}


def deck(hfun, xr, zr):
    """The deck as flat 2 px bands. The tiny step faces between bands are
    classified by the neighbour beyond them (sampled from the surface just
    outside the box, so a cell's boundary steps match the next cell's):
      - neighbour LOWER: the face is a riser of the roof TOP - roof sheet
        texture in a separate shade:false element, so it is exactly as
        bright as the up faces and the steps don't draw a grid;
      - neighbour HIGHER: it is a step of the SOFFIT - drawn with the
        plank-joint row of the wood texture (the steps sit on the joints);
      - level neighbour (run ends, block edges): plain silver trim."""
    els = []
    for x0, x1, z0, z1, h in tiles(hfun, xr, zr):
        u0, u1 = wrap(x0, x1)
        v0, v1 = wrap(z0, z1)
        cx, cz = (x0 + x1) / 2, (z0 + z1) / 2
        main = {"up": [u0, v0, u1, v1], "down": [u0, v0, u1, v1]}
        tex = {"up": "#roof", "down": "#soffit", "*": "#trim"}
        riser = {}
        for f, (dx, dz) in FACE_DIR.items():
            px = x1 + 1 if dx > 0 else x0 - 1 if dx < 0 else cx
            pz = z1 + 1 if dz > 0 else z0 - 1 if dz < 0 else cz
            nh = round(hfun(px, pz), 4)
            a, b = (u0, u1) if f in ("north", "south") else (v0, v1)
            if nh < h - 1e-3:
                riser[f] = [a, v0 if f in ("north", "south") else u0, b, (v0 if f in ("north", "south") else u0) + 0.3]
            elif nh > h + 1e-3:
                main[f] = [a, 0, b, 0.4]
                tex[f] = "#soffit"
            else:
                main[f] = [a, 6, b, 6 + T]
        els.append(K.box(x0, h, z0, x1, h + T, z1, tex, uv=main, faces=list(main)))
        if riser:
            els.append(K.box(x0, h, z0, x1, h + T, z1, "#roof", uv=riser, faces=list(riser), shade_=False))
    return els


# soffit height profiles (authored frame), level L
def h_pos(L):
    return lambda z: BASE + RISE * (L + 1 - z / 16.0)


def h_neg(L):
    return lambda z: BASE + RISE * (L + z / 16.0)


def h_crown(L):
    return lambda z: BASE + RISE * (L + 0.5 - abs(z - 8) / 16.0)


def profile(side, L):
    return {"pos": h_pos, "neg": h_neg, "crown": h_crown}[side](L)


def zrange(side, L):
    """Crosswise extent of a cell's deck: eave overhang on the level-0 eave side(s)."""
    lo = -OVER if L == 0 and side in ("neg", "crown") else 0.0
    hi = 16 + OVER if L == 0 and side in ("pos", "crown") else 16.0
    return lo, hi


# ---------------------------------------------------------------------------
# eave: frieze + fascia (authored on the +z eave)
# ---------------------------------------------------------------------------

def fascia_top(hfun):
    return hfun(16 + OVER - 0.5) + T + 0.3


def fascia(fx0, fx1, top):
    w = fx1 - fx0
    return K.box(fx0, FASCIA_Y0, 16 + OVER, fx1, top, 16 + OVER + FASCIA_D, "#trim",
                 uv={"north": [0, 2, min(16, w), 2 + top - FASCIA_Y0], "south": [0, 2, min(16, w), 2 + top - FASCIA_Y0],
                     "up": [0, 0, min(16, w), FASCIA_D], "down": [0, 0, min(16, w), FASCIA_D],
                     "east": [0, 2, FASCIA_D, 2 + top - FASCIA_Y0], "west": [0, 2, FASCIA_D, 2 + top - FASCIA_Y0]})


def frieze_z(x0=0.0, x1=16.0, fx0=None, fx1=None, hfun=None):
    """Lattice frieze under the eave (z 14.4..16, chords x0..x1) and the deep
    silver fascia at the overhang edge (z 19..19.8, fx0..fx1). The top chord
    reaches into the deck (no slit under the soffit); the fascia's top covers
    the deck edge."""
    s, l = "#steel", "#lattice"
    hfun = hfun or h_pos(0)
    fx0 = x0 if fx0 is None else fx0
    fx1 = x1 if fx1 is None else fx1
    return [
        K.box(x0, 0, 14.4, x1, 1.4, 16, s, uv={"north": [0, 14.6, 16, 16], "south": [0, 14.6, 16, 16],
                                              "up": [0, 14.4, 16, 16], "down": [0, 14.4, 16, 16],
                                              "east": [14.4, 14.6, 16, 16], "west": [14.4, 14.6, 16, 16]}),
        K.box(x0, BASE - 1.4, 14.4, x1, BASE + 0.3, 16, s, uv={"north": [0, 10, 16, 11.7], "south": [0, 10, 16, 11.7],
                                                              "down": [0, 14.4, 16, 16], "east": [14.4, 10, 16, 11.7],
                                                              "west": [14.4, 10, 16, 11.7]},
              faces=["north", "south", "down", "east", "west"]),
        K.box(x0, 1.4, 15, x1, BASE - 1.4, 15.4, l, uv={"north": [0, 4, 16, 12], "south": [0, 4, 16, 12]},
              faces=["north", "south"]),
        fascia(fx0, fx1, fascia_top(hfun)),
    ]


def frieze_end_cap(at_neg_x, hfun=None):
    """Where the frieze stops at an open run end: a steel end post over the
    chord ends, and the fascia carried round the corner under the gable overhang."""
    hfun = hfun or h_pos(0)
    post = K.box(-0.1, 0.1, 14.2, 1.3, BASE + 0.1, 16.2, "#steel", uv=[0, 9.9, 1.4, 15.9])
    els = [post, fascia(-GABLE - FASCIA_D, 0, fascia_top(hfun))]
    return els if at_neg_x else [mirror_x(e) for e in els]


def transpose(el):
    """Reflect an unrotated element across the x = z diagonal (a +z eave
    becomes a +x eave): swap the axes and the face names."""
    import json
    e = json.loads(json.dumps(el))
    assert "rotation" not in e
    f, t = e["from"], e["to"]
    e["from"] = [f[2], f[1], f[0]]
    e["to"] = [t[2], t[1], t[0]]
    m = {"north": "west", "west": "north", "south": "east", "east": "south", "up": "up", "down": "down"}
    faces = {}
    for name, face in e["faces"].items():
        face = dict(face)
        if name in ("up", "down"):
            u0, v0, u1, v1 = face["uv"]
            face["uv"] = [v0, u0, v1, u1]
        faces[m[name]] = face
    e["faces"] = faces
    return e


def mirror_x(el):
    return K.mirror_x(el)


def mirror_z(el):
    return K.mirror_z(el)


# ---------------------------------------------------------------------------
# run ends: gable overhang + barge board (authored at the -x end)
# ---------------------------------------------------------------------------

def barge(hfun, zr):
    """Silver barge board following the profile, outside the gable overhang."""
    els = []
    x0, x1 = -GABLE - FASCIA_D, -GABLE
    for _x0, _x1, z0, z1, h in tiles(lambda x, z: hfun(z), (0, 2), zr):
        v0, v1 = wrap(z0, z1)
        els.append(K.box(x0, h - 1.6, z0, x1, h + T + 0.3, z1, "#trim",
                         uv={"east": [v0, 2, v1, 5.1], "west": [v0, 2, v1, 5.1], "up": [0, v0, FASCIA_D, v1],
                             "down": [0, v0, FASCIA_D, v1], "north": [0, 2, FASCIA_D, 5.1],
                             "south": [0, 2, FASCIA_D, 5.1]}))
    return els


def end_piece(side, L, at_neg_x):
    hfun = profile(side, L)
    zr = zrange(side, L)
    els = deck(lambda x, z: hfun(z), (-GABLE, 0), zr) + barge(hfun, zr)
    if L == 0:
        if side in ("pos", "crown"):
            els += frieze_end_cap(True)
        if side in ("neg", "crown"):
            els += [mirror_z(e) for e in frieze_end_cap(True)]
    return els if at_neg_x else [mirror_x(e) for e in els]


# ---------------------------------------------------------------------------
# cross frame (BEAM) and hanger (HANG)
# ---------------------------------------------------------------------------

def frame(hfun, z0=0.0, z1=16.0, lattice=True):
    """Cross frame across the roof at the cell centre (x 6.4..9.6), carried
    by the posts: flat bottom chord on the cell bottom (posts bear on it), a
    web up to the soffit - open Warren lattice under the gable like the
    frieze (the 1917 frames the ESI kept), a plate under the flat roof
    (39 Av's dark beams) - and a top chord just under the soffit, stepped
    with the deck."""
    s = "#steel"
    els = [K.box(6.4, 0, z0, 9.6, 1.2, z1, s, uv={"down": [6.4, 0, 9.6, 16], "up": [6.4, 0, 9.6, 16],
                                                 "east": [0, 14.8, 16, 16], "west": [0, 14.8, 16, 16],
                                                 "north": [6.4, 14.8, 9.6, 16], "south": [6.4, 14.8, 9.6, 16]})]
    for _x0, _x1, a, b, h in tiles(lambda x, z: hfun(z), (0, 2), (z0, z1)):
        top = h - 1.0
        if lattice:
            els.append(K.box(7.8, 1.2, a, 8.2, top, b, "#lattice", faces=["east", "west"],
                             uv={"east": [a, max(0, 16 - (top - 1.2) - 2), b, 14], "west": [b, max(0, 16 - (top - 1.2) - 2), a, 14]}))
        else:
            els.append(K.box(7.4, 1.2, a, 8.6, top, b, s, faces=["east", "west", "north", "south"],
                             uv={"east": [a, 16 - top, b, 14.8], "west": [a, 16 - top, b, 14.8],
                                 "north": [7.4, 4, 8.6, 10], "south": [7.4, 4, 8.6, 10]}))
        els.append(K.box(6.4, top, a, 9.6, h - 0.02, b, s,
                         uv={"down": [6.4, a, 9.6, b], "up": [6.4, a, 9.6, b], "east": [a, 2, b, 3],
                             "west": [a, 2, b, 3], "north": [6.4, 2, 9.6, 3], "south": [6.4, 2, 9.6, 3]}))
    return els


def hanger(top):
    """Mounting plate on the cell bottom at the centre + a rod up to the soffit."""
    s = "#steel"
    return [
        K.box(6, 0.03, 6, 10, 0.8, 10, s, uv={"down": [6, 6, 10, 10], "up": [6, 6, 10, 10],
                                              "north": [6, 15, 10, 15.8], "south": [6, 15, 10, 15.8],
                                              "east": [6, 15, 10, 15.8], "west": [6, 15, 10, 15.8]}),
        K.box(7.25, 0.8, 7.25, 8.75, top, 8.75, s, faces=["north", "south", "east", "west"],
              uv=[7.25, 16 - top, 8.75, 15.2]),
    ]


# ---------------------------------------------------------------------------
# gable models
# ---------------------------------------------------------------------------

def name(*parts):
    return "esi/esi_roof_" + "_".join(str(p) for p in parts)


def write(n, els):
    K.model(n, els, {k: "esi/" + v for k, v in TEX.items()}, ao=False)
    return n


def eave(side, L):
    if L:
        return []
    els = []
    if side in ("pos", "crown"):
        els += frieze_z()
    if side in ("neg", "crown"):
        els += [mirror_z(e) for e in frieze_z()]
    return els


def ridge_cap(y, z0, z1):
    return K.box(0, y - 0.3, z0, 16, y + 0.6, z1, "#trim",
                 uv={"up": [0, z0, 16, z1], "down": [0, z0, 16, z1], "north": [0, 2, 16, 2.9],
                     "south": [0, 2, 16, 2.9], "east": [z0, 2, z1, 2.9], "west": [z0, 2, z1, 2.9]})


def gable_models():
    out = []
    for L in range(MAX_LEVEL + 1):
        for side in ("pos", "neg", "crown"):
            hfun = profile(side, L)
            els = deck(lambda x, z, f=hfun: f(z), (0, 16), zrange(side, L)) + eave(side, L)
            if side == "crown":
                els.append(ridge_cap(hfun(7) + T, 6, 10))
            out.append(write(name(side, L), els))
            for end, at_neg in (("neg", True), ("pos", False)):
                out.append(write(name("end", side, L, end), end_piece(side, L, at_neg)))
            out.append(write(name("frame", side, L), frame(hfun)))
        # even width: the two middle rows meet at a ridge on their shared high edge
        top = BASE + RISE * (L + 1) - RISE / 16.0 + T
        out.append(write(name("ridge", "pos", L), [ridge_cap(top, 0, 1.6)]))
        out.append(write(name("ridge", "neg", L), [mirror_z(ridge_cap(top, 0, 1.6))]))
        out.append(write(name("hang", L), hanger(BASE + RISE * (L + 0.5))))
        # hips: our slab descends +z, the perpendicular roof +x (high corner at 0,0)
        hz, hx = h_pos(L), h_pos(L)
        zr = (0, 16 + OVER) if L == 0 else (0, 16)
        hip = deck(lambda x, z: min(hz(z), hx(x)), zr, zr)
        if L == 0:
            hip += frieze_z(0, 14.4, 0, 16 + OVER + FASCIA_D) + [transpose(e) for e in frieze_z(0, 16, 0, 16 + OVER)]
        out.append(write(name("hip", "pos", "pos", L), hip))
        out.append(write(name("hip", "neg", "pos", L), [mirror_z(e) for e in hip]))
        out.append(write(name("hip", "pos", "neg", L), [mirror_x(e) for e in hip]))
        out.append(write(name("hip", "neg", "neg", L), [mirror_x(mirror_z(e)) for e in hip]))
        # peak: crown meets crown - a shallow pyramid
        hc = h_crown(L)
        pr = (-OVER, 16 + OVER) if L == 0 else (0, 16)
        peak = deck(lambda x, z: min(hc(z), hc(x)), pr, pr)
        if L == 0:
            fz = frieze_z(1.6, 14.4, -OVER - FASCIA_D, 16 + OVER + FASCIA_D)
            fx = [transpose(e) for e in frieze_z(0, 16, -OVER, 16 + OVER)]
            peak += fz + [mirror_z(e) for e in fz] + fx + [mirror_x(e) for e in fx]
        out.append(write(name("peak", L), peak))
        # valleys: our slab plus the perpendicular roof's slab crossing our cell
        # (max surface); along pos = it descends toward +x
        for side in ("pos", "neg"):
            hfun = profile(side, L)
            for along, hxv in (("pos", h_pos(L)), ("neg", h_neg(L))):
                els = deck(lambda x, z, f=hfun, g=hxv: max(f(z), g(x)), (0, 16), zrange(side, L)) + eave(side, L)
                out.append(write(name("valley", side, along, L), els))
    return out


def gable_blockstate():
    parts = []

    def ap(n, rot):
        a = {"model": f"{MOD}:block/{n}"}
        if rot:
            a["y"] = rot
        return a

    for axis, rot in (("x", 0), ("z", 90)):
        for L in range(MAX_LEVEL + 1):
            lv = str(L)
            for side in ("pos", "neg", "crown"):
                w = {"axis": axis, "side": side, "level": lv}
                if side == "crown":
                    parts.append({"when": dict(w, join="none|valley_pos|valley_neg|hip_pos|hip_neg"),
                                  "apply": ap(name(side, L), rot)})
                    parts.append({"when": dict(w, join="peak"), "apply": ap(name("peak", L), rot)})
                else:
                    parts.append({"when": dict(w, join="none|peak"), "apply": ap(name(side, L), rot)})
                    for along in ("pos", "neg"):
                        parts.append({"when": dict(w, join=f"hip_{along}"),
                                      "apply": ap(name("hip", side, along, L), rot)})
                        parts.append({"when": dict(w, join=f"valley_{along}"),
                                      "apply": ap(name("valley", side, along, L), rot)})
                for end in ("neg", "pos"):
                    parts.append({"when": dict(w, **{f"end_{end}": "true"}),
                                  "apply": ap(name("end", side, L, end), rot)})
                parts.append({"when": dict(w, beam="true", join="none|valley_pos|valley_neg"),
                              "apply": ap(name("frame", side, L), rot)})
            for side in ("pos", "neg"):
                parts.append({"when": {"axis": axis, "side": side, "level": lv, "ridge": "true"},
                              "apply": ap(name("ridge", side, L), rot)})
            parts.append({"when": {"axis": axis, "level": lv, "hang": "true"}, "apply": ap(name("hang", L), rot)})
    K.write_json(os.path.join(K.BLOCKSTATES, "esi_roof.json"), {"multipart": parts})


# ---------------------------------------------------------------------------
# flat roof
# ---------------------------------------------------------------------------

def fname(*parts):
    return "esi/esi_roof_flat_" + "_".join(str(p) for p in parts)


def flat_models():
    flat = lambda x, z: BASE
    out = []
    out.append(write(fname("deck"), deck(flat, (0, 16), (0, 16))))
    side = deck(flat, (0, 16), (16, 16 + OVER)) + frieze_z(hfun=lambda z: BASE)
    out.append(write(fname("side", "s"), side))
    out.append(write(fname("side", "n"), [mirror_z(e) for e in side]))
    end = deck(flat, (-GABLE, 0), (0, 16)) + barge(lambda z: BASE, (0, 16))
    out.append(write(fname("end", "w"), end))
    out.append(write(fname("end", "e"), [mirror_x(e) for e in end]))
    corner = (deck(flat, (-GABLE, 0), (16, 16 + OVER)) + barge(lambda z: BASE, (16, 16 + OVER))
              + frieze_end_cap(True, hfun=lambda z: BASE))
    out.append(write(fname("corner", "sw"), corner))
    out.append(write(fname("corner", "se"), [mirror_x(e) for e in corner]))
    out.append(write(fname("corner", "nw"), [mirror_z(e) for e in corner]))
    out.append(write(fname("corner", "ne"), [mirror_x(mirror_z(e)) for e in corner]))
    out.append(write(fname("frame"), frame(lambda z: BASE, lattice=False)))
    out.append(write(fname("hang"), hanger(BASE)))
    return out


def flat_blockstate():
    # model side -> world side per axis (axis z = y 90: model south->west, north->east, east->south, west->north)
    world = {"x": {"s": "south", "n": "north", "e": "east", "w": "west"},
             "z": {"s": "west", "n": "east", "e": "south", "w": "north"}}
    parts = []
    for axis, rot in (("x", 0), ("z", 90)):
        m = world[axis]

        def ap(n):
            a = {"model": f"{MOD}:block/{n}"}
            if rot:
                a["y"] = rot
            return a
        parts.append({"when": {"axis": axis}, "apply": ap(fname("deck"))})
        for s in ("s", "n"):
            parts.append({"when": {"axis": axis, m[s]: "false"}, "apply": ap(fname("side", s))})
        for e in ("e", "w"):
            parts.append({"when": {"axis": axis, m[e]: "false"}, "apply": ap(fname("end", e))})
        for s in ("s", "n"):
            for e in ("e", "w"):
                parts.append({"when": {"axis": axis, m[s]: "false", m[e]: "false"},
                              "apply": ap(fname("corner", s + e))})
        parts.append({"when": {"axis": axis, "beam": "true"}, "apply": ap(fname("frame"))})
        parts.append({"when": {"axis": axis, "hang": "true"}, "apply": ap(fname("hang"))})
    K.write_json(os.path.join(K.BLOCKSTATES, "esi_roof_flat.json"), {"multipart": parts})


# ---------------------------------------------------------------------------
# items
# ---------------------------------------------------------------------------

def items():
    hc = h_crown(0)
    g = deck(lambda x, z: hc(z), (0, 16), (-OVER, 16 + OVER)) + eave("crown", 0) + [ridge_cap(hc(7) + T, 6, 10)]
    write("esi/esi_roof_item", g)
    flat = lambda x, z: BASE
    fr = frieze_z(hfun=lambda z: BASE)
    f = deck(flat, (0, 16), (-OVER, 16 + OVER)) + fr + [mirror_z(e) for e in fr]
    write("esi/esi_roof_flat_item", f)
    for block in ("esi_roof", "esi_roof_flat"):
        K.write_json(os.path.join(K.ITEM_MODELS, block + ".json"), {
            "parent": f"{MOD}:block/esi/{block}_item",
            "display": {"gui": {"rotation": [30, 225, 0], "translation": [0, 1, 0], "scale": [0.5, 0.5, 0.5]}}})


def build():
    n = len(gable_models()) + len(flat_models())
    gable_blockstate()
    flat_blockstate()
    items()
    return n


# block property sets the blockstates may name (checked by gen_esi_theme.verify_props)
GABLE_PROPS = {"axis": {"x", "z"}, "side": {"pos", "neg", "crown"}, "level": {str(i) for i in range(MAX_LEVEL + 1)},
               "end_neg": {"true", "false"}, "end_pos": {"true", "false"}, "ridge": {"true", "false"},
               "join": {"none", "hip_pos", "hip_neg", "valley_pos", "valley_neg", "peak"},
               "beam": {"true", "false"}, "hang": {"true", "false"}}
FLAT_PROPS = {"axis": {"x", "z"}, "north": {"true", "false"}, "east": {"true", "false"},
              "south": {"true", "false"}, "west": {"true", "false"}, "beam": {"true", "false"},
              "hang": {"true", "false"}}
