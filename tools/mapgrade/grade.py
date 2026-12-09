#!/usr/bin/env python3
"""Objective grader for the Hertz export SVG.  grade.py FILE.svg [--json out.json] [--list]

Every check is a criterion taken from Thomas's hand-made Baker Metro PDF / the Hertz look:
clean lines that never break, few overlaps and crossings, one readable name per station
by its dot, no collisions, bullets beside lines, terminal squares at every end.
Prints a score card (each check: value, target, pass/fail) and the worst offenders."""
import re, sys, math, json
from collections import defaultdict
from PIL import ImageFont

SVG = sys.argv[1]
s = open(SVG).read()
FONTS = {}
def font(size, bold):
    k = (round(size * 4), bold)
    if k not in FONTS:
        FONTS[k] = ImageFont.truetype("/System/Library/Fonts/HelveticaNeue.ttc", max(1, int(round(size * 4))), index=1 if bold else 0)
    return FONTS[k]
def text_w(t, size, bold=False, spacing=0.0):
    return font(size, bold).getlength(t) / 4 + spacing * max(0, len(t) - 1)

def layer(name):
    i = s.find('<g id="%s"' % name)
    if i < 0: return ""
    # find the matching </g>
    depth = 0; j = i
    for m in re.finditer(r'<g\b|</g>', s[i:]):
        depth += 1 if m.group(0) == '<g' else -1
        if depth == 0: return s[i:i + m.end()]
    return s[i:]

def nums(d): return [float(x) for x in re.findall(r'-?\d+(?:\.\d+)?(?:e-?\d+)?', d)]
def path_pts(d):
    """polyline of an SVG path (M/L/C/Z; curves sampled)."""
    toks = re.findall(r'[MLCZmlcz]|-?\d+(?:\.\d+)?(?:e-?\d+)?', d)
    pts = []; i = 0; cmd = None; cur = (0, 0); subs = []; start = None
    while i < len(toks):
        t = toks[i]
        if t in 'MLCZmlcz': cmd = t; i += 1
        if cmd in 'Zz':
            if start: pts.append(start)
            continue
        if cmd == 'M':
            if pts: subs.append(pts)
            cur = (float(toks[i]), float(toks[i + 1])); i += 2; pts = [cur]; start = cur; cmd = 'L'
        elif cmd == 'L':
            cur = (float(toks[i]), float(toks[i + 1])); i += 2; pts.append(cur)
        elif cmd == 'C':
            c1 = (float(toks[i]), float(toks[i + 1])); c2 = (float(toks[i + 2]), float(toks[i + 3])); p = (float(toks[i + 4]), float(toks[i + 5])); i += 6
            for k in range(1, 9):
                u = k / 8; a = (1 - u) ** 3; b = 3 * (1 - u) ** 2 * u; c = 3 * (1 - u) * u * u; e = u ** 3
                pts.append((a * cur[0] + b * c1[0] + c * c2[0] + e * p[0], a * cur[1] + b * c1[1] + c * c2[1] + e * p[1]))
            cur = p
        else: i += 1
    if pts: subs.append(pts)
    return subs

def densify(pts, step=2.0):
    out = []
    for a, b in zip(pts, pts[1:]):
        L = math.hypot(b[0] - a[0], b[1] - a[1]); n = max(1, int(L / step))
        for k in range(n): out.append((a[0] + (b[0] - a[0]) * k / n, a[1] + (b[1] - a[1]) * k / n))
    if pts: out.append(pts[-1])
    return out

LV = lambda t: re.sub(r' \((?:Upper|Lower|Top|Middle)[^)]*\)', '', re.sub(r'_\d+_$', '', t))
W, H = [float(x) for x in re.search(r'viewBox="0 0 ([\d.]+) ([\d.]+)"', s).groups()]

# ---------------- lines ----------------
lines_layer = layer("Lines")
paths = []
nan_paths = 0
for gm in re.finditer(r'<g id="([^"]*)" i:layer="yes">', lines_layer):
    pass
cur_route = None
for m in re.finditer(r'<g id="([^"]*)" i:layer="yes">|<path id="([^"]*)" fill="none" stroke="(#[0-9a-fA-F]+)" stroke-width="([0-9.]+)"([^>]*?)d="([^"]+)"', lines_layer):
    if m.group(1) is not None:
        cur_route = m.group(1); continue
    name, col, w, rest, d = m.group(2), m.group(3).lower(), float(m.group(4)), m.group(5), m.group(6)
    if 'NaN' in d or 'Infinity' in d: nan_paths += 1; continue
    for sub in path_pts(d):
        if len(sub) < 2: continue
        paths.append(dict(name=name, route=cur_route, col=col, w=w, dash='dasharray' in rest, raw=sub, pts=densify(sub)))
main = [p for p in paths if p['w'] >= 6 and not p['dash']]
thin = [p for p in paths if not (p['w'] >= 6 and not p['dash'])]
LANE = max((p['w'] for p in main), default=12)

C = 8
grid = defaultdict(list)
for pi, p in enumerate(paths):
    for (x, y) in p['pts']: grid[(int(x // C), int(y // C))].append((x, y, pi))
def near_paths(x, y, r, filt=None):
    out = set(); R = int(r // C) + 1
    for dx in range(-R, R + 1):
        for dy in range(-R, R + 1):
            for (x2, y2, pj) in grid.get((int(x // C) + dx, int(y // C) + dy), []):
                if (x - x2) ** 2 + (y - y2) ** 2 < r * r and (filt is None or filt(paths[pj])): out.add(pj)
    return out

# station glyphs (parsed early: overlaps right at a glyph's rim are lines converging into it)
_st = layer("Stations"); _early = []
for _m in re.finditer(r' d="([^"]+)"', _st):
    _v = nums(_m.group(1)); _xs, _ys = _v[0::2], _v[1::2]
    if _xs: _early.append(((min(_xs) + max(_xs)) / 2, (min(_ys) + max(_ys)) / 2, max(max(_xs) - min(_xs), max(_ys) - min(_ys)) / 2))
def near_station(x, y):
    return any((x - cx) ** 2 + (y - cy) ** 2 < (r + LANE * 0.9) ** 2 for (cx, cy, r) in _early if r > 9)
# 1. overlaps between different-colour lines (drawn on top of each other)
res = defaultdict(int); where = defaultdict(list)
for pi, p in enumerate(paths):
    for (x, y) in p['pts']:
        hit = set()
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for (x2, y2, pj) in grid.get((int(x // C) + dx, int(y // C) + dy), []):
                    q = paths[pj]
                    if q['col'] == p['col']: continue
                    lim = (p['w'] + q['w']) / 2 * 0.8
                    if (x - x2) ** 2 + (y - y2) ** 2 < lim * lim: hit.add(pj)
        if hit and near_station(x, y): continue     # lines converging into a station glyph
        for pj in hit: res[(pi, pj)] += 1; where[(pi, pj)].append((x, y))
overlaps = []
for (pi, pj), n in res.items():
    if pi < pj:
        m_ = min(n, res.get((pj, pi), 0)); L = m_ * 2
        a, b = paths[pi], paths[pj]
        if L > 3 * max(a['w'], b['w']):
            xs = [q[0] for q in where[(pi, pj)]]; ys = [q[1] for q in where[(pi, pj)]]
            overlaps.append(dict(len=round(L), a=a['route'], b=b['route'], main=(a in main and b in main), box=[round(min(xs)), round(min(ys)), round(max(xs)), round(max(ys))]))
overlaps.sort(key=lambda o: -o['len'])

# 2. kinks: a sharp change of heading over a short run (not a fillet)
def heading(a, b): return math.atan2(b[1] - a[1], b[0] - a[0])
def angdiff(a, b):
    d = (a - b + math.pi) % (2 * math.pi) - math.pi
    return abs(d)
kinks = []; zigzags = []; min_radius = []
for p in main:
    pts = p['pts']
    if len(pts) < 8: continue
    # resample at 4 px
    rs = [pts[0]]; acc = 0
    for a, b in zip(pts, pts[1:]):
        acc += math.hypot(b[0] - a[0], b[1] - a[1])
        if acc >= 4: rs.append(b); acc = 0
    if len(rs) < 6: continue
    hs = [heading(a, b) for a, b in zip(rs, rs[1:])]
    k = 3   # compare headings 12 px apart
    for i in range(len(hs) - k):
        t = angdiff(hs[i], hs[i + k])
        if t > math.radians(50):
            kinks.append(dict(route=p['route'], name=p['name'], at=[round(rs[i + 1][0]), round(rs[i + 1][1])], deg=round(math.degrees(t))))
    # zigzag: turn one way then back within 40 px (S-wobble), each turn > 12 deg
    turns = []
    step = 5
    for i in range(0, len(hs) - step, step):
        d = (hs[i + step] - hs[i] + math.pi) % (2 * math.pi) - math.pi
        turns.append((d, rs[i + step]))
    for i in range(len(turns) - 2):
        d1, q1 = turns[i]; d2, q2 = turns[i + 2]
        if abs(d1) > math.radians(12) and abs(d2) > math.radians(12) and d1 * d2 < 0 and abs(turns[i + 1][0]) < math.radians(40):
            zigzags.append(dict(route=p['route'], name=p['name'], at=[round(q1[0]), round(q1[1])], deg=[round(math.degrees(d1)), round(math.degrees(d2))]))
# bumps: a lane that wanders sideways on an otherwise straight run (pinches at stations)
bumps = []
def perp(q, a, b):
    L = math.hypot(b[0] - a[0], b[1] - a[1]) or 1
    return abs((q[0] - a[0]) * (b[1] - a[1]) - (q[1] - a[1]) * (b[0] - a[0])) / L
for p in main:
    pts = p['pts']
    rs = [pts[0]]; acc = 0
    for a, b in zip(pts, pts[1:]):
        acc += math.hypot(b[0] - a[0], b[1] - a[1])
        if acc >= 4: rs.append(b); acc = 0
    if rs[-1] != pts[-1]: rs.append(pts[-1])
    if len(rs) < 16: continue
    # interior humps
    for i in range(0, len(rs) - 15, 3):
        a, b = rs[i], rs[i + 15]
        if angdiff(heading(rs[i], rs[i + 4]), heading(rs[i + 11], rs[i + 15])) > math.radians(4): continue
        dev = max(perp(q, a, b) for q in rs[i + 1:i + 15])
        if dev > 1.6: bumps.append(dict(route=p['route'], name=p['name'], at=[round(rs[i + 7][0]), round(rs[i + 7][1])], dev=round(dev, 1)))
    # ends that veer off the run's line (a pinch into a station)
    for seq in (rs, rs[::-1]):
        a, b = seq[-16], seq[-8]
        if angdiff(heading(seq[-16], seq[-12]), heading(seq[-12], seq[-8])) > math.radians(3): continue
        dev = perp(seq[-1], a, b)
        if 1.6 < dev and dev < 12: bumps.append(dict(route=p['route'], name=p['name'], at=[round(seq[-1][0]), round(seq[-1][1])], dev=round(dev, 1)))
def dedupe(items, r=30):
    out = []
    for it in items:
        if not any(o['route'] == it['route'] and math.hypot(o['at'][0] - it['at'][0], o['at'][1] - it['at'][1]) < r for o in out): out.append(it)
    return out
kinks = dedupe(kinks); zigzags = dedupe(zigzags, 40); bumps = dedupe(bumps, 40)

# 3. line breaks: ends of a colour's paths that meet nothing of that colour and are no station / terminal
stations_layer = layer("Stations")
dots = []
for gm in re.finditer(r'<g id="([^"]*)">(.*?)</g>', stations_layer, re.S):
    sid, body = gm.group(1), gm.group(2)
    ps = [nums(d) for d in re.findall(r' d="([^"]+)"', body)]
    allp = [v for q in ps for v in q]
    if not allp: continue
    xs, ys = allp[0::2], allp[1::2]
    dots.append(dict(id=sid, box=[min(xs), min(ys), max(xs), max(ys)], c=((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2), r=max(max(xs) - min(xs), max(ys) - min(ys)) / 2))
for pm in re.finditer(r'^ <path id="([^"]*)"[^>]*d="([^"]+)"', stations_layer, re.M):
    v = nums(pm.group(2)); xs, ys = v[0::2], v[1::2]
    if not xs: continue
    dots.append(dict(id=re.sub(r'_\d+_$', '', pm.group(1)), box=[min(xs), min(ys), max(xs), max(ys)], c=((min(xs) + max(xs)) / 2, (min(ys) + max(ys)) / 2), r=max(max(xs) - min(xs), max(ys) - min(ys)) / 2))
bars = []
for m in re.finditer(r'<path id="([^"]*)"[^>]*d="([^"]+)"', layer("Interchange bars")):
    for sub in path_pts(m.group(2)): bars.extend(sub)
breaks = []
bycol = defaultdict(list)
for p in main: bycol[p['col']].append(p)
for col, ps in bycol.items():
    ends = []
    for p in ps: ends += [(p['raw'][0], p), (p['raw'][-1], p)]
    for (e, p) in ends:
        ok = False
        for (e2, p2) in ends:
            if p2 is p and e2 == e: continue
            if math.hypot(e[0] - e2[0], e[1] - e2[1]) < p['w'] * 0.75: ok = True; break
        if not ok:
            # an end inside a station glyph / at a terminal is fine; so is a join onto
            # the MIDDLE of another path of this colour (branch)
            for d_ in dots:
                if math.hypot(e[0] - d_['c'][0], e[1] - d_['c'][1]) < d_['r'] + p['w']: ok = True; break
        if not ok:
            for p2 in ps:
                if p2 is p: continue
                if any(math.hypot(e[0] - q[0], e[1] - q[1]) < p['w'] * 0.6 for q in p2['pts']): ok = True; break
        if not ok: breaks.append(dict(route=p['route'], name=p['name'], at=[round(e[0]), round(e[1])]))

# 4. crossings between different-colour main lines, away from stations
cross = []
segs = []
for pi, p in enumerate(main):
    r = p['raw']
    for a, b in zip(r, r[1:]): segs.append((a, b, pi))
sgrid = defaultdict(list)
for si, (a, b, pi) in enumerate(segs):
    for gx in range(int(min(a[0], b[0]) // 40), int(max(a[0], b[0]) // 40) + 1):
        for gy in range(int(min(a[1], b[1]) // 40), int(max(a[1], b[1]) // 40) + 1):
            sgrid[(gx, gy)].append(si)
def seginter(a, b, c, d):
    d1 = (b[0] - a[0], b[1] - a[1]); d2 = (d[0] - c[0], d[1] - c[1])
    den = d1[0] * d2[1] - d1[1] * d2[0]
    if abs(den) < 1e-9: return None
    t = ((c[0] - a[0]) * d2[1] - (c[1] - a[1]) * d2[0]) / den
    u = ((c[0] - a[0]) * d1[1] - (c[1] - a[1]) * d1[0]) / den
    if 0 <= t <= 1 and 0 <= u <= 1: return (a[0] + t * d1[0], a[1] + t * d1[1]), math.degrees(angdiff(math.atan2(d1[1], d1[0]) % math.pi, math.atan2(d2[1], d2[0]) % math.pi))
    return None
seen = set()
for cell, sis in sgrid.items():
    for i in range(len(sis)):
        for j in range(i + 1, len(sis)):
            a, b, pi = segs[sis[i]]; c, d, pj = segs[sis[j]]
            if main[pi]['col'] == main[pj]['col']: continue
            r_ = seginter(a, b, c, d)
            if not r_: continue
            pt, ang = r_
            key = (min(pi, pj), max(pi, pj), round(pt[0] / 20), round(pt[1] / 20))
            if key in seen: continue
            seen.add(key)
            at_station = any(math.hypot(pt[0] - d_['c'][0], pt[1] - d_['c'][1]) < d_['r'] + LANE * 1.5 for d_ in dots)
            cross.append(dict(a=main[pi]['route'], b=main[pj]['route'], at=[round(pt[0]), round(pt[1])], deg=round(min(ang, 180 - ang)), station=at_station))
# merge crossings of the same route pair within 30 px (lanes of one corridor)
cm = []
for c_ in cross:
    if not any({o['a'], o['b']} == {c_['a'], c_['b']} and math.hypot(o['at'][0] - c_['at'][0], o['at'][1] - c_['at'][1]) < 30 for o in cm): cm.append(c_)
cross = cm
shallow = [c_ for c_ in cross if not c_['station'] and c_['deg'] < 25]

# ---------------- labels ----------------
def rot_box(x, y, w, h_up, h_dn, ang, cx, cy):
    # corners of a text box (baseline at y) rotated by ang degrees around (cx, cy)
    pts = [(x, y - h_up), (x + w, y - h_up), (x + w, y + h_dn), (x, y + h_dn)]
    t = math.radians(ang); c_, s_ = math.cos(t), math.sin(t)
    return [(cx + (px - cx) * c_ - (py - cy) * s_, cy + (px - cx) * s_ + (py - cy) * c_) for (px, py) in pts]

texts = []
def collect(layername, kind):
    for m in re.finditer(r'<text id="([^"]*)" x="([-\d.]+)" y="([-\d.]+)"([^>]*)>([^<]*)</text>', layer(layername)):
        tid, x, y, attrs, t = m.group(1), float(m.group(2)), float(m.group(3)), m.group(4), m.group(5)
        t = t.replace('&amp;', '&').replace('&lt;', '<').replace('&gt;', '>')
        size = float(re.search(r'font-size="([\d.]+)"', attrs).group(1))
        bold = 'bold' in attrs
        sp = re.search(r'letter-spacing="([\d.]+)"', attrs); sp = float(sp.group(1)) if sp else 0
        w = text_w(t, size, bold, sp)
        anchor = re.search(r'text-anchor="(\w+)"', attrs); anchor = anchor.group(1) if anchor else 'start'
        x0 = x - (w / 2 if anchor == 'middle' else w if anchor == 'end' else 0)
        rot = re.search(r'rotate\(([-\d.]+) ([-\d.]+) ([-\d.]+)\)', attrs)
        ang, cx, cy = (float(rot.group(1)), float(rot.group(2)), float(rot.group(3))) if rot else (0, x, y)
        poly = rot_box(x0, y, w, size * 0.72, size * 0.2, ang, cx, cy)
        base = re.sub(r'_\d+_$', '', tid)
        texts.append(dict(id=tid, base=base, kind=kind, text=t, size=size, poly=poly, ang=ang, w=w))
collect("Station labels", "name")
collect("Service letters", "letters")
collect("Place names", "place")
collect("Neighbourhoods", "place")
collect("Street names", "street")

def poly_bbox(p): xs = [q[0] for q in p]; ys = [q[1] for q in p]; return [min(xs), min(ys), max(xs), max(ys)]
def sat(p1, p2):
    for poly in (p1, p2):
        for i in range(len(poly)):
            a, b = poly[i], poly[(i + 1) % len(poly)]
            nx, ny = b[1] - a[1], a[0] - b[0]
            pr1 = [nx * q[0] + ny * q[1] for q in p1]; pr2 = [nx * q[0] + ny * q[1] for q in p2]
            if max(pr1) <= min(pr2) or max(pr2) <= min(pr1): return False
    return True
def shrink(poly, m):
    cx = sum(q[0] for q in poly) / 4; cy = sum(q[1] for q in poly) / 4
    out = []
    for q in poly:
        dx, dy = q[0] - cx, q[1] - cy; L = math.hypot(dx, dy) or 1
        out.append((q[0] - dx / L * m, q[1] - dy / L * m))
    return out

# bullets (route bullets layer): squares/circles/diamonds as boxes
bullets = []
for gm in re.finditer(r'<g id="(Bullet[^"]*)">(.*?)</g>', layer("Route bullets"), re.S):
    allp = [v for d in re.findall(r' d="([^"]+)"', gm.group(2)) for v in nums(d)]
    if not allp: continue
    xs, ys = allp[0::2], allp[1::2]
    bx = [min(xs), min(ys), max(xs), max(ys)]
    bullets.append(dict(id=gm.group(1), poly=[(bx[0], bx[1]), (bx[2], bx[1]), (bx[2], bx[3]), (bx[0], bx[3])]))
badges = []
for gm in re.finditer(r'<g id="([^"]*)">(.*?)</g>', layer("Accessibility badges"), re.S):
    allp = [v for d in re.findall(r' d="([^"]+)"', gm.group(2)) for v in nums(d)]
    if not allp: continue
    xs, ys = allp[0::2], allp[1::2]
    badges.append(dict(id=gm.group(1), poly=[(min(xs), min(ys)), (max(xs), min(ys)), (max(xs), max(ys)), (min(xs), max(ys))]))

key_box = None
km = re.search(r'id="Legend box"[^>]*d="([^"]+)"', s)
if km:
    v = nums(km.group(1)); key_box = [min(v[0::2]), min(v[1::2]), max(v[0::2]), max(v[1::2])]
title_m = re.search(r'<text id="Title" x="([\d.]+)" y="([\d.]+)"', s)

things = []   # every printed thing that must not collide: (kind, id, poly, owner)
for t in texts: things.append(dict(kind=t['kind'], id=t['id'], owner=t['base'], poly=t['poly'], text=t['text']))
for b in bullets: things.append(dict(kind='bullet', id=b['id'], owner=b['id'], poly=b['poly'], text=b['id']))
for b in badges: things.append(dict(kind='badge', id=b['id'], owner=re.sub(r'_\d+_$', '', b['id']), poly=b['poly'], text='♿'))

collide = []
for i in range(len(things)):
    for j in range(i + 1, len(things)):
        a, b = things[i], things[j]
        if a['owner'] == b['owner'] and a['kind'] != 'bullet': continue
        ba, bb = poly_bbox(a['poly']), poly_bbox(b['poly'])
        if ba[2] < bb[0] or bb[2] < ba[0] or ba[3] < bb[1] or bb[3] < ba[1]: continue
        if a['kind'] == 'bullet' and b['kind'] == 'bullet':
            # round / diamond bullets: their boxes meet on a diagonal row while the marks do not
            ra, rb = (ba[2] - ba[0]) / 2, (bb[2] - bb[0]) / 2
            if math.hypot((ba[0] + ba[2] - bb[0] - bb[2]) / 2, (ba[1] + ba[3] - bb[1] - bb[3]) / 2) >= (ra + rb) * 0.92: continue
        if sat(shrink(a['poly'], 1.0), shrink(b['poly'], 1.0)):
            collide.append(dict(a=a['kind'] + ':' + a['text'][:24], b=b['kind'] + ':' + b['text'][:24], at=[round(ba[0]), round(ba[1])]))

# printed things over lines / over other stations' dots
def poly_hits_path(poly, filt):
    bb = poly_bbox(poly)
    hits = set()
    for gx in range(int(bb[0] // C) - 1, int(bb[2] // C) + 2):
        for gy in range(int(bb[1] // C) - 1, int(bb[3] // C) + 2):
            for (x, y, pj) in grid.get((gx, gy), []):
                p = paths[pj]
                if not filt(p): continue
                # point inside the polygon grown by half the line width
                g_ = shrink(poly, -p['w'] / 2 * 0.7)
                if sat(g_, [(x - .1, y - .1), (x + .1, y - .1), (x + .1, y + .1), (x - .1, y + .1)]): hits.add(p['route'])
    return hits
main_ids = set(id(p) for p in main)
on_main = []; on_thin = []
for t in things:
    if t['kind'] in ('street',): continue
    hm = poly_hits_path(t['poly'], lambda p: id(p) in main_ids)
    ht = poly_hits_path(t['poly'], lambda p: id(p) not in main_ids) if t['kind'] in ('name', 'letters', 'place') else set()
    # a terminal square / bullet row sits ON or beside its own line by design: only other lines count
    if t['kind'] == 'bullet': hm = set()
    if hm: on_main.append(dict(kind=t['kind'], text=t['text'][:30], lines=sorted(hm), at=[round(v) for v in poly_bbox(t['poly'])[:2]]))
    if ht: on_thin.append(dict(kind=t['kind'], text=t['text'][:30], lines=sorted(ht), at=[round(v) for v in poly_bbox(t['poly'])[:2]]))

over_dot = []
for t in things:
    if t['kind'] not in ('name', 'letters', 'bullet', 'badge', 'place'): continue
    for d_ in dots:
        if LV(d_['id']) == LV(t['owner']): continue
        b = d_['box']
        if sat(shrink(t['poly'], 0.5), [(b[0], b[1]), (b[2], b[1]), (b[2], b[3]), (b[0], b[3])]):
            over_dot.append(dict(kind=t['kind'], text=t['text'][:30], dot=d_['id'], at=[round(d_['c'][0]), round(d_['c'][1])]))

# names: every station named once, near its dot
names = [t for t in texts if t['kind'] == 'name']
LV = lambda t: re.sub(r' \((?:Upper|Lower|Top|Middle)[^)]*\)', '', re.sub(r'_\d+_$', '', t))
station_ids = set(LV(d_['id']) for d_ in dots if d_['r'] >= 4.5)
bg_ids = set(LV(d_['id']) for d_ in dots if d_['r'] < 4.5) - station_ids
named = defaultdict(list)
for t in names: named[LV(t['base'])].append(t)
unnamed = sorted(sid for sid in station_ids if sid not in named)
# a stop named as the start of a printed station's name, or the other way round ("Harold" /
# "Harold Washington Library"), is that station's stop: one name per station
def _shares(a, b):
    a, b = a.lower(), b.lower()
    return a == b or b.startswith(a + ' ') or a.startswith(b + ' ')
bg_unnamed = sorted(sid for sid in bg_ids if sid not in named and not any(_shares(sid, k) for k in named))
# a two-line name has two text elements; real duplicates are names placed far apart
dup = []
for k, ts in named.items():
    if len(ts) > 1:
        cs = [poly_bbox(t['poly']) for t in ts]
        if max(abs(a[0] - b[0]) + abs(a[1] - b[1]) for a in cs for b in cs) > 80: dup.append(k)
leaders = re.findall(r'<path id="([^"]*)"[^>]*d="M([-\d.]+) ([-\d.]+)L([-\d.]+) ([-\d.]+)"', layer("Label leaders"))
leader_len = [(re.sub(r'_\d+_$', '', l[0]), round(math.hypot(float(l[3]) - float(l[1]), float(l[4]) - float(l[2])))) for l in leaders]
far = []
dot_by = defaultdict(list)
for d_ in dots: dot_by[LV(d_['id'])].append(d_)
for k, ts in named.items():
    ds = dot_by.get(k)
    if not ds: continue
    bb = poly_bbox(ts[0]['poly'])
    dmin = min(max(0, math.hypot(max(0, bb[0] - d_['c'][0], d_['c'][0] - bb[2]), max(0, bb[1] - d_['c'][1], d_['c'][1] - bb[3])) - d_['r']) for d_ in ds)
    if dmin > 45: far.append(dict(name=k, gap=round(dmin)))
off_sheet = [t['text'] for t in things if any(q[0] < 4 or q[1] < 4 or q[0] > W - 4 or q[1] > H - 4 for q in t['poly'])]

# dots of different stations overlapping; dots off their own line
dot_ov = []
for i in range(len(dots)):
    for j in range(i + 1, len(dots)):
        a, b = dots[i], dots[j]
        if LV(a['id']) == LV(b['id']): continue
        if math.hypot(a['c'][0] - b['c'][0], a['c'][1] - b['c'][1]) < (a['r'] + b['r']) * 0.9: dot_ov.append((a['id'], b['id']))
dot_off = []
for d_ in dots:
    if not near_paths(d_['c'][0], d_['c'][1], d_['r'] + LANE * 0.8): dot_off.append(d_['id'])

# lines under the key / title
under_key = set()
if key_box:
    for p in paths:
        if any(key_box[0] - 4 < x < key_box[2] + 4 and key_box[1] - 60 < y < key_box[3] + 4 for (x, y) in p['pts']): under_key.add(p['route'])

# terminal squares: every main line end (a path end at a dot no other path of that colour reaches)
terms = 0; term_missing = []
bul_boxes = [poly_bbox(b['poly']) for b in bullets]
for col, ps in bycol.items():
    ends = []
    for p in ps: ends += [(p['raw'][0], p), (p['raw'][-1], p)]
    for (e, p) in ends:
        if any(math.hypot(e[0] - e2[0], e[1] - e2[1]) < LANE * 1.5 for (e2, p2) in ends if not (p2 is p and e2 == e)): continue
        if any(any(math.hypot(e[0] - q[0], e[1] - q[1]) < LANE for q in p2['pts']) for p2 in ps if p2 is not p): continue
        # a line ending inside a big interchange circle (Albany) needs no square: the PDF prints none there
        if any(math.hypot(e[0] - cx, e[1] - cy) < r + 2 for (cx, cy, r) in _early if r > 18): continue
        terms += 1
        if not any(math.hypot(e[0] - (b[0] + b[2]) / 2, e[1] - (b[1] + b[3]) / 2) < 70 for b in bul_boxes): term_missing.append(dict(route=p['route'], at=[round(e[0]), round(e[1])]))

checks = [
    ("broken line ends (gap in a line)", len(breaks), 0),
    ("NaN / infinite path data", nan_paths, 0),
    ("kinks (>50° turn inside 12 px)", len(kinks), 0),
    ("S-wobbles in a line", len(zigzags), 2),
    ("sideways bumps / pinches on straight runs", len(bumps), 6),
    ("main-line overlaps (drawn on top)", sum(1 for o in overlaps if o['main']), 1),
    ("thin-line overlaps", sum(1 for o in overlaps if not o['main']), 4),
    ("shallow crossings away from stations (<25°)", len(shallow), 0),
    ("crossings away from stations", sum(1 for c_ in cross if not c_['station']), 12),
    ("label/bullet collisions", len(collide), 0),
    ("names/letters/places over a main line", sum(1 for o in on_main if o['kind'] in ('name', 'letters', 'place', 'badge')), 0),
    ("names over a thin line", len([o for o in on_thin if o['kind'] == 'name']), 3),
    ("text over another station's dot", len(over_dot), 0),
    ("stations without a name", len(unnamed), 0),
    ("light rail / ferry stops without a name", len(bg_unnamed), 6),
    ("names printed twice", len(dup), 0),
    ("leader lines", len(leader_len), 1),
    ("names far (>45px) from their dot", len(far), 0),
    ("text off the sheet", len(off_sheet), 0),
    ("overlapping dots of different stations", len(dot_ov), 0),
    ("dots off every line", len(dot_off), 0),
    ("lines under the key/title", len(under_key), 0),
    ("line ends without a terminal square", len(term_missing), 0),
]
score = 0
print("GRADE  %s" % SVG.split('/')[-1])
for name, v, tgt in checks:
    ok = v <= tgt
    score += 1 if ok else 0
    print("  %s %-46s %5d  (target ≤ %d)" % ("PASS" if ok else "FAIL", name, v, tgt))
print("  SCORE %d / %d" % (score, len(checks)))
detail = dict(breaks=breaks, kinks=kinks, zigzags=zigzags, overlaps=overlaps, crossings=[c_ for c_ in cross if not c_['station']],
              collisions=collide, bumps=bumps, on_main=on_main, on_thin=on_thin, over_dot=over_dot, unnamed=unnamed, bg_unnamed=bg_unnamed, dup=dup, leaders=leader_len,
              far=far, off_sheet=off_sheet, dot_overlap=dot_ov, dot_off=dot_off, under_key=sorted(under_key), term_missing=term_missing)
if '--list' in sys.argv:
    for k, v in detail.items():
        if v: print("\n== %s (%d)" % (k, len(v)));
        for it in (v[:25] if isinstance(v, list) else []): print("   ", it)
if '--json' in sys.argv:
    json.dump(dict(score=score, of=len(checks), checks=[dict(name=n, value=v, target=t) for n, v, t in checks], detail=detail),
              open(sys.argv[sys.argv.index('--json') + 1], 'w'), indent=1)
