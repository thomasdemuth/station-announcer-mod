/*
 * mtamap.js — the "2026 MTA" printed look for Map+ (AiExport.LOOKS.mta2026).
 *
 * The 2025 MTA subway diagram (mta.info/map/5256) is the reference:
 *   - every line runs dead straight at 0 / 45 / 90 / 135 degrees between short round
 *     bends; lines that share a corridor run side by side as one bundle;
 *   - a stop is a small BLACK bullet with the route's letter in white, sitting ON the
 *     strip of every service that calls there (a service that runs past gets none); a
 *     service that calls only part of the time gets an OUTLINED bullet (white, black
 *     ring, black letter);
 *   - a transfer joins the bullets of one station with a black bar;
 *   - a big round route bullet in the line's colour marks the end of each service;
 *   - names are plain horizontal black type beside the stop.
 *
 * Loaded after map.js and uses its globals (state, worldToScreen, ribbonScreenPath …).
 * map.js calls in at three places:
 *   buildSegments  -> MtaMap.layout(all)     while MtaMap.active (export of this look only)
 *   buildAiDocument -> MtaMap.drawStops(g)   instead of drawGlyphs + drawWalks
 *                    MtaMap.drawEnds(g, …)  after the labels
 *
 * LAYOUT (layout()):
 *   1. CORRIDOR GRAPH. Nodes = station parts. A main segment that runs past a part it does
 *      not serve (within PASS_TOL) is split there, so lines sharing track share an edge;
 *      edges between the same two parts merge into one averaged centreline.
 *   2. ROUTE. Each corridor centreline is routed octilinearly with map.js's own
 *      octilinearPath (1 to 3 legs). Its corners become BEND nodes and every leg keeps
 *      its 45-degree direction. Legs shorter than JOG_MIN are dropped (their two ends
 *      merge), so a little sideways jog becomes a station that moves instead.
 *   3. SOLVE. All node positions minimise   anchor (stay near the real place)
 *      + W * (sideways error of every leg against its direction)^2, with a hinge that
 *      keeps each leg pointing forward. Block Gauss-Seidel on 2x2 systems; the legs end
 *      up exactly on their directions, the stations a few blocks from where they are.
 *   4. DRAW. Every segment is the node chain of its corridors: sharp corners that
 *      map.js rounds per lane (octCorner), so a bundle turns together. Ferries and
 *      cable cars follow the moved land and are straightened onto their stops.
 *      `state.schem` gets the moved stations and a warp, so dots, labels and the
 *      terrain of the sheet move with them.
 */
(function (root) {
"use strict";

const PASS_TOL = 9;           // blocks: a part this close to a segment lies on it
const STOP_SIDE = 0.4;        // ...and where it leaves at a stop counts this much of a junction
const SIDE_WEIGHT = 6;        // lane order: where a line leaves outweighs the order it came in
const CORNER_THIN = 1.25;    // samples this many lane widths either side of a bend are dropped (no inner fold-back)
const STOP_HOLD = 1.1;        // lanes: a line runs straight this many lane widths each side of a stop
const LANE_RAMP = 22;         // blocks: a lane change at a stop slides over this much line
const JOG_LINES = 1.5;        // ...or shorter than this many line widths
const JOG_MIN = 26;
const CHAMFER_LANES = 4;      // ...and a 45-degree leg this short between two square legs is one corner
const Z_LANES = 4.5; const Z_JUNCTION = 1.6;           // a step sideways (a leg between two legs of one direction) this many lane widths or less is straightened out           // blocks: a leg shorter than this is a jog, not a leg
const LEG_MIN = 5;            // blocks: a kept leg may shrink to this, never reverse
const W_LEG = 400;            // sideways error of a leg vs anchor weight
const W_FWD = 400;
const W_ST = 1, W_BEND = 0.02;
const SWEEPS = 3000;
const EDGE_SAMPLES = 32;
const LAND_SIGMA = 1.2;        // how broad each node's pull on the land is (x 220 blocks, scaled)
const EQUALIZE = 0.85;        // how far the busy centre is spread out (0 = true scale)

const api = { active: false, last: null };

/** One lane (line width + gap) in world blocks as the export will draw it: the layout runs
 *  before map.js switches the export's line scale on, so it is applied here. */
function sheetUnit() {
	let w = ribbonWidth();
	if (typeof AI_EXPORT === "undefined" || !AI_EXPORT) w *= (root.AiExport && root.AiExport.LOOKS && root.AiExport.LOOKS.mta2026 && root.AiExport.LOOKS.mta2026.lineScale) || 1;
	return (w + Math.max(0.6, w * 0.16)) / (state.view.scale || 1);
}
/**
 * Drop the in-between samples close to a corner: an inner lane offset wider than the
 * sample spacing folds back on itself there (and the corner rounding then loops).
 * `near` is in world blocks; never more than 40% of the leg.
 */
/**
 * Samples along an octilinear path at most `step` apart (a lane slide is then drawn at
 * its true 45 degrees, not stretched between far samples); a corner the path runs
 * straight through (two corridors joining in line) is no bend.
 */
function densifyFine(corners, step) {
	const pts = [corners[0].slice()], isCorner = [false];
	for (let i = 1; i < corners.length; i++) {
		const a = corners[i - 1], b = corners[i];
		const k = Math.max(1, Math.ceil(d2(a, b) / step - 1e-9));
		for (let j = 1; j <= k; j++) {
			pts.push(j === k ? b.slice() : [a[0] + (b[0] - a[0]) * j / k, a[1] + (b[1] - a[1]) * j / k]);
			let bend = false;
			if (j === k && i < corners.length - 1) {
				const c = corners[i + 1];
				const ux = b[0] - a[0], uz = b[1] - a[1], vx = c[0] - b[0], vz = c[1] - b[1];
				const lu = Math.hypot(ux, uz) || 1, lv = Math.hypot(vx, vz) || 1;
				bend = (ux * vx + uz * vz) / (lu * lv) < 0.999;
			}
			isCorner.push(bend);
		}
	}
	return { pts, isCorner };
}
function thinNearCorners(dense, near) {
	const P = dense.pts, K = dense.isCorner, n = P.length;
	if (n < 3) return dense;
	const cum = [0];
	for (let i = 1; i < n; i++) cum.push(cum[i - 1] + d2(P[i - 1], P[i]));
	const cs = [];
	for (let i = 0; i < n; i++) if (i === 0 || i === n - 1 || K[i]) cs.push(i);
	const keep = new Array(n).fill(true);
	for (let k = 1; k < cs.length; k++) {
		const a = cs[k - 1], b = cs[k], leg = cum[b] - cum[a];
		const lim = Math.min(near, leg * 0.4);
		for (let i = a + 1; i < b; i++) {
			const da = (a === 0 ? Infinity : cum[i] - cum[a]), db = (b === n - 1 ? Infinity : cum[b] - cum[i]);
			if (Math.min(da, db) < lim) keep[i] = false;
		}
	}
	const pts = [], isCorner = [];
	for (let i = 0; i < n; i++) if (keep[i]) { pts.push(P[i]); isCorner.push(K[i]); }
	return Object.assign({}, dense, { pts, isCorner });
}
function d2(a, b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }
function cumOf(pts) { const c = [0]; for (let i = 1; i < pts.length; i++) c.push(c[i - 1] + d2(pts[i - 1], pts[i])); return c; }
function nearestOn(p, pts, cum) {
	let best = { d: Infinity, s: 0 };
	for (let i = 1; i < pts.length; i++) {
		const a = pts[i - 1], b = pts[i];
		const vx = b[0] - a[0], vz = b[1] - a[1], l2 = vx * vx + vz * vz;
		let t = l2 > 1e-9 ? ((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2 : 0;
		t = Math.max(0, Math.min(1, t));
		const d = Math.hypot(p[0] - a[0] - vx * t, p[1] - a[1] - vz * t);
		if (d < best.d) best = { d, s: cum[i - 1] + Math.sqrt(l2) * t };
	}
	return best;
}
function sliceAt(pts, cum, s0, s1) {
	const at = (s) => {
		let i = 1;
		while (i < pts.length - 1 && cum[i] < s) i++;
		const l = cum[i] - cum[i - 1] || 1, f = Math.max(0, Math.min(1, (s - cum[i - 1]) / l));
		return { i, p: [pts[i - 1][0] + (pts[i][0] - pts[i - 1][0]) * f, pts[i - 1][1] + (pts[i][1] - pts[i - 1][1]) * f] };
	};
	const A = at(s0), B = at(s1), out = [A.p];
	for (let i = A.i; i < B.i; i++) out.push(pts[i].slice());
	out.push(B.p);
	return out;
}
/** The 45-degree direction index nearest a vector (0 = +x, counter-clockwise in x/z). */
function dirOf(vx, vz) { return ((Math.round(Math.atan2(vz, vx) / (Math.PI / 4)) % 8) + 8) % 8; }
const DIR = [];
for (let k = 0; k < 8; k++) { const a = k * Math.PI / 4; DIR.push([Math.round(Math.cos(a) * 1e9) / 1e9 || 0, Math.round(Math.sin(a) * 1e9) / 1e9 || 0]); }
for (const v of DIR) { const l = Math.hypot(v[0], v[1]); v[0] /= l; v[1] /= l; }

/** A train line that carries the drawing; ferries and cable cars are background lines. */
function isMainSeg(s) {
	return !(s.routes && s.routes.length && s.routes.every((rt) => rt.mode && rt.mode !== "train"));
}

/* ============================================================================
 * layout
 * ========================================================================== */

function layout(all) {
	const drawn = all.filter((s) => !s.suppressed && s.drawPts && s.drawPts.length >= 2);
	for (const s of drawn) s.secondary = !isMainSeg(s);
	const stationOf = (id) => { const r = state.parts.get(id); return r ? r.station.id : null; };
	// ONE node per station, as the MTA map draws a complex: every line of it passes the
	// same spot in its own lane, and the stop bullets of the station sit in one row
	const nid = (partId) => "s" + stationOf(partId);
	const main = drawn.filter((s) => !s.secondary && state.parts.has(s.partA) && state.parts.has(s.partB) && nid(s.partA) !== nid(s.partB));
	// one lane per SERVICE where a colour carries several (C and E; an express beside its
	// local): the lane ids the corridors are built from
	const svcLanes = serviceLanes(all);
	const laneIdsOf = (s) => svcLanes.ids.get(s.id) || [s.hex];
	for (const s of drawn) s.mtaIds = laneIdsOf(s);
	api.services = svcLanes;

	/* --- nodes --- */
	const nodes = new Map();                  // id -> {id, p0, p, station, w}
	const servedParts = new Set();
	for (const s of main) { servedParts.add(s.partA); servedParts.add(s.partB); }
	const acc = new Map();
	for (const pid of servedParts) {
		const k = nid(pid), rec = state.parts.get(pid);
		if (!acc.has(k)) acc.set(k, [0, 0, 0, rec.station.id]);
		const a = acc.get(k); a[0] += rec.part.x; a[1] += rec.part.z; a[2]++;
	}
	// a station of several platforms on lines that cross: its node goes where the lines
	// cross (nearest every platform's own track line), not at the platforms' mean, which
	// sits off every line and makes each of them hook in and out of the station
	{
		const axis = new Map();               // part -> [sum cos2t, sum sin2t]
		const addAxis = (pid, pts, atEnd) => {
			const P = atEnd ? pts.slice().reverse() : pts;
			let q = P[P.length - 1], run = 0;
			for (let i = 1; i < P.length; i++) { run += d2(P[i - 1], P[i]); if (run >= 40) { q = P[i]; break; } }
			const dx = q[0] - P[0][0], dz = q[1] - P[0][1], l = Math.hypot(dx, dz);
			if (l < 1e-6) return;
			const t = Math.atan2(dz, dx);
			const e = axis.get(pid) || [0, 0, 0];
			e[0] += Math.cos(2 * t); e[1] += Math.sin(2 * t); e[2]++;
			axis.set(pid, e);
		};
		for (const s of main) { addAxis(s.partA, s.drawPts, false); addAxis(s.partB, s.drawPts, true); }
		const byNode = new Map();
		for (const pid of servedParts) { const k = nid(pid); if (!byNode.has(k)) byNode.set(k, []); byNode.get(k).push(pid); }
		for (const [k, pids] of byNode) {
			if (pids.length < 2) continue;
			const a = acc.get(k), mx = a[0] / a[2], mz = a[1] / a[2];
			let spread = 0;
			for (const pid of pids) { const r = state.parts.get(pid).part; spread = Math.max(spread, Math.hypot(r.x - mx, r.z - mz)); }
			const eps = 0.05;
			let a11 = eps, a12 = 0, a22 = eps, b1 = eps * mx, b2 = eps * mz;
			for (const pid of pids) {
				const e = axis.get(pid);
				if (!e) continue;
				const w = Math.hypot(e[0], e[1]) / e[2];   // 1: the platform's lines agree on one axis
				if (w < 0.5) continue;
				const t = Math.atan2(e[1], e[0]) / 2, nx = -Math.sin(t), nz = Math.cos(t);
				const r = state.parts.get(pid).part, c = nx * r.x + nz * r.z;
				a11 += w * nx * nx; a12 += w * nx * nz; a22 += w * nz * nz;
				b1 += w * nx * c; b2 += w * nz * c;
			}
			const det = a11 * a22 - a12 * a12;
			if (Math.abs(det) < 1e-9) continue;
			const x = (b1 * a22 - b2 * a12) / det, z = (a11 * b2 - a12 * b1) / det;
			// lines nearly parallel put the crossing far off: keep the mean then
			if (Math.hypot(x - mx, z - mz) > spread * 2 + 12) continue;
			a[0] = x * a[2]; a[1] = z * a[2];
		}
	}
	// the busy centre gets room and the empty outskirts give it (as on any printed
	// diagram): a density-equalising map over the stations, applied to everything
	const D = densityMap([...acc.values()].map((a) => [a[0] / a[2], a[1] / a[2]]), EQUALIZE);
	for (const [k, a] of acc) {
		const q = D(a[0] / a[2], a[1] / a[2]);
		nodes.set(k, { id: k, p0: q.slice(), p: q.slice(), station: a[3], w: W_ST, part: true });
	}
	const served = new Set(acc.keys());

	/* --- 1. pass-through split + corridor merge --- */
	const pieces = new Map();                 // seg id -> [{from, to}]
	const corridors = new Map();              // key -> {a, b, polys, hexes}
	const keyOf = (a, b) => (a < b ? a + ">" + b : b + ">" + a);
	for (const s of main) {
		let pts = s.drawPts.map((p) => D(p[0], p[1]));
		const nA = nid(s.partA), nB = nid(s.partB);
		const A = nodes.get(nA).p0, B = nodes.get(nB).p0;
		// start and end where the line passes nearest its station's node (a node off the
		// platform would otherwise have the line run past it and double back)
		{
			const c0 = cumOf(pts), L0 = c0[c0.length - 1];
			const na = nearestOn(A, pts, c0), nb = nearestOn(B, pts, c0);
			const s0 = na.s < L0 * 0.3 ? na.s : 0, s1 = nb.s > L0 * 0.7 ? nb.s : L0;
			if (s1 - s0 > L0 * 0.4 && (s0 > 0 || s1 < L0)) pts = sliceAt(pts, c0, s0, s1);
		}
		pts[0] = A.slice(); pts[pts.length - 1] = B.slice();
		const cum = cumOf(pts), L = cum[cum.length - 1];
		const hits = [];
		for (const pid of served) {
			if (pid === nA || pid === nB) continue;
			const n = nodes.get(pid);
			if (Math.abs(n.p0[0] - (A[0] + B[0]) / 2) > L || Math.abs(n.p0[1] - (A[1] + B[1]) / 2) > L) continue;
			const near = nearestOn(n.p0, pts, cum);
			const margin = Math.min(20, L * 0.1);
			if (near.d <= PASS_TOL && near.s > margin && near.s < L - margin) hits.push({ pid, s: near.s });
		}
		hits.sort((x, y) => x.s - y.s);
		const chain = [{ pid: nA, s: 0 }];
		for (const h of hits) if (h.s - chain[chain.length - 1].s > 6) chain.push(h);
		chain.push({ pid: nB, s: L });
		const out = [];
		for (let k = 0; k + 1 < chain.length; k++) {
			const from = chain[k].pid, to = chain[k + 1].pid;
			if (from === to) continue;
			const piece = sliceAt(pts, cum, chain[k].s, chain[k + 1].s);
			piece[0] = nodes.get(from).p0.slice();
			piece[piece.length - 1] = nodes.get(to).p0.slice();
			const key = keyOf(from, to);
			let c = corridors.get(key);
			if (!c) { c = { key, a: from < to ? from : to, b: from < to ? to : from, polys: [], hexes: new Set() }; corridors.set(key, c); }
			c.polys.push(Schematic_resample(from === c.a ? piece : piece.slice().reverse(), EDGE_SAMPLES));
			for (const id of laneIdsOf(s)) c.hexes.add(id);
			out.push({ from, to });
		}
		pieces.set(s.id, out);
	}
	for (const c of corridors.values()) {
		const n = c.polys.length;
		c.pts = c.polys[0].map((_, i) => {
			let x = 0, z = 0;
			for (const p of c.polys) { x += p[i][0]; z += p[i][1]; }
			return [x / n, z / n];
		});
		c.pts[0] = nodes.get(c.a).p0.slice();
		c.pts[c.pts.length - 1] = nodes.get(c.b).p0.slice();
		delete c.polys;
	}
	// 1b. corridors that leave one node TOGETHER and part later (a junction between
	// stations) share that stretch: split both at the parting point, so the shared track is
	// one corridor and its lines sit side by side instead of on top of each other
	const expand = splitShared(corridors, nodes, keyOf);
	const expandPiece = (from, to) => {
		const key = keyOf(from, to), sub = expand.get(key);
		if (!sub) return [{ from, to }];
		// sub runs from c.a to c.b of the old corridor (a < b order)
		const a = from < to ? from : to;
		const seq = sub.flatMap(([x, y]) => expandPiece(x, y));
		return from === a ? seq : seq.reverse().map((q) => ({ from: q.to, to: q.from }));
	};
	for (const [id, list] of pieces) pieces.set(id, list.flatMap((pc) => expandPiece(pc.from, pc.to)));

	/* --- 2. octilinear route per corridor -> bend nodes + legs with fixed directions --- */
	// union-find over node ids, so a dropped jog merges its two ends
	const parent = new Map();
	const find = (x) => { while (parent.has(x) && parent.get(x) !== x) x = parent.get(x); return x; };
	const union = (a, b) => {
		a = find(a); b = find(b);
		if (a === b) return;
		const na = nodes.get(a), nb = nodes.get(b);
		// a station part absorbs a bend; two parts never merge (keep the jog then)
		if (na.part && nb.part) return false;
		if (na.part) parent.set(b, a); else parent.set(a, b);
		return true;
	};
	// a jog is anything shorter than about one and a half lines' width on the sheet: a
	// hook that small reads as a wobble, never as a turn
	const unitW = sheetUnit();
	const jogMin = Math.max(JOG_MIN, unitW * JOG_LINES);
	const stubMin = Math.max(LEG_MIN, unitW * STOP_HOLD * 1.2);
	// a stub holds the dot clear of the bend AND of the bundle's curve there: wider bundles, longer stubs
	const stubOf = (c) => Math.max(stubMin, unitW * (STOP_HOLD * 1.2 + 0.5 * ((c.hexes ? c.hexes.size : 1) - 1) + 0.8));
	let bendId = 0;
	const legs = [];                          // {a, b, dir, corridor}
	// each corridor end's preferred leaving direction, shared by the corridors that run
	// through a station in line (map.js's station axes), so a line goes straight THROUGH
	const pseudo = [...corridors.values()].map((c) => ({ drawPts: c.pts, partA: c.a, partB: c.b, len: polylineLength(c.pts), c }));
	octStationAxes(pseudo);
	for (const ps of pseudo) ps.c.pref = ps.octPref;
	// a stop has ONE axis, the way the lines running straight through it go: a lone line
	// that TURNS at the stop (in one way, out another) turns before and after it instead and
	// passes the dot alongside the others, so it never has to cross them just past the stop
	{
		const endsAt = new Map();
		for (const c of corridors.values()) for (const end of [0, 1]) {
			const id = end ? c.b : c.a, n = nodes.get(id);
			if (!n || !n.part || !c.hexes) continue;
			const P = end ? c.pts[c.pts.length - 1] : c.pts[0], Q = end ? c.pts[0] : c.pts[c.pts.length - 1];
			const l = d2(P, Q) || 1;
			let list = endsAt.get(id); if (!list) endsAt.set(id, list = []);
			list.push({ c, end, away: [(Q[0] - P[0]) / l, (Q[1] - P[1]) / l] });
		}
		const mateOf = (list, e) => { const m = list.filter((f) => f !== e && [...e.c.hexes].some((h) => f.c.hexes.has(h))); return m.length === 1 ? m[0] : null; };
		for (const list of endsAt.values()) {
			if (list.length < 4) continue;
			// the axis: lanes running straight through (in one way, out the opposite way)
			const wt = [0, 0, 0, 0];
			for (const e of list) {
				const f = mateOf(list, e);
				if (f && (e.c.pref[e.end] + 4) % 8 === f.c.pref[f.end]) for (const h of e.c.hexes) if (f.c.hexes.has(h)) wt[e.c.pref[e.end] % 4] += 0.5;
			}
			let k = 0; for (let a = 1; a < 4; a++) if (wt[a] > wt[k]) k = a;
			if (wt[k] < 2 || wt.filter((v) => v === wt[k]).length > 1) continue;
			const done = new Set();
			for (const e of list) {
				if (done.has(e) || e.c.hexes.size !== 1) continue;
				const f = mateOf(list, e);
				if (!f || f.c.hexes.size !== 1 || [...e.c.hexes][0] !== [...f.c.hexes][0]) continue;
				const pe = e.c.pref[e.end], pf = f.c.pref[f.end];
				if (pe % 4 === k || pf % 4 === k) continue;     // already on the axis
				if (e.away[0] * f.away[0] + e.away[1] * f.away[1] < -0.52) continue;    // it runs on (a gentle bend), it does not turn
				const u = DIR[k];
				const de = e.away[0] * u[0] + e.away[1] * u[1], df = f.away[0] * u[0] + f.away[1] * u[1];
				// the end more clearly on one side of the axis picks; the other is its opposite
				const [p, q, dp] = Math.abs(de) >= Math.abs(df) ? [e, f, de] : [f, e, df];
				p.c.pref[p.end] = dp >= 0 ? k : k + 4;
				q.c.pref[q.end] = (p.c.pref[p.end] + 4) % 8;
				done.add(e); done.add(f);
			}
		}
	}
	for (const c of corridors.values()) {
		let corners = null;
		try { corners = octilinearPath(c.pts, c.pref[0], c.pref[1]); } catch (e) { corners = null; }
		if (!corners || corners.length < 2) corners = [c.pts[0], c.pts[c.pts.length - 1]];
		const ids = [c.a];
		for (let k = 1; k + 1 < corners.length; k++) {
			const id = "~m" + (bendId++);
			nodes.set(id, { id, p0: corners[k].slice(), p: corners[k].slice(), station: null, w: W_BEND, part: false });
			ids.push(id);
		}
		ids.push(c.b);
		const ls = [];
		for (let k = 0; k + 1 < ids.length; k++) {
			const P = corners[k], Q = corners[k + 1];
			// the leg leaving a stop is its stub: a line runs straight through the stop's dot,
			// so a stub is never merged away (no bend at a stop) and is kept long enough to
			// hold the dot clear of the next bend
			const stub = (k === 0 && nodes.get(ids[0]).part) || (k + 2 === ids.length && nodes.get(ids[ids.length - 1]).part);
			ls.push({ a: ids[k], b: ids[k + 1], dir: dirOf(Q[0] - P[0], Q[1] - P[1]), len: d2(P, Q), stub, min: stub ? stubOf(c) : LEG_MIN });
		}
		// drop short jogs: merge their ends (never a stub, never two station parts)
		for (const l of ls) if (!l.stub && l.len < jogMin && ls.length > 1) l.drop = union(l.a, l.b) !== false;
		// a step sideways between two legs running the same way (a Z, or a stair of them) is
		// a wobble of the track, not a turn worth drawing: however long, while the step is
		// small the line runs straight through it
		for (let k = 1; k + 1 < ls.length; k++) {
			const l = ls[k], p = ls[k - 1], q = ls[k + 1];
			if (l.drop || l.stub || p.dir !== q.dir || l.dir === p.dir) continue;
			const side = l.len * Math.abs(Math.sin((l.dir - p.dir) * Math.PI / 4));
			if (side <= unitW * Z_LANES) l.drop = union(l.a, l.b) !== false;
		}
		// a square turn cut in two by a short diagonal reads as a notch: one corner instead
		for (let k = 1; k + 1 < ls.length; k++) {
			const l = ls[k], p = ls[k - 1], q = ls[k + 1];
			if (l.drop || l.stub || p.drop || q.drop) continue;
			const turn = ((q.dir - p.dir) % 8 + 8) % 8;
			if ((turn !== 2 && turn !== 6) || l.dir % 2 !== 1) continue;
			if (l.len <= unitW * CHAMFER_LANES) l.drop = union(l.a, l.b) !== false;
		}
		c.legs = ls.filter((l) => !l.drop);
		if (!c.legs.length) c.legs = [{ a: c.a, b: c.b, dir: dirOf(c.pts[c.pts.length - 1][0] - c.pts[0][0], c.pts[c.pts.length - 1][1] - c.pts[0][1]) }];
		for (const l of c.legs) legs.push(l);
	}
	/* --- 3. solve (again after merging every leg that came out shorter than a jog) --- */
	let live, ids, idx, N, X, Z, L;
	const zfix = [];
	for (let pass = 0; pass < 4; pass++) {
	for (const l of legs) { l.a = find(l.a); l.b = find(l.b); }
	live = legs.filter((l) => l.a !== l.b);
	ids = [...new Set(live.flatMap((l) => [l.a, l.b]))];
	idx = new Map(ids.map((id, i) => [id, i]));
	N = ids.length;
	X = new Float64Array(N); Z = new Float64Array(N);
	const X0 = new Float64Array(N), Z0 = new Float64Array(N), WA = new Float64Array(N);
	ids.forEach((id, i) => { const n = nodes.get(id); X[i] = X0[i] = n.p0[0]; Z[i] = Z0[i] = n.p0[1]; WA[i] = n.w; });
	const inc = ids.map(() => []);
	L = live.map((l) => ({ a: idx.get(l.a), b: idx.get(l.b), d: DIR[l.dir], min: l.min || LEG_MIN, stub: !!l.stub, wf: l.stub ? W_FWD * 10 : W_FWD }));
	L.forEach((l, k) => { inc[l.a].push(k); inc[l.b].push(k); });
	// fixed side steps (see the junction Z below): n . (p_b - p_a) = t
	const ZF = zfix.map((z) => ({ a: idx.get(find(z.a)), b: idx.get(find(z.b)), n: [-z.d[1], z.d[0]], t: z.t })).filter((z) => z.a != null && z.b != null && z.a !== z.b);
	const incZ = ids.map(() => []);
	ZF.forEach((z) => { incZ[z.a].push(z); incZ[z.b].push(z); });
	for (let sweep = 0; sweep < SWEEPS; sweep++) {
		let moved = 0;
		for (let i = 0; i < N; i++) {
			// 2x2 normal equations for node i with the others held
			let a11 = WA[i], a12 = 0, a22 = WA[i], b1 = WA[i] * X0[i], b2 = WA[i] * Z0[i];
			for (const k of inc[i]) {
				const l = L[k];
				const j = l.a === i ? l.b : l.a;
				const sgn = l.a === i ? -1 : 1;            // along = d . (p_b - p_a) = sgn * d . (p_i - p_j) ... from i's side
				const nx = -l.d[1], nz = l.d[0];
				// sideways: n . p_i = n . p_j
				const nj = nx * X[j] + nz * Z[j];
				a11 += W_LEG * nx * nx; a12 += W_LEG * nx * nz; a22 += W_LEG * nz * nz;
				b1 += W_LEG * nx * nj; b2 += W_LEG * nz * nj;
				// forward hinge: along >= LEG_MIN
				const along = l.d[0] * (X[l.b] - X[l.a]) + l.d[1] * (Z[l.b] - Z[l.a]);
				if (along < l.min) {
					// want d . p_i = d . p_j + sgn * min   (i = b: d.p_b = d.p_a + min; i = a: d.p_a = d.p_b - min)
					const target = l.d[0] * X[j] + l.d[1] * Z[j] + sgn * l.min;
					a11 += l.wf * l.d[0] * l.d[0]; a12 += l.wf * l.d[0] * l.d[1]; a22 += l.wf * l.d[1] * l.d[1];
					b1 += l.wf * l.d[0] * target; b2 += l.wf * l.d[1] * target;
				}
			}
			for (const z of incZ[i]) {
				const j = z.a === i ? z.b : z.a;
				const target = z.n[0] * X[j] + z.n[1] * Z[j] + (z.a === i ? -z.t : z.t);
				a11 += W_FWD * z.n[0] * z.n[0]; a12 += W_FWD * z.n[0] * z.n[1]; a22 += W_FWD * z.n[1] * z.n[1];
				b1 += W_FWD * z.n[0] * target; b2 += W_FWD * z.n[1] * target;
			}
			const det = a11 * a22 - a12 * a12;
			if (Math.abs(det) < 1e-12) continue;
			const nxp = (b1 * a22 - b2 * a12) / det, nzp = (a11 * b2 - a12 * b1) / det;
			moved = Math.max(moved, Math.abs(nxp - X[i]) + Math.abs(nzp - Z[i]));
			X[i] = nxp; Z[i] = nzp;
		}
		if (moved < 1e-4) break;
	}
	ids.forEach((id, i) => { nodes.get(id).p = [X[i], Z[i]]; });
	let merged = 0;
	for (const l of L) {
		const along = l.d[0] * (X[l.b] - X[l.a]) + l.d[1] * (Z[l.b] - Z[l.a]);
		if (!l.stub && along < jogMin && union(ids[l.a], ids[l.b]) !== false) merged++;
	}
	// ...and the Z steps the solve left small
	for (const c of corridors.values()) {
		const ls = c.legs.filter((l) => find(l.a) !== find(l.b));
		for (let k = 1; k + 1 < ls.length; k++) {
			const l = ls[k], p = ls[k - 1], q = ls[k + 1];
			if (l.stub || p.dir !== q.dir || l.dir === p.dir) continue;
			const ia = idx.get(find(l.a)), ib = idx.get(find(l.b));
			if (ia == null || ib == null) continue;
			const d = DIR[p.dir];
			const side = Math.abs(-d[1] * (X[ib] - X[ia]) + d[0] * (Z[ib] - Z[ia]));
			if (side <= unitW * Z_LANES && union(l.a, l.b) !== false) merged++;
		}
	}
	// ...and the Z steps of one line across a junction (the step's legs in two corridors)
	for (const list of pieces.values()) {
		const seq = [];
		for (const pc of list) {
			const c = corridors.get(keyOf(pc.from, pc.to));
			if (!c || !c.legs) continue;
			const ls = c.legs.filter((l) => find(l.a) !== find(l.b));
			const fwd = pc.from === c.a;
			for (const l of fwd ? ls : ls.slice().reverse()) seq.push({ l, c, dir: fwd ? l.dir : (l.dir + 4) % 8 });
		}
		for (let k = 1; k + 1 < seq.length; k++) {
			const p = seq[k - 1], m = seq[k], q = seq[k + 1];
			if (m.l.stub || m.l.zfix || p.dir !== q.dir || m.dir === p.dir || find(m.l.a) === find(m.l.b)) continue;
			const ia = idx.get(find(m.l.a)), ib = idx.get(find(m.l.b));
			if (ia == null || ib == null) continue;
			const d = DIR[p.dir];
			const sd = -d[1] * (X[ib] - X[ia]) + d[0] * (Z[ib] - Z[ia]), side = Math.abs(sd);
			// a thinner bundle joining a wider one takes the wider one's edge: its centre
			// line steps exactly the half-difference of their widths, so its lanes run on straight
			const na = p.c.hexes ? p.c.hexes.size : 1, nb = q.c.hexes ? q.c.hexes.size : 1;
			const t = p.c !== q.c ? Math.abs(nb - na) / 2 * unitW : 0;
			if (t > 0) {
				if (Math.abs(side - t) <= unitW * Z_JUNCTION) { m.l.zfix = { a: m.l.a, b: m.l.b, d, t: (sd < 0 ? -1 : 1) * t }; zfix.push(m.l.zfix); merged++; }
				continue;
			}
			if (side <= unitW * Z_JUNCTION && union(m.l.a, m.l.b) !== false) merged++;
		}
	}
	if (!merged) break;
	}
	// a merged-away bend takes its representative's place
	for (const n of nodes.values()) { const r = find(n.id); if (r !== n.id) n.p = nodes.get(r).p.slice(); }
	// parts not on any main leg (ferry-only stops, split levels): move with the warp below
	let worst = 0;
	for (const l of L) worst = Math.max(worst, Math.abs(-l.d[1] * (X[l.b] - X[l.a]) + l.d[0] * (Z[l.b] - Z[l.a])));

	/* --- warp: node displacements, interpolated --- */
	const ctrl = [];
	for (const id of ids) { const n = nodes.get(id); ctrl.push([n.p0[0], n.p0[1], n.p[0] - n.p0[0], n.p[1] - n.p0[1]]); }
	const residual = makeWarp(ctrl, 220 * D.k);
	const warp = (x, z) => { const q = D(x, z); return residual(q[0], q[1]); };
	// the land, place names and the rest of the sheet move on a SMOOTH field: a soft pull
	// from every node that fades out with distance (no seams, no lakes torn into streaks)
	const soft = makeSmoothWarp(ctrl, LAND_SIGMA * 220 * D.k);
	const landWarp = (x, z) => { const q = D(x, z); return soft(q[0], q[1]); };
	const pos = new Map();
	for (const [id, rec] of state.parts) {
		const n = nodes.get(nid(id));
		pos.set(id, n && idx.has(find(n.id)) ? n.p.slice() : warp(rec.part.x, rec.part.z));
	}

	/* --- 4. segment geometry --- */
	const legsOf = new Map();
	for (const c of corridors.values()) legsOf.set(c.key, c);
	const chainOf = (c, from) => {
		// node chain of corridor c oriented from `from`
		const ch = [c.a];
		for (const l of c.legs) { const b = find(l.b); if (find(ch[ch.length - 1]) !== b) ch.push(b); }
		const out = ch.map(find);
		return from === c.a ? out : out.reverse();
	};
	// a corridor TURNS when it leaves the other way from how it came in (a Z step does not)
	for (const c of corridors.values()) {
		const ls = (c.legs || []).filter((l) => find(l.a) !== find(l.b));
		c.bent = ls.length > 1 && ls[0].dir % 4 !== ls[ls.length - 1].dir % 4;
	}
	const cleanCorners = (pts) => {
		const out = [];
		for (const p of pts) if (!out.length || d2(out[out.length - 1], p) > 1e-6) out.push(p);
		for (let i = out.length - 2; i >= 1; i--) {
			const a = out[i - 1], b = out[i], c = out[i + 1];
			const cr = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0]);
			const dt = (b[0] - a[0]) * (c[0] - b[0]) + (b[1] - a[1]) * (c[1] - b[1]);
			if (Math.abs(cr) < 1e-6 * (1 + Math.abs(dt)) && dt > 0) out.splice(i, 1);
		}
		return out;
	};
	/* --- 5. lanes: every colour keeps ONE lane per corridor, carried on through stations --- */
	assignLanes([...corridors.values()], (c) => chainOf(c, c.a).map((id) => nodes.get(id).p), find, (id) => { const n = nodes.get(id); return !!(n && n.part); });

	state.schem = { pos, warp: landWarp, bgHex: new Set(), mta: true };
	for (const s of drawn) {
		const raw = s.drawPts;
		let corners = null;
		s.mtaLegs = null;
		if (!s.secondary && pieces.has(s.id)) {
			const pts = [], legOf = [];             // legOf[i]: {c, fwd} of the leg starting at pts[i]
			for (const pc of pieces.get(s.id)) {
				const c = legsOf.get(keyOf(pc.from, pc.to));
				if (!c) continue;
				const ch = chainOf(c, pc.from);
				for (let k = 0; k < ch.length; k++) {
					const p = nodes.get(ch[k]).p.slice();
					if (pts.length && d2(pts[pts.length - 1], p) < 1e-6) { legOf[pts.length - 1] = { c, fwd: pc.from === c.a }; continue; }
					pts.push(p);
					legOf.push({ c, fwd: pc.from === c.a });
				}
			}
			// the segment ends exactly on its two stops
			const a = pos.get(s.partA), b = pos.get(s.partB);
			if (pts.length >= 2 && a && b) {
				pts[0] = a.slice(); pts[pts.length - 1] = b.slice();
				// a corner the line runs past and comes straight back to (a merged jog
				// between two opposite legs) is a spike: cut it
				for (let i = pts.length - 2; i >= 1; i--) {
					const p = pts[i - 1], q = pts[i], r = pts[i + 1];
					const ux = q[0] - p[0], uz = q[1] - p[1], vx = r[0] - q[0], vz = r[1] - q[1];
					const lu = Math.hypot(ux, uz), lv = Math.hypot(vx, vz);
					if (lu < 1e-6 || lv < 1e-6) { pts.splice(i, 1); legOf.splice(lu < 1e-6 ? i - 1 : i, 1); continue; }
					const cosT = (ux * vx + uz * vz) / (lu * lv);
					if (cosT >= -0.6) continue;
					// a hook: the line overshoots the corner and comes back. Pull the corner back
					// along the incoming leg to where a 45-degree (or straight) leg reaches r
					const hx = ux / lu, hz = uz / lu;
					let fix = null;
					for (let dk = 0; dk < 8; dk++) {
						const dx = Math.cos(dk * Math.PI / 4), dz = Math.sin(dk * Math.PI / 4);
						if (hx * dx + hz * dz < 0.69) continue;     // only a gentle turn, never back
						// p + t*h + s*d = r
						const det = hx * dz - hz * dx;
						const rx = r[0] - p[0], rz = r[1] - p[1];
						let t, sd;
						if (Math.abs(det) < 1e-9) {
							// straight on: r must already lie on the incoming line
							if (Math.abs(-hz * rx + hx * rz) > 1e-3) continue;
							t = 0; sd = hx * rx + hz * rz;
						} else {
							t = (rx * dz - rz * dx) / det;
							sd = (hx * rz - hz * rx) / det;
						}
						if (t < -1e-6 || t > lu + 1e-6 || sd <= 1e-6) continue;
						if (!fix || t > fix.t) fix = { t, q: [p[0] + hx * t, p[1] + hz * t] };
					}
					if (fix) pts[i] = fix.q;
					// cut the corner: the straight leg left belongs to the longer of the two
					else { pts.splice(i, 1); legOf.splice(lv > lu ? i - 1 : i, 1); }
				}
				corners = pts;
				s.mtaLegs = legOf.slice(0, pts.length - 1);
			}
		}
		if (!corners) {
			// a background line follows the moved land onto its stops, then is straightened
			const w = raw.map((p) => warp(p[0], p[1]));
			const a = pos.get(s.partA), b = pos.get(s.partB);
			if (a) w[0] = a.slice();
			if (b) w[w.length - 1] = b.slice();
			const pa = dirOf(w[Math.min(3, w.length - 1)][0] - w[0][0], w[Math.min(3, w.length - 1)][1] - w[0][1]);
			const pb = dirOf(w[Math.max(0, w.length - 4)][0] - w[w.length - 1][0], w[Math.max(0, w.length - 4)][1] - w[w.length - 1][1]);
			try { corners = octilinearPath(w, pa, pb); } catch (e) { corners = null; }
			if (!corners) corners = [w[0], w[w.length - 1]];
			corners = cleanCorners(corners);
		}
		if (corners.length < 2) corners = [corners[0], corners[0].slice()];
		const dense = thinNearCorners(densifyFine(corners, sheetUnit() * 0.25), sheetUnit() * CORNER_THIN);
		s.rawDraw = raw;
		s.rawBbox = bboxOf(raw);
		s.octi = corners;
		s.octCorner = dense.isCorner;
		s.drawPts = dense.pts;
		s.drawBbox = bboxOf(dense.pts);
		s.schem = true;
		s.octMap = octProgressMap(raw, dense.pts);
		s.offSign = canonicalOffsetSign(dense.pts);
	}
	api.last = { nodes: N, legs: L.length, corridors: corridors.size, worstSideways: worst, jogMin };
	api.debug = { corridors, nodes, find, pieces };
}

/**
 * Split corridors that share their first stretch out of a common node. Returns
 * old key -> [[from, to], ...] (the pieces from its a end to its b end).
 */
function splitShared(corridors, nodes, keyOf) {
	const TOL = 18, MIN_SHARED = 30, STEP = 4;
	const expand = new Map();
	let jid = 0;
	const fromNode = (c, P) => (c.a === P ? c.pts : c.pts.slice().reverse());
	const arcPoint = (pts, cum, t) => {
		let i = 1;
		while (i < pts.length - 1 && cum[i] < t) i++;
		const l = cum[i] - cum[i - 1] || 1, f = Math.max(0, Math.min(1, (t - cum[i - 1]) / l));
		return [pts[i - 1][0] + (pts[i][0] - pts[i - 1][0]) * f, pts[i - 1][1] + (pts[i][1] - pts[i - 1][1]) * f];
	};
	for (let round = 0; round < 200; round++) {
		const atNode = new Map();
		for (const c of corridors.values()) for (const P of [c.a, c.b]) {
			if (!atNode.has(P)) atNode.set(P, []);
			atNode.get(P).push(c);
		}
		let done = false;
		for (const [P, list] of atNode) {
			if (done) break;
			for (let i = 0; i < list.length && !done; i++) for (let j = i + 1; j < list.length && !done; j++) {
				const c1 = list[i], c2 = list[j];
				const p1 = fromNode(c1, P), p2 = fromNode(c2, P);
				const cum1 = cumOf(p1), cum2 = cumOf(p2);
				const L1 = cum1[cum1.length - 1], L2 = cum2[cum2.length - 1];
				let sh = 0;
				for (let t = STEP; t < L1; t += STEP) {
					const q = arcPoint(p1, cum1, t);
					if (nearestOn(q, p2, cum2).d > TOL) break;
					sh = t;
				}
				if (sh < MIN_SHARED || sh > L1 - 12) continue;
				const q1 = arcPoint(p1, cum1, sh);
				const n2 = nearestOn(q1, p2, cum2);
				if (n2.s > L2 - 12 || n2.s < MIN_SHARED * 0.6) continue;
				const q2 = arcPoint(p2, cum2, n2.s);
				const J = "~j" + (jid++);
				const jp = [(q1[0] + q2[0]) / 2, (q1[1] + q2[1]) / 2];
				nodes.set(J, { id: J, p0: jp.slice(), p: jp.slice(), station: null, w: W_BEND * 10, part: false });
				// shared stretch P -> J: both slices averaged
				const s1 = sliceAt(p1, cum1, 0, sh), s2 = sliceAt(p2, cum2, 0, n2.s);
				const r1 = Schematic_resample(s1, EDGE_SAMPLES), r2 = Schematic_resample(s2, EDGE_SAMPLES);
				const shared = r1.map((q, k) => [(q[0] + r2[k][0]) / 2, (q[1] + r2[k][1]) / 2]);
				shared[0] = nodes.get(P).p0.slice(); shared[shared.length - 1] = jp.slice();
				const add = (from, to, pts, hexes) => {
					const key = keyOf(from, to);
					const a = from < to ? from : to;
					const c = { key, a, b: from < to ? to : from, pts: from === a ? pts : pts.slice().reverse(), hexes: new Set(hexes) };
					const old = corridors.get(key);
					if (old) { for (const h of hexes) old.hexes.add(h); return; }
					corridors.set(key, c);
				};
				add(P, J, shared, [...c1.hexes, ...c2.hexes]);
				for (const [c, pp, cc, t] of [[c1, p1, cum1, sh], [c2, p2, cum2, n2.s]]) {
					const far = c.a === P ? c.b : c.a;
					const rest = sliceAt(pp, cc, t, cc[cc.length - 1]);
					rest[0] = jp.slice();
					add(J, far, Schematic_resample(rest, EDGE_SAMPLES), c.hexes);
					corridors.delete(c.key);
					// the old corridor, a -> b, is now a..J..b
					expand.set(c.key, c.a === P ? [[c.a, J], [J, c.b]] : [[c.a, J], [J, c.b]]);
				}
				done = true;
			}
		}
		if (!done) break;
	}
	return expand;
}

/**
 * Lane offsets per corridor (c.off: hex -> lanes, along the left normal of a -> b).
 * Widest corridors first; each colour then takes the lane it already has in the corridor
 * it continues from (straight through a shared node), so a line never drifts across the
 * bundle when another line joins or leaves — the bundle grows on one side instead.
 */
function assignLanes(list, chainPts, find, nodeIsStop) {
	const colorInt = (id) => { const l = state.lines.get(String(id).slice(0, 7)); return l ? l.colorInt : 0; };
	const atNode = new Map();
	for (const c of list) {
		const P = chainPts(c);
		const unit = (from, to) => { const dx = to[0] - from[0], dz = to[1] - from[1], l = Math.hypot(dx, dz) || 1; return [dx / l, dz / l]; };
		c.dirA = unit(P[0], P[Math.min(1, P.length - 1)]);
		c.dirB = unit(P[P.length - 1], P[Math.max(0, P.length - 2)]);
		c.len = polylineLength(P);
		for (const end of ["a", "b"]) {
			const id = find(c[end]);
			if (!atNode.has(id)) atNode.set(id, []);
			atNode.get(id).push({ c, end });
		}
		c.off = null;
	}
	// which side of corridor c (its a->b frame: + is the left normal (-t.z, t.x), the side
	// map.js offsets a positive lane to) line h comes in from at a and leaves to at b:
	// +1 fully to the + side, 0 straight on or ending here
	const sideCache = new Map();
	// ...and looked for along the bundle: where the line runs straight on into the next
	// corridor, what happens at THAT corridor's far end counts too (fading with distance),
	// so a whole bundle agrees on one order instead of each stretch deciding alone
	const sideOf = (c, h) => {
		const ck = "B" + c.key + "|" + h;
		if (sideCache.has(ck)) return sideCache.get(ck);
		let sum = sideHere(c, h);
		for (const end of ["a", "b"]) {
			let cur = c, at = end, sgn = 1, wt = 1;
			const seen = new Set([c]);
			for (let step = 0; step < 8; step++) {
				const my = at === "a" ? cur.dirA : cur.dirB;
				// on along the line, straight on or round a corner (the side a line keeps
				// round a corner is the same side: inner stays inner)
				let next = null, nend = null, bs = -0.3;
				for (const { c: o, end: oe } of atNode.get(find(cur[at])) || []) {
					if (seen.has(o) || !o.hexes.has(h)) continue;
					const od = oe === "a" ? o.dirA : o.dirB;
					const straight = -(my[0] * od[0] + my[1] * od[1]);
					if (straight > bs) { bs = straight; next = o; nend = oe; }
				}
				if (!next) break;
				seen.add(next);
				// frames: cur runs a->b; leaving cur at b (or a) into next at nend. next's
				// a->b agrees with cur's when we leave at b and enter at a, or leave at a
				// and enter at b
				if ((at === "b") !== (nend === "a")) sgn = -sgn;
				wt *= 0.75;
				sum += sgn * wt * sideHere(next, h);
				cur = next; at = nend === "a" ? "b" : "a";
			}
		}
		sideCache.set(ck, sum);
		return sum;
	};
	const sideHere = (c, h) => {
		const ck = c.key + "|" + h;
		if (sideCache.has(ck)) return sideCache.get(ck);
		let sum = 0;
		for (const end of ["a", "b"]) {
			const my = end === "a" ? c.dirA : c.dirB;           // from the node into c
			const t = end === "a" ? my : [-my[0], -my[1]];      // travel a->b at this end
			let best = null, bs = -2;
			for (const { c: o, end: oe } of atNode.get(find(c[end])) || []) {
				if (o === c || !o.hexes.has(h)) continue;
				const od = oe === "a" ? o.dirA : o.dirB;          // from the node into o
				const straight = -(my[0] * od[0] + my[1] * od[1]);
				if (straight > bs) { bs = straight; best = od; }
			}
			if (!best || bs < -0.2) continue;                   // ends here, or doubles back
			// a crossing that can't be helped is best hidden under a station's capsule: the
			// side a line takes at a stop counts for less than at an open junction
			const atStop = nodeIsStop(find(c[end]));
			const x = best[0] * -t[1] + best[1] * t[0];
			// ...and a line joining square on at an open junction crosses the others cleanly
			// there, at right angles: where it joins says little about its side
			const square = !atStop && Math.abs(x) > 0.9 ? 0.1 : 1;
			sum += x * (atStop ? STOP_SIDE : 1) * square;
		}
		sideCache.set(ck, sum);
		return sum;
	};
	// grow outward from the widest corridor along the lines, so a line's lane is handed on
	// from corridor to corridor (two seeds meeting head-on would disagree)
	const linked = (c) => {
		let n = 0;
		for (const end of ["a", "b"]) {
			const my = end === "a" ? c.dirA : c.dirB;
			for (const { c: o, end: oe } of atNode.get(find(c[end])) || []) {
				if (o === c || !o.off) continue;
				const od = oe === "a" ? o.dirA : o.dirB;
				if (-(my[0] * od[0] + my[1] * od[1]) < 0.38) continue;
				for (const h of c.hexes) if (o.off.has(h)) n++;
			}
		}
		return n;
	};
	const rank = (x, y) => y.hexes.size - x.hexes.size || y.len - x.len || (x.key < y.key ? -1 : 1);
	const todo = new Set(list);
	while (todo.size) {
		let c = null, best = 0;
		for (const x of todo) { const n = linked(x); if (n > best || (n === best && n > 0 && rank(x, c) < 0)) { best = n; c = x; } }
		if (!c) c = [...todo].sort(rank)[0];
		todo.delete(c);
		const wants = new Map();
		for (const end of ["a", "b"]) {
			const my = end === "a" ? c.dirA : c.dirB;
			for (const { c: o, end: oe } of atNode.get(find(c[end])) || []) {
				if (o === c || !o.off) continue;
				const od = oe === "a" ? o.dirA : o.dirB;
				const straight = -(my[0] * od[0] + my[1] * od[1]);
				if (straight < -0.3) continue;          // turns back on itself: not a continuation
				// round a square turn the lines keep their order too (the inner one stays
				// inner), it just counts for less than straight on
				const wt = Math.max(0.1, straight);
				for (const h of c.hexes) {
					if (!o.off.has(h)) continue;
					const t = oe === "b" ? o.off.get(h) : -o.off.get(h);   // travel frame, o -> c
					const v = end === "a" ? t : -t;
					if (!wants.has(h)) wants.set(h, { s: 0, w: 0 });
					const e = wants.get(h);
					e.s += v * wt; e.w += wt;
				}
			}
		}
		const hexes = [...c.hexes];
		const want = (h) => (wants.has(h) ? wants.get(h).s / wants.get(h).w : null);
		// lane order: a line that leaves the bundle (or joins it) on one side takes the lanes
		// on that side, so lines part without crossing over each other; lines that run on
		// straight keep the order they had in the corridor before (the wants)
		const side = (h) => sideOf(c, h);
		const key = (h) => SIDE_WEIGHT * side(h) + (want(h) != null ? want(h) : 0);
		// services of one colour (C and E of the Canarsie line) stay side by side: the colour
		// as a whole takes its place by its services' mean key, then each its own
		const colKey = new Map();
		for (const h of hexes) { const k = String(h).slice(0, 7); const e = colKey.get(k) || { s: 0, n: 0 }; e.s += key(h); e.n++; colKey.set(k, e); }
		const gk = (h) => { const e = colKey.get(String(h).slice(0, 7)); return e.s / e.n; };
		// ...and among themselves they keep the order they came in with wherever all of them
		// have one (two services of one line crossing over each other is never wanted)
		const allWant = new Map();
		for (const h of hexes) { const k = String(h).slice(0, 7); allWant.set(k, (allWant.has(k) ? allWant.get(k) : true) && want(h) != null); }
		const inner = (h) => (allWant.get(String(h).slice(0, 7)) ? want(h) : key(h));
		let ord = hexes.slice().sort((x, y) => gk(x) - gk(y) || colorInt(x) - colorInt(y) || inner(x) - inner(y) || key(x) - key(y) || (x < y ? -1 : 1));
		const base = -(ord.length - 1) / 2;
		// a fresh seed with nothing to go by: colour order in a canonical frame (running east
		// or south), so two parallel corridors seeded apart still agree
		const ax = c.dirA[0], az = c.dirA[1];
		const flip = (Math.abs(ax) >= Math.abs(az) ? ax : az) < 0;
		const blind = !hexes.some((h) => want(h) != null || Math.abs(side(h)) > 0.05);
		if (blind && flip) ord = ord.slice().reverse();
		// the bundle stays centred on its line: only the ORDER is handed on (a bundle carried
		// off-centre through the network drifts sideways and wobbles where it splits)
		c.off = new Map(ord.map((h, i) => [h, base + i]));
		// the row's real width (a lone line handed an off-centre lane is still one lane wide)
		const vs = [...c.off.values()];
		c.spread = Math.max(...vs) - Math.min(...vs) + 1;
	}
	// two services of one colour never cross over each other: along every run they share
	// (straight on or round a turn), each corridor's order of the pair is made to agree
	// with its neighbour's, keeping the widest corridor of the run as it is
	{
		const pairs = new Map();
		for (const c of list) {
			const hs = [...c.hexes].filter((h) => String(h).length > 7).sort();
			for (let i = 0; i < hs.length; i++) for (let j = i + 1; j < hs.length; j++) {
				if (String(hs[i]).slice(0, 7) !== String(hs[j]).slice(0, 7)) continue;
				const k = hs[i] + "\u0001" + hs[j];
				if (!pairs.has(k)) pairs.set(k, [hs[i], hs[j], []]);
				pairs.get(k)[2].push(c);
			}
		}
		for (const [h1, h2, cs] of pairs.values()) {
			if (cs.length < 2) continue;
			const inSet = new Set(cs);
			const rel = (c) => Math.sign(c.off.get(h1) - c.off.get(h2));
			// neighbours: [o, agree-if-same-sign factor]
			const nb = (c) => {
				const out = [];
				for (const end of ["a", "b"]) {
					const my = end === "a" ? c.dirA : c.dirB;
					for (const { c: o, end: oe } of atNode.get(find(c[end])) || []) {
						if (o === c || !inSet.has(o)) continue;
						const od = oe === "a" ? o.dirA : o.dirB;
						if (-(my[0] * od[0] + my[1] * od[1]) < -0.3) continue;
						// o's offsets in c's frame: times (oe === "b" ? 1 : -1) * (end === "a" ? 1 : -1)
						out.push([o, (oe === "b" ? 1 : -1) * (end === "a" ? 1 : -1)]);
					}
				}
				return out;
			};
			const flip = new Map();
			const order = cs.slice().sort((x, y) => y.hexes.size - x.hexes.size || y.len - x.len);
			for (const seed of order) {
				if (flip.has(seed)) continue;
				flip.set(seed, false);
				const queue = [seed];
				while (queue.length) {
					const c = queue.shift();
					const rc = rel(c) * (flip.get(c) ? -1 : 1);
					for (const [o, f] of nb(c)) {
						if (flip.has(o)) continue;
						// agree: o's pair order seen in c's frame equals c's
						flip.set(o, rel(o) * f !== rc);
						queue.push(o);
					}
				}
			}
			for (const [c, f] of flip) if (f) { const a = c.off.get(h1); c.off.set(h1, c.off.get(h2)); c.off.set(h2, a); }
		}
	}
	// a line on its own runs down the middle of its corridor: the lane it was handed only
	// mattered for keeping the order through the bundles (an off-centre lone line loops
	// at tight corners); it slides into its lane where it joins the others
	for (const c of list) if (c.hexes.size === 1) { for (const h of c.off.keys()) c.off.set(h, 0); c.spread = 1; }
	// at each end: the lane each colour has in the corridor it runs straight on into (in
	// this corridor's frame), so lanes() can slide across instead of stepping at the stop
	for (const c of list) {
		c.cont = { a: new Map(), b: new Map() };
		for (const end of ["a", "b"]) {
			const my = end === "a" ? c.dirA : c.dirB;
			for (const h of c.hexes) {
				let best = null, bs = 0.38;
				for (const { c: o, end: oe } of atNode.get(find(c[end])) || []) {
					if (o === c || !o.off || !o.off.has(h)) continue;
					const od = oe === "a" ? o.dirA : o.dirB;
					const straight = -(my[0] * od[0] + my[1] * od[1]);
					if (straight < bs) continue;
					bs = straight;
					// o's lane there, turned into this corridor's frame (o's stacking offset is
					// added in lanes(), once it is known)
					best = { o, oe, sg: (oe === "b" ? 1 : -1) * (end === "a" ? 1 : -1) };
				}
				if (best != null) c.cont[end].set(h, best);
			}
		}
	}
}

const AXES = [[1, 0], [Math.SQRT1_2, Math.SQRT1_2], [0, 1], [-Math.SQRT1_2, Math.SQRT1_2]];
function unionIv(iv) {
	const v = iv.slice().sort((a, b) => a[0] - b[0]), out = [];
	for (const q of v) { if (out.length && q[0] <= out[out.length - 1][1] + 1e-6) out[out.length - 1][1] = Math.max(out[out.length - 1][1], q[1]); else out.push(q.slice()); }
	return out;
}
/**
 * Corridors that the layout has put on the SAME straight line (two lines that run side by
 * side on the ground, or that come into a station from the same side) would be drawn on
 * top of each other: over the stretch they share they are stacked side by side, each
 * keeping its own lanes, the one that comes from or heads off to a side taking that side.
 * Sets, per corridor end, c.shift (its stacking offset in its own a->b frame, in lanes) and
 * c.stackW (the stack's whole width); returns Map(line -> Map(corridor -> {mid, iv})) and
 * stores each segment leg's line on s.mtaLines.
 */
function coincidentRuns(drawn, unitW) {
	const tol = unitW * 0.3;
	// parallel legs this close are drawn overlapping (or touching): one line for the stack
	const near = unitW * 1.2;
	const lines = [];
	const lineOf = (P, Q) => {
		const ax = dirOf(Q[0] - P[0], Q[1] - P[1]) % 4, u = AXES[ax], n = [-u[1], u[0]];
		const perp = n[0] * P[0] + n[1] * P[1];
		let L = lines.find((l) => l.ax === ax && Math.abs(l.perp - perp) < near);
		if (!L) { L = { ax, u, n, perp, byC: new Map(), bias: new Map() }; lines.push(L); }
		return L;
	};
	const polys = new Map();
	const corrs = new Set();
	for (const s of drawn) {
		if (!s.mtaLegs || !s.octi) continue;
		const C = s.octi, legs = s.mtaLegs;
		s.mtaLines = [];
		for (let k = 0; k < legs.length; k++) {
			const P = C[k], Q = C[k + 1], c = legs[k].c;
			corrs.add(c);
			if (!P || !Q || d2(P, Q) < 1e-6) continue;
			const L = lineOf(P, Q);
			s.mtaLines[k] = L;
			const t0 = L.u[0] * P[0] + L.u[1] * P[1], t1 = L.u[0] * Q[0] + L.u[1] * Q[1];
			if (!L.byC.has(c)) L.byC.set(c, { c, iv: [], ps: [], ps0: [] });
			L.byC.get(c).iv.push([Math.min(t0, t1), Math.max(t0, t1)]);
			// where it is drawn: shifted by its carry along its own a->b left normal
			const ql = d2(P, Q), sgn = (legs[k].fwd ? 1 : -1) * ((L.n[0] * -(Q[1] - P[1]) + L.n[1] * (Q[0] - P[0])) / ql >= 0 ? 1 : -1);
			L.byC.get(c).ps.push(L.n[0] * P[0] + L.n[1] * P[1] + (c.carry || 0) * unitW * sgn);
			L.byC.get(c).ps0.push(L.n[0] * P[0] + L.n[1] * P[1]);
		}
		for (let k = 0; k < legs.length;) {
			let j = k;
			while (j + 1 < legs.length && legs[j + 1].c === legs[k].c) j++;
			const c = legs[k].c;
			if (!polys.has(c)) { const pl = C.slice(k, j + 2).map((q) => q.slice()); if (!legs[k].fwd) pl.reverse(); polys.set(c, pl); }
			k = j + 1;
		}
	}
	for (const c of corrs) { c.shift = { a: 0, b: 0 }; c.stackW = { a: c.spread || 1, b: c.spread || 1 }; c.stackSign = { a: 1, b: 1 }; c.mates = { a: [], b: [] }; }
	// which side corridor c comes onto line L from (or leaves it to) at position t: + is n
	const sideAt = (c, L, t, perp) => {
		const pl = polys.get(c);
		if (!pl) return 0;
		const on = (p) => Math.abs(L.n[0] * p[0] + L.n[1] * p[1] - perp) < tol;
		for (let i = 0; i < pl.length; i++) {
			const p = pl[i];
			if (!on(p) || Math.abs(L.u[0] * p[0] + L.u[1] * p[1] - t) > tol) continue;
			let sum = 0;
			for (const j of [i - 1, i + 1]) {
				if (j < 0 || j >= pl.length || on(pl[j])) continue;
				const d = L.n[0] * pl[j][0] + L.n[1] * pl[j][1] - perp;
				sum += Math.max(-1, Math.min(1, d / unitW));
			}
			return sum;
		}
		return 0;
	};
	for (const L of lines) {
		const items = [...L.byC.values()];
		if (items.length < 2) continue;
		for (const it of items) { it.iv = unionIv(it.iv); it.ov = []; it.adj = new Set(); it.perp = it.ps.reduce((a, b) => a + b, 0) / it.ps.length; it.perp0 = it.ps0.reduce((a, b) => a + b, 0) / it.ps0.length; }
		for (let i = 0; i < items.length; i++) for (let j = i + 1; j < items.length; j++) {
			// drawn side by side already (a lane or more clear): nothing to stack
			const wij = ((items[i].c.spread || 1) + (items[j].c.spread || 1)) / 2;
			if (Math.abs(items[i].perp - items[j].perp) > wij * unitW * 0.98) continue;
			for (const a of items[i].iv) for (const b of items[j].iv) {
				const lo = Math.max(a[0], b[0]), hi = Math.min(a[1], b[1]);
				if (hi - lo <= tol) continue;
				items[i].ov.push([lo, hi]); items[j].ov.push([lo, hi]);
				items[i].adj.add(items[j]); items[j].adj.add(items[i]);
			}
		}
		const seen = new Set();
		for (const it0 of items) {
			if (seen.has(it0) || !it0.adj.size) continue;
			const comp = [], stack = [it0];
			seen.add(it0);
			while (stack.length) { const x = stack.pop(); comp.push(x); for (const y of x.adj) if (!seen.has(y)) { seen.add(y); stack.push(y); } }
			const pMean = comp.reduce((a, it) => a + it.perp, 0) / comp.length;
			for (const it of comp) {
				it.ov = unionIv(it.ov);
				it.score = 0;
				for (const [lo, hi] of it.ov) it.score += sideAt(it.c, L, lo, it.perp0) + sideAt(it.c, L, hi, it.perp0);
				// where it already runs to one side of the others, that side breaks a tie
				it.score += 0.01 * (it.perp - pMean) / unitW;
			}
			// corridors that follow one another along the line (end to end, not overlapping:
			// the same lines from station to station) are ONE track of the stack
			const overlaps = (x, y) => x.iv.some((a) => y.iv.some((b) => Math.min(a[1], b[1]) - Math.max(a[0], b[0]) > tol));
			const touches = (x, y) => x.iv.some((a) => y.iv.some((b) => Math.abs(a[1] - b[0]) <= tol || Math.abs(b[1] - a[0]) <= tol));
			const common = (x, y) => [...x.c.hexes].some((h) => y.c.hexes.has(h));
			const tracks = [];
			for (const it of comp.slice().sort((x, y) => x.iv[0][0] - y.iv[0][0])) {
				let best = null;
				for (const tr of tracks) {
					if (tr.items.some((m) => overlaps(m, it)) || !tr.items.some((m) => touches(m, it))) continue;
					if (!best || (common(tr.items[0], it) && !common(best.items[0], it))) best = tr;
				}
				if (best) best.items.push(it); else tracks.push({ items: [it] });
			}
			for (const tr of tracks) {
				tr.w = Math.max(...tr.items.map((m) => m.c.spread || 1));
				tr.score = tr.items.reduce((a, m) => a + m.score, 0);
				tr.key = tr.items.map((m) => m.c.key).sort()[0];
			}
			tracks.sort((x, y) => x.score - y.score || (x.key < y.key ? -1 : 1));
			const W = tracks.reduce((a, tr) => a + tr.w, 0);
			let cur = -W / 2;
			// the stack is centred where its corridors were, each moved from where it was
			let ref = comp.reduce((a, it) => a + it.perp * (it.c.spread || 1), 0) / comp.reduce((a, it) => a + (it.c.spread || 1), 0);
			// ...unless ONE track runs straight through the whole stretch (on along the line
			// beyond it at both ends): that trunk keeps its place and the lines that join it
			// from the side move over beside it (a trunk line never jogs for a joiner)
			{
				let lo = Infinity, hi = -Infinity;
				for (const it of comp) for (const [a, b] of it.ov) { lo = Math.min(lo, a); hi = Math.max(hi, b); }
				const ext = tracks.map((tr) => {
					// the track's lines along this line, through the stops either side of the stretch
					const own = new Set(tr.items.flatMap((m) => [...m.c.hexes]));
					const iv = unionIv(items.filter((m) => [...m.c.hexes].some((h) => own.has(h)) && (tr.items.indexOf(m) >= 0 || !comp.includes(m))).flatMap((m) => m.iv));
					return { both: iv.some(([a, b]) => a < lo - unitW && b > hi + unitW), one: iv.some(([a, b]) => a < lo - unitW || b > hi + unitW) };
				});
				let trunks = tracks.filter((tr, i) => ext[i].both);
				// ...or, where none does, ONE track that runs on beyond it at one end (the
				// others join it there and leave it, or turn off with it, at the other)
				// (the widest of those, if one is: a thinner line gives way to a wider bundle)
				if (!trunks.length) {
					trunks = tracks.filter((tr, i) => ext[i].one);
					const wMax = Math.max(0, ...trunks.map((tr) => tr.w));
					trunks = trunks.filter((tr) => tr.w === wMax);
				}
				if (trunks.length === 1) {
					let cur2 = -W / 2;
					for (const tr of tracks) {
						if (tr === trunks[0]) { const tp = tr.items.reduce((a, m) => a + m.perp, 0) / tr.items.length; ref = tp - (cur2 + tr.w / 2) * unitW; break; }
						cur2 += tr.w;
					}
				}
			}
			const midOf = new Map();
			for (const tr of tracks) {
				const tp = tr.items.reduce((a, m) => a + m.perp, 0) / tr.items.length;
				for (const m of tr.items) midOf.set(m, cur + tr.w / 2 - (tp - ref) / unitW);
				cur += tr.w;
			}
			const endsHere = [];
			for (const it of comp) {
				const mid = midOf.get(it);
				L.bias.set(it.c, { mid, iv: it.ov });
				// a corridor end inside the stack: its offset there, in the corridor's frame
				const pl = polys.get(it.c);
				if (!pl || pl.length < 2) continue;
				for (const end of ["a", "b"]) {
					const p = end === "a" ? pl[0] : pl[pl.length - 1], q = end === "a" ? pl[1] : pl[pl.length - 2];
					if (Math.abs(L.n[0] * p[0] + L.n[1] * p[1] - it.perp0) > tol || Math.abs(L.n[0] * q[0] + L.n[1] * q[1] - it.perp0) > tol) continue;
					const tp = L.u[0] * p[0] + L.u[1] * p[1];
					if (!it.ov.some(([lo, hi]) => tp >= lo - tol && tp <= hi + tol)) continue;
					// travel a->b at this end, and its left normal
					const tx = end === "a" ? q[0] - p[0] : p[0] - q[0], tz = end === "a" ? q[1] - p[1] : p[1] - q[1], tl = Math.hypot(tx, tz) || 1;
					const dot = (L.n[0] * -tz + L.n[1] * tx) / tl;
					it.c.shift[end] = mid * Math.sign(dot);
					it.c.stackW[end] = W;
					it.c.stackSign[end] = Math.sign(dot) || 1;
					endsHere.push({ c: it.c, end, p });
				}
			}
			// corridors stacked into the same station: each other's neighbours there
			for (const e of endsHere) for (const f of endsHere) if (e !== f && d2(e.p, f.p) < tol) e.c.mates[e.end].push({ c: f.c, end: f.end });
		}
	}
	return lines;
}

/**
 * After map.js's own per-sample slots: put every main segment on its corridors' lanes.
 * ribbonScreenPath offsets by slots[i] * unit * offSign along the left normal of the
 * segment's own direction, so a corridor lane is flipped when the segment runs b -> a.
 */
function lanes(drawn) {
	const unitW = sheetUnit();
	// a corridor that is not stacked against another may sit off its centreline as a
	// whole (c.carry, in lanes, its own a->b frame): it keeps the lanes its lines have in
	// the bundle they run on into, instead of sliding back to the middle after every split
	{
		const cors = new Set();
		for (const sg of drawn) for (const lg of sg.mtaLegs || []) cors.add(lg.c);
		for (const c of cors) { c.carry = 0; c.shift = null; c.offX = null; }
		const laneOf = (o, h) => (o.offX && o.offX.has(h) ? o.offX.get(h) : o.off.get(h) + (o.carry || 0));
		const free = new Set([...cors].filter((c) => c.off && c.cont));
		// the shift corridor c needs at `end` to meet its neighbours there (null: none, or
		// its lines there want different shifts), and how wide the bundle it meets is
		// each corridor end's leaving direction (from the drawn legs)
		const away = new Map();
		for (const sg of drawn) {
			if (!sg.mtaLegs || !sg.octi) continue;
			const C = sg.octi;
			sg.mtaLegs.forEach((lg, k) => {
				const P = C[k], Q = C[k + 1], l = d2(P, Q) || 1;
				const u = [(Q[0] - P[0]) / l, (Q[1] - P[1]) / l];
				if (!away.has(lg.c)) away.set(lg.c, {});
				const m = away.get(lg.c);
				// leg runs a->b when fwd: its start leaves a, its end leaves b backwards
				const first = lg.fwd ? "a" : "b", last = lg.fwd ? "b" : "a";
				if (k === 0 || sg.mtaLegs[k - 1].c !== lg.c) m[first] = u;
				if (k === sg.mtaLegs.length - 1 || sg.mtaLegs[k + 1].c !== lg.c) m[last] = [-u[0], -u[1]];
			});
		}
		// a shift must not push a corridor onto another one running beside it
		const pieces = new Map();
		for (const sg of drawn) {
			if (!sg.mtaLegs || !sg.octi) continue;
			sg.mtaLegs.forEach((lg, k) => {
				const P = sg.octi[k], Q = sg.octi[k + 1], l = d2(P, Q);
				if (l < 1e-6) return;
				const u = [(Q[0] - P[0]) / l * (lg.fwd ? 1 : -1), (Q[1] - P[1]) / l * (lg.fwd ? 1 : -1)];
				if (!pieces.has(lg.c)) pieces.set(lg.c, []);
				pieces.get(lg.c).push({ P, Q, u, n: [-u[1], u[0]] });
			});
		}
		const collides = (c, v) => {
			for (const a of pieces.get(c) || []) {
				const ta = [a.P[0] * a.u[0] + a.P[1] * a.u[1], a.Q[0] * a.u[0] + a.Q[1] * a.u[1]].sort((x, y) => x - y);
				for (const [o, list] of pieces) {
					if (o === c) continue;
					const need = ((c.spread || 1) + (o.spread || 1)) / 2 * unitW * 0.95;
					for (const b of list) {
						if (Math.abs(a.u[0] * b.u[1] - a.u[1] * b.u[0]) > 1e-3) continue;
						const tb = [b.P[0] * a.u[0] + b.P[1] * a.u[1], b.Q[0] * a.u[0] + b.Q[1] * a.u[1]].sort((x, y) => x - y);
						if (Math.min(ta[1], tb[1]) - Math.max(ta[0], tb[0]) < unitW * 0.5) continue;
						const base = (b.P[0] - a.P[0]) * a.n[0] + (b.P[1] - a.P[1]) * a.n[1] + (b.n[0] * a.n[0] + b.n[1] * a.n[1]) * (o.carry || 0) * unitW;
						const now = Math.abs(base - (c.carry || 0) * unitW), then = Math.abs(base - v * unitW);
						if (then < need && then < now - 1e-6) return true;
					}
				}
			}
			return false;
		};
		const straightOn = (c, end, o, oe) => {
			const p = away.get(c), q = away.get(o);
			if (!p || !q || !p[end] || !q[oe]) return false;
			return p[end][0] * q[oe][0] + p[end][1] * q[oe][1] < -0.99;
		};
		const want = (c, end, only) => {
			const ds = [], hs = [];
			let w = 0;
			for (const [h, e] of c.cont[end]) {
				if (only && e.o !== only) return null;
				// lanes carry over only where the line runs straight on (a turn takes up any shift)
				if (!straightOn(c, end, e.o, e.oe)) continue;
				if (!c.off.has(h) || !e.o.off || !e.o.off.has(h)) continue;
				ds.push(e.sg * (laneOf(e.o, h) + (e.o.shift ? e.o.shift[e.oe] : 0)) - c.off.get(h));
				hs.push(h);
				w = Math.max(w, e.o.stackW ? e.o.stackW[e.oe] : (e.o.spread || 1));
			}
			if (!ds.length) return null;
			if (Math.max(...ds) - Math.min(...ds) > 0.01) {
				// the lines want different shifts: a line between them ended here. They may
				// keep their lanes, gap and all, if every line of the corridor is among them
				// and their order is the corridor's own
				if (hs.length !== c.off.size) return null;
				const lane = hs.map((h, i) => [c.off.get(h), c.off.get(h) + ds[i]]).sort((p, q) => p[0] - q[0]);
				for (let i = 1; i < lane.length; i++) if (lane[i][1] <= lane[i - 1][1]) return null;
				return { v: ds.reduce((a, b) => a + b, 0) / ds.length, w, gap: new Map(hs.map((h, i) => [h, c.off.get(h) + ds[i]])) };
			}
			return { v: ds[0], w };
		};
		// anchored: a corridor running on into a WIDER bundle keeps its lanes from there
		// (both ends: the wider bundle's)
		// (three rounds: an anchor's own bundle may itself have moved in the round before)
		for (let round = 0; round < 3; round++) {
		const done = new Set(), queue = [];
		const ok = (c, v) => !collides(c, v);
		for (const c of free) {
			const own = c.spread || 1;
			const t = ["a", "b"].map((end) => want(c, end)).filter((x) => x && x.w > own).sort((p, q) => q.w - p.w);
			if (!t.length) continue;
			if (!ok(c, t[0].v)) continue;
			c.carry = t[0].v;
			if (t[0].gap) {
				// a gap is held over this one corridor only (it closes at its far end)
				c.offX = t[0].gap;
				const vs = [...t[0].gap.values()];
				c.spread = Math.max(...vs) - Math.min(...vs) + 1;
				done.add(c);
				continue;
			}
			done.add(c); queue.push(c);
		}
		// ...and the corridors that run on from those with the same lines take the same
		// lanes, exactly (no averaging: a shift is held, or changed once)
		while (queue.length) {
			const c = queue.shift();
			for (const end of ["a", "b"]) {
				const seen = new Set();
				for (const [, e] of c.cont[end]) {
					const n = e.o;
					if (seen.has(n) || done.has(n) || !free.has(n) || (n.spread || 1) > (c.spread || 1)) continue;
					seen.add(n);
					const t = want(n, e.oe, c);
					if (!t || t.gap || !ok(n, t.v)) continue;
					// a corridor that turns takes the shift as far as its bend, and hands it no further
					n.carry = t.v; done.add(n); if (!n.bent) queue.push(n);
				}
			}
		}
		}
	}
	// corridors that still run on one line after that are stacked side by side
	coincidentRuns(drawn, unitW);
	const offOf = (c, id) => { const o = c.off ? c.off.get(id) : null; if (o == null) return null; return c.offX && c.offX.has(id) ? c.offX.get(id) : o + (c.carry || 0); };
	// the lane at the stop: where both sides are stacks of the same width, half way; else
	// the wider side's lane (the narrower one slides across to it)
	// ...and between two of one width where only one side turns before its next stop, the
	// turning side takes the whole change at its bend (no half steps either side of a dot)
	const meet = (own, wOwn, other, ownBent) => {
		if (!other) return own;
		if (wOwn > other.w) return own;
		if (other.w > wOwn) return other.v;
		if (ownBent != null && other.bent != null && !ownBent !== !other.bent) return ownBent ? other.v : own;
		return (own + other.v) / 2;
	};
	// how far a corridor's lanes slide (in its frame) to meet the lanes they run on into at
	// a stop; a line that ends there moves with them, or with its stack neighbours, so it
	// keeps its place beside them instead of landing in another line's lane
	const deltaOwn = (c, end) => {
		if (!c.cont) return null;
		let sum = 0, n = 0;
		for (const [h, e] of c.cont[end]) {
			const own = offOf(c, h) + (c.shift ? c.shift[end] : 0);
			const ov = e.sg * (offOf(e.o, h) + (e.o.shift ? e.o.shift[e.oe] : 0));
			const w = e.o.stackW ? e.o.stackW[e.oe] : (e.o.spread || 1);
			sum += meet(own, c.stackW ? c.stackW[end] : (c.spread || 1), { v: ov, w, bent: !!e.o.bent }, !!c.bent) - own; n++;
		}
		return n ? sum / n : null;
	};
	const endDelta = (c, end) => {
		const d = deltaOwn(c, end);
		if (d != null) return d;
		let sum = 0, n = 0;
		for (const { c: m, end: me } of (c.mates && c.mates[end]) || []) {
			const dm = deltaOwn(m, me);
			if (dm == null) continue;
			sum += dm * m.stackSign[me] * c.stackSign[end]; n++;
		}
		return n ? sum / n : 0;
	};
	for (const s of drawn) {
		if (!s.mtaLegs || !s.octi) continue;
		const C = s.octi, cum = [0];
		for (let i = 1; i < C.length; i++) cum.push(cum[i - 1] + d2(C[i - 1], C[i]));
		const pts = s.drawPts, n = pts.length;
		const cumD = [0];
		for (let i = 1; i < n; i++) cumD.push(cumD[i - 1] + d2(pts[i - 1], pts[i]));
		const total = cumD[n - 1];
		// leg k runs from corner k to corner k+1; scale the corner distances onto the
		// sample distances (the two agree up to the thinning)
		const legs = s.mtaLegs, K = legs.length;
		const fx = total / Math.max(1e-6, cum[Math.min(cum.length - 1, K)]);
		const legStart = (k) => cum[k] * fx, legLen = (k) => (cum[k + 1] - cum[k]) * fx;
		// corner k (0 < k < K) is a real bend, not two corridors meeting in line
		const bendAt = (k) => {
			if (k <= 0 || k >= C.length - 1) return false;
			const a = C[k - 1], b = C[k], c = C[k + 1];
			const ux = b[0] - a[0], uz = b[1] - a[1], vx = c[0] - b[0], vz = c[1] - b[1];
			return (ux * vx + uz * vz) / ((Math.hypot(ux, uz) || 1) * (Math.hypot(vx, vz) || 1)) < 0.999;
		};
		const rows = new Array(n);
		let widest = 1;
		{
			let k = 0;
			for (let i = 0; i < n; i++) {
				while (k < K - 1 && cumD[i] > legStart(k + 1) + 1e-6) k++;
				rows[i] = legs[k].c.spread || 1;
				widest = Math.max(widest, rows[i]);
			}
		}
		const sign = (lg) => (lg.fwd ? 1 : -1) * (s.offSign || 1);
		const endOf = (lg, atStart) => (lg.fwd === atStart ? "a" : "b");
		const cont = (lg, atStart, id) => {
			if (!lg.c.cont) return null;
			const e = lg.c.cont[endOf(lg, atStart)].get(id);
			if (e == null) return null;
			const ov = offOf(e.o, id) + (e.o.shift ? e.o.shift[e.oe] : 0);
			return { v: e.sg * ov * sign(lg), w: e.o.stackW ? e.o.stackW[e.oe] : (e.o.spread || 1), bent: !!e.o.bent };
		};
		const stackAt = (lg, atStart) => (lg.c.stackW ? lg.c.stackW[endOf(lg, atStart)] : (lg.c.spread || 1));
		// the stacking offset along the segment (coincidentRuns): held over the stretch the
		// corridors share, slid in before it and out after it at 45 degrees, clear of bends
		const margin = (k) => Math.min(unitW * CORNER_THIN, legLen(k) * 0.4);
		const pieces = [];
		for (let k = 0; k < K; k++) {
			const L = s.mtaLines && s.mtaLines[k];
			const info = L && L.bias.get(legs[k].c);
			if (!info) continue;
			const P = C[k], Q = C[k + 1];
			const tP = L.u[0] * P[0] + L.u[1] * P[1], tQ = L.u[0] * Q[0] + L.u[1] * Q[1];
			if (Math.abs(tQ - tP) < 1e-6) continue;
			const ql = d2(P, Q);
			const sb = info.mid * Math.sign((L.n[0] * -(Q[1] - P[1]) + L.n[1] * (Q[0] - P[0])) / ql) * (s.offSign || 1);
			for (const [lo, hi] of info.iv) {
				const fa = (lo - tP) / (tQ - tP), fb = (hi - tP) / (tQ - tP);
				const f0 = Math.max(0, Math.min(fa, fb)), f1 = Math.min(1, Math.max(fa, fb));
				if (f1 - f0 < 1e-6) continue;
				pieces.push({ xa: legStart(k) + f0 * legLen(k), xb: legStart(k) + f1 * legLen(k), sb, ka: f0 < 1e-6 ? k : -1, kb: f1 > 1 - 1e-6 ? k : -1 });
			}
		}
		pieces.sort((p, q) => p.xa - q.xa);
		const runs = [];
		for (const p of pieces) {
			const r = runs[runs.length - 1];
			if (r && Math.abs(r.sb - p.sb) < 0.02 && p.xa - r.xb < 1e-3) { r.xb = Math.max(r.xb, p.xb); r.kb = p.kb; }
			else runs.push(Object.assign({}, p));
		}
		const biasRamps = [];
		const legAt = (x) => { let k = 0; while (k < K - 1 && legStart(k + 1) <= x + 1e-6) k++; return k; };
		// nothing runs on from this end of the segment (the end of the line)
		const lineEnds = (atStart) => { const lg = legs[atStart ? 0 : K - 1]; const m = lg.c.cont && lg.c.cont[endOf(lg, atStart)]; return !m || !m.size; };
		for (const r of runs) {
			const Lr = Math.abs(r.sb) * unitW;
			if (r.xa > 1e-3) {
				// in: before the stretch; where it starts at a bend, AT the bend (the two legs'
				// lanes meet in the corner and no slide shows). A line running straight into the
				// stretch from its terminal takes its lane there: no slide
				const jb = r.ka >= 0 && bendAt(r.ka) ? r.ka : -1;
				let straight = true;
				for (let k = legAt(r.xa); k >= 1; k--) if (legStart(k) < r.xa - 1e-6 && bendAt(k)) straight = false;
				if (jb > 0) biasRamps.push({ x0: legStart(jb), x1: legStart(jb), dv: r.sb });
				else if (straight && lineEnds(true)) biasRamps.push({ x0: -1, x1: -1, dv: r.sb });
				else {
					const x1 = Math.max(0, r.xa - unitW);
					biasRamps.push({ x0: Math.max(0, x1 - Lr), x1, dv: r.sb });
				}
			} else biasRamps.push({ x0: -1, x1: -1, dv: r.sb });
			if (r.xb < total - 1e-3) {
				// out: the same, the lane held straight on to the terminal
				const jb = r.kb >= 0 && bendAt(r.kb + 1) ? r.kb + 1 : -1;
				let straight = true;
				for (let k = legAt(r.xb) + 1; k < K; k++) if (legStart(k) > r.xb + 1e-6 && bendAt(k)) straight = false;
				if (jb > 0) biasRamps.push({ x0: legStart(jb), x1: legStart(jb), dv: -r.sb });
				else if (straight && lineEnds(false)) { /* held to the end of the line */ }
				else {
					const x0 = Math.min(total, r.xb + unitW);
					biasRamps.push({ x0, x1: Math.min(total, x0 + Lr), dv: -r.sb });
				}
			}
		}
		const rampAt = (list, x) => { let y = 0; for (const r of list) y += r.dv * (r.x1 - r.x0 < 1e-6 ? (x >= r.x1 ? 1 : 0) : Math.min(1, Math.max(0, (x - r.x0) / (r.x1 - r.x0)))); return y; };
		const biasAt = (x) => rampAt(biasRamps, x);
		/**
		 * One lane's slot along the segment, piecewise linear: it holds its corridor's lane
		 * and, where that changes, slides across at exactly 45 degrees (one lane of shift over
		 * one lane of run), the whole slide on ONE straight leg, never round a corner.
		 */
		const slotsOf = (id) => {
			const v = legs.map((lg) => { const o = offOf(lg.c, id); return o == null ? null : o * sign(lg); });
			for (let k = 0; k < K; k++) if (v[k] == null) v[k] = k > 0 && v[k - 1] != null ? v[k - 1] : (v.find((x) => x != null) || 0);
			const ramps = [];                       // {x0, x1, dv}
			// a slide keeps clear of the bends, where the samples are thinned (a slide there
			// would be squeezed into a step)
			const room = legs.map((_, k) => ({ lo: legStart(k) + (bendAt(k) ? margin(k) : 0), hi: legStart(k) + legLen(k) - (bendAt(k + 1) ? margin(k) : 0) }));
			// at the two stops: meet the next corridor's lane half way
			const hold = unitW * STOP_HOLD;
			const sA = biasAt(0), sB = biasAt(total);
			const ownA = v[0] + sA, ownB = v[K - 1] + sB;
			const ends = (lg, atStart, own) => cont(lg, atStart, id) || { v: own + endDelta(lg.c, endOf(lg, atStart)) * sign(lg), w: Infinity };
			const start = meet(ownA, stackAt(legs[0], true), ends(legs[0], true, ownA), !!legs[0].c.bent);
			const stop2 = meet(ownB, stackAt(legs[K - 1], false), ends(legs[K - 1], false, ownB), !!legs[K - 1].c.bent);
			// the line runs straight through the stop's dot: it holds that lane for a stub
			// before it slides (a slide starting AT the dot would cross it at an angle)
			const hA = Math.min(hold, legLen(0) * 0.45), hB = Math.min(hold, legLen(K - 1) * 0.45);
			room[0].lo = hA; room[K - 1].hi = total - hB;
			// a stop's slide may run on along every leg that continues straight, up to the
			// first real bend
			let limA = room[0].hi, kA = 0;
			while (kA + 1 < K && !bendAt(kA + 1)) { kA++; limA = room[kA].hi; }
			let limB = room[K - 1].lo, kB = K - 1;
			while (kB - 1 >= 0 && !bendAt(kB)) { kB--; limB = room[kB].lo; }
			const takeLo = (x) => { for (let k = 0; k < K; k++) if (room[k].lo < x && room[k].hi > room[k].lo) room[k].lo = Math.min(room[k].hi, Math.max(room[k].lo, x)); };
			const takeHi = (x) => { for (let k = 0; k < K; k++) if (room[k].hi > x && room[k].hi > room[k].lo) room[k].hi = Math.max(room[k].lo, Math.min(room[k].hi, x)); };
			// where the stop's lane differs from the corridor's and a bend comes before any
			// other change, the lane changes AT that bend: the two legs' lanes meet in the
			// corner, and no slide shows at all
			const firstBend = () => { for (let k = 1; k < K; k++) { if (bendAt(k)) return k; if (Math.abs(v[k] - v[k - 1]) > 1e-3) return -1; } return -1; };
			const lastBend = () => { for (let k = K - 1; k >= 1; k--) { if (bendAt(k)) return k; if (Math.abs(v[k] - v[k - 1]) > 1e-3) return -1; } return -1; };
			const bA = Math.abs(ownA - start) > 1e-3 ? firstBend() : -1;
			const bB = Math.abs(ownB - stop2) > 1e-3 ? lastBend() : -1;
			if (bA > 0) {
				if (bA !== bB) ramps.push({ x0: legStart(bA), x1: legStart(bA), dv: ownA - start });
			} else if (Math.abs(ownA - start) > 1e-3) {
				const L = Math.max(0, Math.min(Math.abs(ownA - start) * unitW, limA - room[0].lo));
				const x0 = room[0].lo;
				ramps.push({ x0, x1: x0 + L, dv: ownA - start });
				takeLo(x0 + L);
			}
			if (bB > 0 && bA !== bB) {
				ramps.push({ x0: legStart(bB), x1: legStart(bB), dv: stop2 - ownB });
			} else if (bB > 0 && bA === bB) {
				// both stops change at the one bend: the segment holds the stop lanes either side of it
				ramps.push({ x0: legStart(bB), x1: legStart(bB), dv: (ownA - start) + (stop2 - ownB) });
			} else if (Math.abs(ownB - stop2) > 1e-3) {
				const L = Math.max(0, Math.min(Math.abs(ownB - stop2) * unitW, room[K - 1].hi - limB));
				const x1 = room[K - 1].hi;
				ramps.push({ x0: x1 - L, x1, dv: stop2 - ownB });
				takeHi(x1 - L);
			}
			// between corridors: on the leg after the corner if it has room, else the one before
			for (let k = 1; k < K; k++) {
				const dv = v[k] - v[k - 1];
				if (Math.abs(dv) < 1e-3) continue;
				// at a bend: in the corner
				if (bendAt(k)) { ramps.push({ x0: legStart(k), x1: legStart(k), dv }); continue; }
				// where only one of the two corridors turns, the change is made at its bend (as
				// at a stop): the lanes meet in that corner instead of sliding across in line
				if (legs[k].c !== legs[k - 1].c && !legs[k - 1].c.bent !== !legs[k].c.bent) {
					let j = -1;
					if (legs[k - 1].c.bent) { for (let i = k - 1; i >= 1 && legs[i - 1].c === legs[k - 1].c; i--) if (bendAt(i)) { j = i; break; } }
					else { for (let i = k + 1; i < K && legs[i].c === legs[k].c; i++) if (bendAt(i)) { j = i; break; } }
					if (j > 0) { ramps.push({ x0: legStart(j), x1: legStart(j), dv }); continue; }
				}
				const L = Math.abs(dv) * unitW;
				const after = room[k].hi - room[k].lo, before = room[k - 1].hi - room[k - 1].lo;
				// slide while still in the narrower bundle: before lines join (so the room is
				// made before they come in from the side), after they part
				const wPrev = legs[k - 1].c.spread || 1, wNext = legs[k].c.spread || 1;
				const useAfter = wNext < wPrev ? after > 1e-6 : wNext > wPrev ? before < Math.min(L, after) * 0.5 : (after >= L || after >= before);
				if (useAfter) {
					const x0 = room[k].lo, x1 = Math.min(room[k].hi, x0 + L);
					ramps.push({ x0, x1, dv }); room[k].lo = x1;
				} else {
					// before a join: done a lane short of it (the joining lines' inner edge
					// reaches the bundle ahead of the corner)
					const gap = wNext > wPrev ? Math.max(0, Math.min(unitW, before - L)) : 0;
					const x1 = room[k - 1].hi - gap, x0 = Math.max(room[k - 1].lo, x1 - L);
					ramps.push({ x0, x1, dv }); room[k - 1].hi = x0;
				}
			}
			// the stop lanes are the corridor's lanes plus the stacking: the stacking itself is
			// added on its own ramps
			const fn = (x) => start - sA + rampAt(ramps, x) + biasAt(x);
			const out = cumD.map(fn);
			const breaks = [];
			for (const r of ramps.concat(biasRamps)) if (r.x1 >= 0) breaks.push(r.x0, r.x1);
			out.spec = { fn, breaks };
			return out;
		};
		const ids = s.mtaIds && s.mtaIds.length ? s.mtaIds : [s.hex];
		const per = ids.map((id) => ({ id, slots: slotsOf(id), key: id.length > 7 ? id.slice(8) : "", dotted: !!(api.services && api.services.dotted.has(id)) }));
		s.mtaLane = per.length === 1 ? per[0].key : "";
		const legX = [];
		for (let k = 0; k <= K; k++) legX.push(k < K ? legStart(k) : total);
		const rowAt = [];
		for (let k = 0; k <= K; k++) rowAt.push(Math.max(k > 0 ? legs[k - 1].c.spread || 1 : 1, k < K ? legs[k].c.spread || 1 : 1));
		s.mtaGeo = { legX, rowAt, K };
		if (per.length === 1) { s.slots = per[0].slots; s.subLanes = null; }
		else {
			s.slots = cumD.map((_, i) => per.reduce((a, q) => a + q.slots[i], 0) / per.length);
			const fs = per.map((q) => q.slots.spec);
			s.slots.spec = { fn: (x) => fs.reduce((a, f) => a + f.fn(x), 0) / fs.length, breaks: [].concat(...fs.map((f) => f.breaks)) };
			s.subLanes = per;
		}
		s.rowsAt = rows;
		s.rowEnds = [rows[0], rows[n - 1]];
		s.slotMax = widest;
		s.count = Math.max(s.count || 1, widest);
	}
}

/**
 * Which service each drawn segment carries, as lane ids: the colour alone where it
 * carries one service, else colour + "#" + service ("#93b3d7#C", "#93b3d7#E") for every
 * segment of that colour, so a service keeps its lane id from corridor to corridor.
 *   - a "*" variant (map.js's express / diamond) that never runs past a stop its colour
 *     calls at (a short turn) is the base service, no lane of its own
 *   - an express that runs in one direction only is a peak service: dotted
 * Returns {ids: Map(seg id -> [lane id]), dotted: Set(lane id), keyOfLabel: Map(label -> key)}.
 */
function serviceLanes(all) {
	const byPair = new Map();
	for (const s of all) byPair.set(s.hex + "|" + pairKeyOf(s.partA, s.partB), s);
	const routes = [];
	for (const rt of visibleRoutes()) {
		if (rt.hidden || (rt.mode && rt.mode !== "train") || routeIsSecondary(rt)) continue;
		const label = routeServiceLabel(rt) || "";
		if (!label) continue;
		const plats = rt.platforms || [];
		const stops = new Set(), covers = new Set(), passed = new Set(), dirLegs = [];   // passed: covered running past a stop
		for (const pid of plats) { const p = partOfPlatform(pid); if (p) stops.add(p); }
		for (let i = 0; i < plats.length - 1; i++) {
			const a = partOfPlatform(plats[i]), b = partOfPlatform(plats[i + 1]);
			if (!a || !b || a === b) continue;
			dirLegs.push(a + ">" + b);
			const seg = byPair.get(rt.hex + "|" + pairKeyOf(a, b));
			if (!seg) continue;
			const skip = !!(seg.suppressed && seg.coveredBy && seg.coveredBy.length);
			for (const id of skip ? seg.coveredBy : [seg.id]) { covers.add(id); if (skip) passed.add(id); }
		}
		const ends = [partOfPlatform(plats[0]), partOfPlatform(plats[plats.length - 1])];
		routes.push({ rt, hex: rt.hex, label, stops, covers, passed, dirLegs, ends });
	}
	const segById = new Map(all.map((s) => [s.id, s]));
	// which parts each colour calls at
	const callsOf = new Map();
	for (const r of routes) { if (!callsOf.has(r.hex)) callsOf.set(r.hex, new Set()); for (const p of r.stops) callsOf.get(r.hex).add(p); }
	const keyOfLabel = new Map();
	const labels = new Map();                 // label -> routes
	for (const r of routes) { if (!labels.has(r.label)) labels.set(r.label, []); labels.get(r.label).push(r); }
	for (const [label, rs] of labels) {
		let key = label;
		if (/\*$/.test(label)) {
			const hexCalls = callsOf.get(rs[0].hex) || new Set();
			let skips = false;
			for (const r of rs) for (const id of r.covers) {
				const sg = segById.get(id);
				if (!sg) continue;
				for (const p of [sg.partA, sg.partB]) if (!r.stops.has(p) && hexCalls.has(p)) skips = true;
			}
			if (!skips) key = label.replace(/\*+$/, "");
		}
		keyOfLabel.set(label, key);
	}
	// per segment: the services on it
	const keysOn = new Map();
	// an express only needs a lane of its own where it runs past stops: where it calls
	// wherever its colour does, it shares the local's lane
	const express = (key) => /\*$/.test(key);
	for (const r of routes) {
		const key = keyOfLabel.get(r.label);
		for (const id of r.covers) {
			if (express(key) && !r.passed.has(id)) continue;
			if (!keysOn.has(id)) keysOn.set(id, new Set());
			keysOn.get(id).add(key);
		}
	}
	// ...and an express that rejoins its local for a stop or two and splits off again keeps
	// its own lane through (a lane never narrows for one station and widens again)
	for (const r of routes) {
		const key = keyOfLabel.get(r.label);
		if (!express(key)) continue;
		const seq = [...r.covers];
		const has = (id) => keysOn.has(id) && keysOn.get(id).has(key);
		for (let i = 1; i < seq.length - 1; i++) {
			if (has(seq[i]) || !has(seq[i - 1])) continue;
			let j = i; while (j < seq.length && !has(seq[j])) j++;
			if (j < seq.length && j - i <= 2) for (let k = i; k < j; k++) { if (!keysOn.has(seq[k])) keysOn.set(seq[k], new Set()); keysOn.get(seq[k]).add(key); }
			i = j;
		}
	}
	// ...and a segment only the express covers there still needs its local's lane id
	for (const r of routes) {
		const key = keyOfLabel.get(r.label);
		if (!express(key)) continue;
		const base = key.replace(/\*+$/, "");
		for (const id of r.covers) if (!r.passed.has(id) && !keysOn.has(id)) keysOn.set(id, new Set([base]));
	}
	const split = new Set();
	for (const [id, keys] of keysOn) if (keys.size > 1) { const sg = segById.get(id); if (sg) split.add(sg.hex); }
	const ids = new Map();
	for (const sg of all) {
		if (!split.has(sg.hex)) continue;
		const keys = [...(keysOn.get(sg.id) || [])].sort((x, y) => compareServiceLabels(bulletText(x), bulletText(y)));
		if (keys.length) ids.set(sg.id, keys.map((k) => sg.hex + "#" + k));
	}
	// peak: an express running one way only (fewer than half its legs also run back)
	const dotted = new Set();
	const byKey = new Map();
	for (const r of routes) { const k = keyOfLabel.get(r.label); if (!/\*$/.test(k)) continue; if (!byKey.has(r.hex + "#" + k)) byKey.set(r.hex + "#" + k, []); byKey.get(r.hex + "#" + k).push(...r.dirLegs); }
	for (const [id, legsL] of byKey) {
		const set = new Set(legsL);
		let back = 0;
		for (const l of set) { const [a, b] = l.split(">"); if (set.has(b + ">" + a)) back++; }
		if (back < set.size * 0.5) dotted.add(id);
	}
	// does service `key` run on through stop part `pid` (calls there, not its terminus)?
	const through = (key, pid) => routes.some((r) => keyOfLabel.get(r.label) === key && r.stops.has(pid) && r.ends.indexOf(pid) < 0);
	return { ids, dotted, keyOfLabel, split, through };
}

/**
 * A service's own lane never just stops at a station it runs through: past the stop it
 * merges into its line's lane there (the express into its local), at 45 degrees, after
 * holding straight for a stub (Thomas: "it should merge with the line after the station").
 */
function drawMerges(g) {
	if (!api.services || !api.services.through) return;
	const w = ribbonWidth(), gap = Math.max(0.6, w * 0.16), unit = w + gap;
	const strips = [];
	for (const rb of state.ribbons) {
		if (rb.secondary || !rb.mtaGeo) continue;
		if (!rb.subLanes) { if (rb.mtaLane) { const line = ribbonScreenPath(rb, unit); if (line.length >= 2) strips.push({ rb, key: rb.mtaLane, dotted: !!(api.services.dotted && api.services.dotted.has(rb.hex + "#" + rb.mtaLane)), line }); } continue; }
		const keep = rb.slots;
		for (const q of rb.subLanes) { rb.slots = q.slots; const line = ribbonScreenPath(rb, unit); if (line.length >= 2) strips.push({ rb, key: q.key, dotted: !!q.dotted, line }); }
		rb.slots = keep;
	}
	// every strip end at a stop: where it is, and the way into the strip from there
	const at = new Map();
	for (const st of strips) for (const end of [0, 1]) {
		const L = end ? st.line.slice().reverse() : st.line;
		const pid = end ? st.rb.partB : st.rb.partA;
		let k = 1; while (k < L.length - 1 && Math.hypot(L[k][0] - L[0][0], L[k][1] - L[0][1]) < unit * 0.5) k++;
		const dx = L[k][0] - L[0][0], dy = L[k][1] - L[0][1], l = Math.hypot(dx, dy) || 1;
		const k2 = pid + "|" + st.rb.hex;
		if (!at.has(k2)) at.set(k2, []);
		at.get(k2).push({ st, pid, L, u: [dx / l, dy / l] });
	}
	const hold = unit * STOP_HOLD;
	const pointAt = (L, t) => {
		let acc = 0;
		for (let i = 1; i < L.length; i++) {
			const sl = Math.hypot(L[i][0] - L[i - 1][0], L[i][1] - L[i - 1][1]);
			if (acc + sl >= t) { const f = sl ? (t - acc) / sl : 0; return [L[i - 1][0] + (L[i][0] - L[i - 1][0]) * f, L[i - 1][1] + (L[i][1] - L[i - 1][1]) * f, i]; }
			acc += sl;
		}
		return null;
	};
	// a polyline's corners rounded (quadratic, radius about a lane)
	const soften = (P, r) => {
		const out = [P[0]];
		for (let i = 1; i < P.length - 1; i++) {
			const a = P[i - 1], b = P[i], c = P[i + 1];
			const la = Math.hypot(b[0] - a[0], b[1] - a[1]), lc = Math.hypot(c[0] - b[0], c[1] - b[1]);
			const d = Math.min(r, la * 0.5, lc * 0.5);
			if (d < 1e-6) { out.push(b); continue; }
			const p0 = [b[0] + (a[0] - b[0]) / la * d, b[1] + (a[1] - b[1]) / la * d], p1 = [b[0] + (c[0] - b[0]) / lc * d, b[1] + (c[1] - b[1]) / lc * d];
			for (let k = 0; k <= 8; k++) { const t = k / 8, m = 1 - t; out.push([m * m * p0[0] + 2 * m * t * b[0] + t * t * p1[0], m * m * p0[1] + 2 * m * t * b[1] + t * t * p1[1]]); }
		}
		out.push(P[P.length - 1]);
		return out;
	};
	const drawn = new Set();
	for (const list of at.values()) {
		for (const e of list) {
			const key = e.st.key;
			if (drawn.has(e.pid + "|" + e.st.rb.hex + "|" + key)) continue;
			if (!key || list.some((f) => f !== e && f.st.key === key)) continue;          // the lane runs on
			if (!api.services.through(key, e.pid)) continue;                                // the service ends here
			// the strips that run straight on from here, and the lane to merge into
			const on = list.filter((f) => f.st.rb !== e.st.rb && f.u[0] * e.u[0] + f.u[1] * e.u[1] < -0.9);
			if (!on.length) continue;
			const base = key.replace(/\*+$/, "");
			const T = on.find((f) => f.st.key === base) || on.slice().sort((a, b) => Math.hypot(a.L[0][0] - e.L[0][0], a.L[0][1] - e.L[0][1]) - Math.hypot(b.L[0][0] - e.L[0][0], b.L[0][1] - e.L[0][1]))[0];
			const d = [-e.u[0], -e.u[1]], n = [-d[1], d[0]];
			const P0 = e.L[0];
			const lat = Math.abs((P0[0] - T.L[0][0]) * n[0] + (P0[1] - T.L[0][1]) * n[1]);
			if (lat < 0.5) continue;
			const P1 = [P0[0] + d[0] * hold, P0[1] + d[1] * hold];
			const Q = pointAt(T.L, hold + lat * 1.6);
			if (!Q) continue;
			const pts = [P0, P1, [Q[0], Q[1]]];
			const Q2 = pointAt(T.L, hold + lat * 1.6 + unit * 1.2);
			if (Q2) pts.push([Q2[0], Q2[1]]);
			drawn.add(e.pid + "|" + e.st.rb.hex + "|" + key);
			const line = soften(pts, unit * 2);
			if (g.ai) g.ai.to(["Lines", aiLineName(e.st.rb.hex)], aiPartName(e.pid) + " (" + bulletText(key) + " merge)", { swatch: true });
			g.strokeStyle = e.st.rb.hex; g.lineWidth = w; g.lineCap = "butt"; g.lineJoin = "round"; g.setLineDash([]);
			if (e.st.dotted) hatchPath(g, line, w, e.st.rb.hex);
			else strokePath(g, line);
		}
	}
}

function Schematic_resample(pts, n) {
	if (root.Schematic && root.Schematic.resample) return root.Schematic.resample(pts, n);
	return resamplePolyline(pts, n);
}

/**
 * Density equalising, one axis at a time (x' blends x with the smoothed share of
 * stations west of it, and the same for z): crowded columns and rows widen, empty ones
 * narrow, the extent stays put, order along each axis is kept and a level line stays
 * level. `alpha` 0 = true scale, 1 = full equalisation.
 */
function densityMap(pts, alpha) {
	let minx = Infinity, maxx = -Infinity, minz = Infinity, maxz = -Infinity;
	for (const p of pts) { minx = Math.min(minx, p[0]); maxx = Math.max(maxx, p[0]); minz = Math.min(minz, p[1]); maxz = Math.max(maxz, p[1]); }
	const k = pts.length ? Math.max(0.15, Math.max(maxx - minx, maxz - minz) / 6700) : 1;
	const id = (x, z) => [x, z];
	id.k = k;
	if (!(alpha > 0) || pts.length < 3) return id;
	const band = 260 * k;
	const axis = (vals, lo, hi) => {
		if (!(hi - lo > 1)) return (v) => v;
		const sig = (t) => 1 / (1 + Math.exp(-t));
		const N = 512, pad = (hi - lo) * 0.25, a0 = lo - pad, a1 = hi + pad, tab = new Float64Array(N + 1);
		for (let i = 0; i <= N; i++) { const v = a0 + (a1 - a0) * i / N; let a = 0; for (const u of vals) a += sig((v - u) / band); tab[i] = a; }
		const S = (v) => {
			const f = (v - a0) / (a1 - a0) * N;
			if (f <= 0) return tab[0] + (tab[1] - tab[0]) * f;
			if (f >= N) return tab[N] + (tab[N] - tab[N - 1]) * (f - N);
			const i = Math.floor(f);
			return tab[i] + (tab[i + 1] - tab[i]) * (f - i);
		};
		const s0 = S(lo), s1 = S(hi);
		if (!(s1 - s0 > 1e-9)) return (v) => v;
		return (v) => lo + (hi - lo) * ((1 - alpha) * (v - lo) / (hi - lo) + alpha * (S(v) - s0) / (s1 - s0));
	};
	const fx = axis(pts.map((p) => p[0]), minx, maxx), fz = axis(pts.map((p) => p[1]), minz, maxz);
	const D = (x, z) => [fx(x), fz(z)];
	D.k = k;
	return D;
}

/** Gaussian-weighted node displacements, fading to none far from every node. */
function makeSmoothWarp(ctrl, sigma) {
	const CELL = sigma, grid = new Map(), R = 3;
	for (const c of ctrl) {
		const k = Math.floor(c[0] / CELL) + "," + Math.floor(c[1] / CELL);
		if (!grid.has(k)) grid.set(k, []);
		grid.get(k).push(c);
	}
	const s2 = 2 * sigma * sigma, bg = Math.exp(-(2.5 * 2.5) / 2);
	return function warp(x, z) {
		const gx = Math.floor(x / CELL), gz = Math.floor(z / CELL);
		let sw = 0, sx = 0, sz = 0;
		for (let dx = -R; dx <= R; dx++) for (let dz = -R; dz <= R; dz++) {
			const list = grid.get((gx + dx) + "," + (gz + dz));
			if (!list) continue;
			for (const c of list) {
				const w = Math.exp(-((c[0] - x) * (c[0] - x) + (c[1] - z) * (c[1] - z)) / s2);
				sw += w; sx += w * c[2]; sz += w * c[3];
			}
		}
		return sw > 0 ? [x + sx / (sw + bg), z + sz / (sw + bg)] : [x, z];
	};
}

function makeWarp(ctrl, radius) {
	const CELL = radius, grid = new Map();
	for (const c of ctrl) {
		const k = Math.floor(c[0] / CELL) + "," + Math.floor(c[1] / CELL);
		if (!grid.has(k)) grid.set(k, []);
		grid.get(k).push(c);
	}
	return function warp(x, z) {
		const gx = Math.floor(x / CELL), gz = Math.floor(z / CELL);
		let sw = 0, sx = 0, sz = 0;
		for (let dx = -2; dx <= 2; dx++) for (let dz = -2; dz <= 2; dz++) {
			const list = grid.get((gx + dx) + "," + (gz + dz));
			if (!list) continue;
			for (const c of list) {
				const dd = (c[0] - x) * (c[0] - x) + (c[1] - z) * (c[1] - z);
				const w = 1 / Math.pow(dd + 400, 1.5) * Math.max(0, 1 - Math.sqrt(dd) / (radius * 2));
				sw += w; sx += w * c[2]; sz += w * c[3];
			}
		}
		return sw > 0 ? [x + sx / sw, z + sz / sw] : [x, z];
	};
}

/* ============================================================================
 * stops
 * ========================================================================== */

/** Per part, per colour: the service labels that CALL there, each {label, part:bool}. */
function callingServices() {
	// which drawn segments touch each part
	const segsAt = new Map();
	for (const seg of state.segByPair.values()) {
		for (const p of [seg.partA, seg.partB]) {
			if (!segsAt.has(p)) segsAt.set(p, new Set());
			segsAt.get(p).add(seg.id);
		}
	}
	const routes = [];
	for (const rt of visibleRoutes()) {
		const label = routeServiceLabel(rt) || (lineLabels(rt.hex)[0] || "");
		const stops = new Set(), covers = new Set();
		const plats = rt.platforms || [];
		for (const pid of plats) { const p = partOfPlatform(pid); if (p) stops.add(p); }
		for (let i = 0; i < plats.length - 1; i++) {
			const lg = state.legs.get(rt.id + "|" + i);
			if (!lg) continue;
			const a = partOfPlatform(lg.from), b = partOfPlatform(lg.to);
			if (!a || !b || a === b) continue;
			const seg = state.segByPair.get(rt.hex + "|" + pairKeyOf(a, b));
			if (!seg) continue;
			if (seg.suppressed && seg.coveredBy && seg.coveredBy.length) for (const id of seg.coveredBy) covers.add(id);
			else covers.add(seg.id);
		}
		routes.push({ rt, label, stops, covers });
	}
	const out = new Map();                    // part -> Map(hex -> [{label, partTime}])
	const parts = new Set();
	for (const r of routes) for (const p of r.stops) parts.add(p);
	for (const p of parts) {
		const incident = segsAt.get(p) || new Set();
		const byHex = new Map();
		for (const r of routes) {
			const calls = r.stops.has(p);
			let through = false;
			if (!calls) for (const id of r.covers) if (incident.has(id)) { through = true; break; }
			if (!calls && !through) continue;
			if (!byHex.has(r.rt.hex)) byHex.set(r.rt.hex, new Map());
			const m = byHex.get(r.rt.hex);
			// one bullet per service lane: L and L* stay apart (a peak express has its own), 2 and 2* share one
			const key = api.services ? (api.services.keyOfLabel.get(r.label) || r.label) : bulletText(r.label);
			if (!m.has(key)) m.set(key, { label: r.label, calls: 0, skips: 0 });
			const e = m.get(key);
			if (calls) e.calls++; else e.skips++;
		}
		const res = new Map();
		for (const [hex, m] of byHex) {
			const list = [...m.values()].filter((e) => e.calls > 0)
				.sort((a, b) => compareServiceLabels(bulletText(a.label), bulletText(b.label)))
				.map((e) => ({ label: e.label, partTime: e.skips > 0 }));
			if (list.length) res.set(hex, list);
		}
		out.set(p, res);
	}
	return out;
}

// a stop bullet is a circle exactly as wide as the line it sits on
function stopRadius() { return ribbonWidth() * 0.5; }
// the line tags keep the lane-pitch size
function tagRadius() { const w = ribbonWidth(); return (w + Math.max(0.6, w * 0.16)) * 0.5; }


/** Where each colour's strip meets each part, in screen px: part -> [{hex, x, y, tx, ty, mode}]. */
function stripEnds() {
	const w = ribbonWidth(), gap = Math.max(0.6, w * 0.16), unit = w + gap;
	const acc = new Map();
	const strips = [];
	for (const rb of state.ribbons) {
		if (!rb.subLanes) { strips.push({ rb, key: rb.mtaLane || "", line: ribbonScreenPath(rb, unit) }); continue; }
		const keep = rb.slots;
		for (const q of rb.subLanes) { rb.slots = q.slots; strips.push({ rb, key: q.key, dotted: q.dotted, line: ribbonScreenPath(rb, unit) }); }
		rb.slots = keep;
	}
	for (const { rb, key: lane, line, dotted } of strips) {
		if (line.length < 2) continue;
		// the direction a strip leaves its stop: the straight centreline's first leg (the
		// lane path tilts where it slides across at the stop), snapped to 45 degrees
		const C = rb.octi && rb.octi.length >= 2 ? rb.octi.map((p) => worldToScreen(p[0], p[1])) : null;
		const ends = [[rb.partA, line[0], C ? [line[0][0] + C[1][0] - C[0][0], line[0][1] + C[1][1] - C[0][1]] : line[Math.min(1, line.length - 1)]],
			[rb.partB, line[line.length - 1], C ? [line[line.length - 1][0] + C[C.length - 2][0] - C[C.length - 1][0], line[line.length - 1][1] + C[C.length - 2][1] - C[C.length - 1][1]] : line[Math.max(0, line.length - 2)]]];
		for (const [pid, p, q] of ends) {
			const k = pid + "|" + rb.hex + "|" + lane;
			let e = acc.get(k);
			if (!e) { e = { pid, hex: rb.hex, lane, x: 0, y: 0, n: 0, tx: 0, ty: 0, mode: rb.mode, secondary: rb.secondary, dotted: !!dotted }; acc.set(k, e); }
			let tx = q[0] - p[0], ty = q[1] - p[1];
			const l = Math.hypot(tx, ty) || 1;
			tx /= l; ty /= l;
			if (e.n && tx * e.tx + ty * e.ty < 0) { tx = -tx; ty = -ty; }
			e.x += p[0]; e.y += p[1]; e.tx += tx; e.ty += ty; e.n++;
		}
	}
	const out = new Map();
	for (const e of acc.values()) {
		const k8 = Math.round(Math.atan2(e.ty, e.tx) / (Math.PI / 4)) * (Math.PI / 4);
		const r = { hex: e.hex, lane: e.lane, x: e.x / e.n, y: e.y / e.n, tx: Math.cos(k8), ty: Math.sin(k8), mode: e.mode, secondary: e.secondary, peak: e.dotted };
		if (!out.has(e.pid)) out.set(e.pid, []);
		out.get(e.pid).push(r);
	}
	return out;
}

/** One stop bullet: black with a white letter, or (part-time) white with a black ring. */
function stopBullet(g, x, y, R, label, partTime, name, diamond) {
	const text = bulletText(label).slice(0, 3);
	if (g.ai) g.ai.group(["Stations"], name + " – " + text);
	g.beginPath();
	if (diamond) {
		// a peak-direction express stop: the MTA's black diamond
		const D = R * 1.22;
		g.moveTo(x, y - D); g.lineTo(x + D, y); g.lineTo(x, y + D); g.lineTo(x - D, y); g.closePath();
		g.fillStyle = PALETTE.glyphStroke; g.fill();
		partTime = false;
	} else g.arc(x, y, R, 0, Math.PI * 2);
	if (diamond) {
	} else if (partTime) {
		g.fillStyle = "#ffffff"; g.fill();
		g.strokeStyle = PALETTE.glyphStroke; g.lineWidth = R * 0.2;
		g.beginPath(); g.arc(x, y, R * 0.9, 0, Math.PI * 2); g.stroke();
	} else {
		g.fillStyle = PALETTE.glyphStroke; g.fill();
	}
	g.fillStyle = partTime ? PALETTE.glyphStroke : "#ffffff";
	g.font = "700 " + (R * (text.length > 2 ? 0.78 : text.length > 1 ? 1.0 : 1.32)).toFixed(2) + "px " + FONT;
	g.textAlign = "center";
	g.textBaseline = "middle";
	g.fillText(text, x, y + R * 0.06);
	g.textBaseline = "alphabetic";
	g.textAlign = "left";
	if (g.ai) g.ai.end();
}

/**
 * Every stop of the sheet: bullets on the strips, transfer bars, and each glyph's
 * drawR / centre moved so the label placer keeps clear of the whole row.
 */
function drawStops(g) {
	const R = stopRadius();
	// a stop served only by lines left off the sheet (the trams) goes with them, name and all
	state.glyphs = state.glyphs.filter((gl) => (gl.colors || []).length > 0);
	const kept = new Set(state.glyphs.map((gl) => gl.partId));
	state.streetLinks = (state.streetLinks || []).filter((w) => kept.has(w.partA) && kept.has(w.partB));
	state.walks = (state.walks || []).filter((w) => kept.has(w.partA) && kept.has(w.partB));
	const calls = callingServices();
	drawMerges(g);
	const ends = stripEnds();
	const placedAt = new Map();               // partId -> [{x, y}]
	const bars = [];
	const items = [];
	for (const gl of state.glyphs) {
		const strips = ends.get(gl.partId) || [];
		const svc = calls.get(gl.partId) || new Map();
		const name = aiGlyphName(gl);
		const pts = [];
		for (const st of strips) {
			let list = svc.get(st.hex);
			// a colour drawn as one strip per service: each strip shows only its own service
			if (list && st.lane && api.services) list = list.filter((it) => (api.services.keyOfLabel.get(it.label) || it.label) === st.lane);
			if (!list || !list.length) continue;       // runs past: no bullet
			// several services on one strip (C and E on one colour) sit along it
			const n = list.length, step = R * 2.05;
			list.forEach((it, i) => {
				const off = (i - (n - 1) / 2) * step;
				pts.push({ x: st.x + st.tx * off, y: st.y + st.ty * off, label: it.label, partTime: it.partTime, hex: st.hex, nx: -st.ty, ny: st.tx, plain: !!st.secondary, diamond: !!st.peak, sid: gl.partId + "|" + st.hex + "|" + (st.lane || ""), name });
			});
		}
		if (!pts.length) {
			// a stop with no drawn strip end (a part off the lines): a plain bullet at the dot
			const [x, y] = worldToScreen(gl.x, gl.z);
			const hex = (gl.colors || [])[0];
			const lab = hex ? (lineLabels(hex)[0] || "") : "";
			pts.push({ x, y, label: lab, partTime: false, hex, nx: 1, ny: 0 });
		}
		placedAt.set(gl.partId, pts);
		items.push({ gl, pts, name });
	}
	// a station's bullets, row by row: the bullets across one bundle (parallel strips side
	// by side) are a ROW; the biggest row stays on its lines and every other row slides
	// along its own strip, as one piece, to the nearest spot clear of the rows placed
	const byStation = new Map();
	for (const it of items) {
		const k = it.gl.stationId;
		if (!byStation.has(k)) byStation.set(k, []);
		for (const p of it.pts) byStation.get(k).push(p);
	}
	const CLEAR = R * 2.1;
	for (const list of byStation.values()) {
		// strips -> rows
		const strips = new Map();
		for (const p of list) { const k = p.sid || ("~" + strips.size); if (!strips.has(k)) strips.set(k, []); strips.get(k).push(p); }
		const rows = [];
		for (const ps of strips.values()) {
			const T = [ps[0].ny, -ps[0].nx];
			const cx = ps.reduce((a, p) => a + p.x, 0) / ps.length, cy = ps.reduce((a, p) => a + p.y, 0) / ps.length;
			let row = rows.find((r) => Math.abs(r.T[0] * T[0] + r.T[1] * T[1]) > 0.9 && Math.abs((cx - r.cx) * r.T[0] + (cy - r.cy) * r.T[1]) < R * 3);
			if (!row) { row = { T, cx, cy, pts: [] }; rows.push(row); }
			row.pts.push(...ps);
		}
		// a row is straight across its bundle: every bullet on the row's line (services
		// sharing one strip then sit side by side, spread below)
		for (const row of rows) {
			const n = row.pts.length;
			row.cx = row.pts.reduce((a, p) => a + p.x, 0) / n;
			row.cy = row.pts.reduce((a, p) => a + p.y, 0) / n;
			for (const p of row.pts) {
				const a = (p.x - row.cx) * row.T[0] + (p.y - row.cy) * row.T[1];
				p.x -= row.T[0] * a; p.y -= row.T[1] * a;
			}
		}
		rows.sort((x, y) => y.pts.length - x.pts.length);
		const placed = [];
		for (const row of rows) {
			// inside the row: two lanes meeting half way at the stop can sit too close;
			// spread them across it
			const N = [-row.T[1], row.T[0]];
			const across = row.pts.slice().sort((p, q) => ((p.x * N[0] + p.y * N[1]) - (q.x * N[0] + q.y * N[1])) || compareServiceLabels(bulletText(p.label || ""), bulletText(q.label || "")));
			for (let i = 1; i < across.length; i++) {
				const A = across[i - 1], B = across[i];
				const da = (B.x - A.x) * N[0] + (B.y - A.y) * N[1];
				const dl = Math.abs((B.x - A.x) * row.T[0] + (B.y - A.y) * row.T[1]);
				if (dl >= CLEAR) continue;
				const need = Math.sqrt(Math.max(0, CLEAR * CLEAR - dl * dl)) - da;
				if (need > 0) for (let j = i; j < across.length; j++) { across[j].x += N[0] * need; across[j].y += N[1] * need; }
			}
			if (across.length > 1) {
				// re-centre the row on where it was
				const sh = ((across[0].x + across[across.length - 1].x) / 2 - row.cx) * N[0] + ((across[0].y + across[across.length - 1].y) / 2 - row.cy) * N[1];
				for (const p of across) { p.x -= N[0] * sh; p.y -= N[1] * sh; }
			}
			// two rows on crossing strips: the first slides along its strip to where this row's
			// strip crosses it (a short way only), so the two line up straight in one capsule
			if (row === rows[1]) {
				const A = rows[0], cr = A.T[0] * row.T[1] - A.T[1] * row.T[0];
				if (Math.abs(cr) > 0.3) {
					const ax = A.pts.reduce((a, p) => a + p.x, 0) / A.pts.length, ay = A.pts.reduce((a, p) => a + p.y, 0) / A.pts.length;
					const bx = row.pts.reduce((a, p) => a + p.x, 0) / row.pts.length, by = row.pts.reduce((a, p) => a + p.y, 0) / row.pts.length;
					const sA = ((bx - ax) * row.T[1] - (by - ay) * row.T[0]) / cr;
					if (Math.abs(sA) > 0.01 && Math.abs(sA) <= R * 2.5) for (const q of A.pts) { q.x += A.T[0] * sA; q.y += A.T[1] * sA; }
				}
			}
			const clearAt = (sft) => row.pts.every((p) => placed.every((q) => Math.hypot(p.x + row.T[0] * sft - q.x, p.y + row.T[1] * sft - q.y) >= CLEAR - 0.01));
			let shift = 0;
			for (let k = 0; k <= 48; k++) {
				const cand = k === 0 ? [0] : [k * R * 0.25, -k * R * 0.25];
				const hit = cand.find(clearAt);
				if (hit !== undefined) { shift = hit; break; }
			}
			for (const p of row.pts) { p.x += row.T[0] * shift; p.y += row.T[1] * shift; placed.push(p); }
		}
	}
	// one transfer per station: every bullet of it joined to its nearest neighbour, a
	// spanning tree, drawn as capsules (rows side by side read as one capsule, a row moved
	// along its strip hangs off the others by a short neck). Far apart: no capsule
	for (const list of byStation.values()) {
		if (list.length < 2) continue;
		const inTree = [list[0]], rest = list.slice(1);
		while (rest.length) {
			let best = null;
			for (const a of inTree) for (let k = 0; k < rest.length; k++) {
				const b = rest[k], d = Math.hypot(a.x - b.x, a.y - b.y);
				if (!best || d < best.d) best = { a, b, d, k };
			}
			rest.splice(best.k, 1);
			inTree.push(best.b);
			if (best.d > R * 6 || best.d < R * 0.3) continue;
			bars.push({ pts: [best.a, best.b], name: (best.a.name || best.b.name || "Transfer") });
		}
	}
	// transfer bars between the parts of one station (state.walks): nearest bullets
	for (const w of state.walks || []) {
		const A = placedAt.get(w.partA), B = placedAt.get(w.partB);
		if (!A || !B) continue;
		let best = null;
		for (const a of A) for (const b of B) { const d = Math.hypot(a.x - b.x, a.y - b.y); if (!best || d < best.d) best = { a, b, d }; }
		if (best && best.d > R * 0.5) bars.push({ pts: [best.a, best.b], name: aiPartName(w.partA) + " – " + aiPartName(w.partB) });
	}
	g.lineCap = "round";
	g.lineJoin = "round";
	// a transfer is a white capsule with a black rim round its bullets (the MTA map's way):
	// every rim first, then every white fill, so capsules that touch read as one
	const pad = R * 0.28, rim = R * 0.24;
	for (const pass of [0, 1]) {
		for (const b of bars) {
			if (g.ai) g.ai.to(["Interchange bars"], b.name);
			g.strokeStyle = pass ? "#ffffff" : PALETTE.glyphStroke;
			g.lineWidth = 2 * (R + pad) + (pass ? 0 : 2 * rim);
			g.beginPath();
			g.moveTo(b.pts[0].x, b.pts[0].y);
			for (let i = 1; i < b.pts.length; i++) g.lineTo(b.pts[i].x, b.pts[i].y);
			g.stroke();
		}
	}
	for (const it of items) {
		for (const p of it.pts) {
			if (p.plain) {
				// a ferry or cable car stop: a small plain black dot with a white ring
				if (g.ai) g.ai.to(["Stations"], it.name);
				g.beginPath(); g.arc(p.x, p.y, R * 0.62, 0, Math.PI * 2);
				g.fillStyle = PALETTE.glyphStroke; g.strokeStyle = "#ffffff"; g.lineWidth = R * 0.28;
				g.stroke(); g.fill();
			} else stopBullet(g, p.x, p.y, R, p.label || "", p.partTime, it.name, p.diamond);
		}
	}
	// the label placer measures from the glyph centre with drawR: move each glyph to the
	// middle of its bullets (the main part: of the whole station's) and cover them all,
	// so the name sits right beside the stop
	for (const it of items) {
		const pts = it.gl.main ? (byStation.get(it.gl.stationId) || it.pts) : it.pts;
		let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
		for (const p of pts) { x0 = Math.min(x0, p.x); y0 = Math.min(y0, p.y); x1 = Math.max(x1, p.x); y1 = Math.max(y1, p.y); }
		const cx = (x0 + x1) / 2, cy = (y0 + y1) / 2;
		const [wx, wz] = screenToWorld(cx, cy);
		it.gl.x = wx; it.gl.z = wz;
		let r = R;
		for (const p of pts) r = Math.max(r, Math.hypot(p.x - cx, p.y - cy) + R);
		it.gl.drawR = r + R * 0.3;
	}
	api.stopsAt = placedAt;
}

/** A route's name as the map's line tags show it: "Line 1", "Canarsie", "Liz", "Baker Link". */
function tagName(rt) {
	let n = firstLang(String(rt.name || "")).split("||")[0].trim();
	n = n.replace(/([a-z])([A-Z])/g, "$1 $2");
	if (!/^line\s+\S+$/i.test(n)) n = n.replace(/\s+line$/i, "");
	return n;
}

/**
 * The line tags: a rounded tag in the line's colour with its name in white ("Line 1",
 * "Canarsie"), out beyond each end of the line and again along long runs, in free space
 * beside the strip (Thomas's 2026 sheet; the MTA map's line names).
 */
function drawEnds(g, W, H, busy) {
	const w = ribbonWidth(), gap = Math.max(0.6, w * 0.16), unit = w + gap;
	const R = tagRadius();
	const Hp = R * 2.5, fs = R * 1.5, padX = R * 0.95;
	const hit = (a, b) => a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1];
	const own = [];
	const free = (box) => {
		if (box[0] < 6 || box[1] < 6 || box[2] > W - 6 || box[3] > H - 6) return false;
		for (const p of busy.placed) if (hit(box, p)) return false;
		for (const p of busy.dots) if (hit(box, p)) return false;
		for (const p of own) if (hit(box, p)) return false;
		return busy.lineHits(box) === 0;
	};
	g.font = "700 " + fs.toFixed(2) + "px " + FONT;
	const tagW = (name) => g.measureText(name).width + padX * 2;
	const lum = (hex) => { const v = parseInt(hex.slice(1), 16); return (0.299 * (v >> 16) + 0.587 * ((v >> 8) & 255) + 0.114 * (v & 255)) / 255; };
	const drawTag = (cx, cy, tw, name, hex, owner) => {
		if (g.ai) g.ai.group(["Line tags"], owner);
		g.beginPath();
		const x0 = cx - tw / 2, y0 = cy - Hp / 2, r = Hp / 2;
		g.moveTo(x0 + r, y0); g.lineTo(x0 + tw - r, y0);
		g.arc(x0 + tw - r, cy, r, -Math.PI / 2, Math.PI / 2);
		g.lineTo(x0 + r, y0 + Hp);
		g.arc(x0 + r, cy, r, Math.PI / 2, Math.PI * 1.5);
		g.closePath();
		g.fillStyle = hex; g.fill();
		g.fillStyle = lum(hex) > 0.8 ? PALETTE.glyphStroke : "#ffffff";
		g.textAlign = "center"; g.textBaseline = "middle";
		g.fillText(name, cx, cy + fs * 0.04);
		g.textAlign = "left"; g.textBaseline = "alphabetic";
		if (g.ai) g.ai.end();
	};
	// each tag name, its colour, and the parts where one of its routes ends
	const tags = new Map();                   // name -> {hex, ends:Set(part), weight}
	for (const rt of visibleRoutes()) {
		if (rt.hidden || (rt.mode && rt.mode !== "train") || !rt.platforms || rt.platforms.length < 2) continue;
		const name = tagName(rt);
		if (!name) continue;
		if (!tags.has(name)) tags.set(name, { name, hex: rt.hex, ends: new Set(), weight: 0 });
		const t = tags.get(name);
		t.weight += rt.platforms.length;
		for (const pid of [rt.platforms[0], rt.platforms[rt.platforms.length - 1]]) { const p = partOfPlatform(pid); if (p) t.ends.add(p); }
	}
	const strips = stripEnds();
	const placedBy = new Map();               // name -> [[x, y]]
	const put = (t, cx, cy, tw, owner) => {
		const box = [cx - tw / 2 - 2, cy - Hp / 2 - 2, cx + tw / 2 + 2, cy + Hp / 2 + 2];
		own.push(box);
		drawTag(cx, cy, tw, t.name, t.hex, owner);
		if (!placedBy.has(t.name)) placedBy.set(t.name, []);
		placedBy.get(t.name).push([cx, cy]);
	};
	const order = [...tags.values()].sort((a, b) => b.weight - a.weight);
	// 1. out beyond the ends of the line (only where the colour really ends: one strip)
	for (const t of order) {
		const tw = tagW(t.name);
		for (const part of t.ends) {
			const gl = state.glyphs.find((x) => x.partId === part);
			if (!gl) continue;
			let deg = 0;
			for (const rb of state.ribbons) if (rb.hex === t.hex && (rb.partA === part || rb.partB === part)) deg++;
			if (deg !== 1) continue;
			const st = (strips.get(part) || []).find((e) => e.hex === t.hex);
			if (!st) continue;
			const pts = (api.stopsAt && api.stopsAt.get(part)) || [];
			let gx = st.x, gy = st.y;
			for (const p of pts) if (p.hex === t.hex) { gx = p.x; gy = p.y; }
			const base = Math.atan2(-st.ty, -st.tx);
			let best = null;
			for (let ring = 0; ring < 5 && !best; ring++) {
				for (const k of [0, 1, -1, 2, -2]) {
					const ang = base + k * Math.PI / 4;
					const dx = Math.cos(ang), dy = Math.sin(ang);
					const d = R * 1.6 + ring * R * 1.2 + Math.abs(dx) * tw / 2 + Math.abs(dy) * Hp / 2;
					const cx = gx + dx * d, cy = gy + dy * d;
					const box = [cx - tw / 2 - 2, cy - Hp / 2 - 2, cx + tw / 2 + 2, cy + Hp / 2 + 2];
					if (free(box)) { best = { cx, cy }; break; }
				}
			}
			if (best) put(t, best.cx, best.cy, tw, t.name + " – " + aiGlyphName(gl));
		}
	}
	// 2. along the line, beside the strip, wherever the last tag of that name is far off
	const SPACING = Math.min(W, H) * 0.24;
	for (const t of order) {
		const tw = tagW(t.name);
		for (const rb of state.ribbons) {
			if (rb.hex !== t.hex || rb.secondary) continue;
			const line = ribbonScreenPath(rb, unit);
			const cum = cumOf(line);
			const L = cum[cum.length - 1];
			if (L < tw * 1.5) continue;
			for (let s0 = L * 0.5, tries = 0; tries < Math.max(1, Math.floor(L / SPACING) * 2 + 1); tries++) {
				// middle first, then out from it
				const k = Math.ceil(tries / 2) * (tries % 2 ? 1 : -1);
				const sAt = s0 + k * SPACING * 0.5;
				if (sAt < tw || sAt > L - tw) continue;
				let i = 1;
				while (i < cum.length - 1 && cum[i] < sAt) i++;
				const a = line[i - 1], b = line[i];
				const f = (sAt - cum[i - 1]) / Math.max(1e-6, cum[i] - cum[i - 1]);
				const px = a[0] + (b[0] - a[0]) * f, py = a[1] + (b[1] - a[1]) * f;
				const near = (placedBy.get(t.name) || []).some(([x, y]) => Math.hypot(x - px, y - py) < SPACING);
				if (near) continue;
				let tx = b[0] - a[0], ty = b[1] - a[1];
				const tl = Math.hypot(tx, ty) || 1; tx /= tl; ty /= tl;
				const nx = -ty, ny = tx;
				// beside the strip: step out from the line until the tag is clear of every lane
				let done = false;
				for (let step = 0; step < 8 && !done; step++) {
					for (const sg of [1, -1]) {
						const d = R * (1.2 + step * 0.6) + Math.abs(nx) * tw / 2 + Math.abs(ny) * Hp / 2;
						const cx = px + nx * d * sg, cy = py + ny * d * sg;
						const box = [cx - tw / 2 - 2, cy - Hp / 2 - 2, cx + tw / 2 + 2, cy + Hp / 2 + 2];
						if (free(box)) { put(t, cx, cy, tw, t.name); done = true; break; }
					}
				}
				if (done) continue;
			}
		}
	}
	busy.placed.push(...own);
}

/** Bus routes kept in the network as trains ("Route 19"): off the subway map. */
const BUS_NAME = /\bbus\b|^route\s*\d/i;
/** Trams by name, whatever map.js's light-rail guess says (a two-stop monorail can pass as a metro). */
const TRAM_NAME = /monorail|light\s*rail|tram|streetcar|cable\s*car/i;

/** While the export runs only the metro is drawn: trams (light rail, streetcars, monorail),
 *  buses, ferries and cable cars are left off the sheet (Thomas: metro first, the rest later). */
let stash = null;
function begin() {
	stash = { showHidden: state.prefs.showHidden, hidden: [] };
	state.prefs.showHidden = false;
	for (const rt of state.routes.values()) {
		if (rt.hidden) continue;
		const nm = firstLang(String(rt.name || "")).trim();
		if (!(rt.mode && rt.mode !== "train") && !routeIsSecondary(rt) && !BUS_NAME.test(nm) && !TRAM_NAME.test(nm) && rt.routeType !== "bus") continue;
		rt.hidden = true;
		stash.hidden.push(rt);
	}
}
function end() {
	if (!stash) return;
	for (const rt of stash.hidden) rt.hidden = false;
	state.prefs.showHidden = stash.showHidden;
	stash = null;
}
/**
 * A lane of an MTA segment, in screen px: each straight leg of the octilinear centreline
 * pushed out by the lane's slot (rb.slots.spec, from lanes()), the legs joined where
 * their offset lines meet — so a lane that changes at a bend just turns there — and every
 * bend rounded on one centre for the whole bundle (the radius grows with the lanes turning
 * there; each lane's own radius is that less its offset, so the gaps stay even).
 */
function lanePath(rb, unit) {
	const spec = rb.slots && rb.slots.spec, geo = rb.mtaGeo;
	if (!spec || !geo || !rb.octi || rb.octi.length !== geo.K + 1) return null;
	const C = rb.octi.map((p) => worldToScreen(p[0], p[1]));
	const sign = rb.offSign || 1, X = geo.legX, K = geo.K;
	const eps = 1e-4;
	const dOf = (x) => spec.fn(x) * unit * sign;
	// each leg: its points, offset along the leg's left normal
	const legs = [];
	for (let k = 0; k < K; k++) {
		const P = C[k], Q = C[k + 1];
		const lx = Q[0] - P[0], ly = Q[1] - P[1], ll = Math.hypot(lx, ly);
		if (ll < 1e-6) continue;
		const ux = lx / ll, uy = ly / ll, nx = -uy, ny = ux;
		const x0 = X[k], x1 = X[k + 1], span = Math.max(1e-9, x1 - x0);
		const xs = [x0 + eps];
		for (const b of spec.breaks.slice().sort((a, b) => a - b)) if (b > x0 + eps && b < x1 - eps) { xs.push(b - eps, b + eps); }
		xs.push(x1 - eps);
		const pts = [];
		for (const x of xs) {
			const f = Math.min(1, Math.max(0, (x - x0) / span)), d = dOf(x);
			const p = [P[0] + lx * f + nx * d, P[1] + ly * f + ny * d];
			const q = pts[pts.length - 1];
			if (!q || Math.hypot(p[0] - q[0], p[1] - q[1]) > 0.05) pts.push(p);
		}
		if (pts.length === 1) pts.push([pts[0][0] + ux * 0.01, pts[0][1] + uy * 0.01]);
		legs.push({ k, pts, ux, uy, ll, d0: dOf(x0 + eps), d1: dOf(x1 - eps) });
	}
	if (!legs.length) return null;
	// a leg shorter than the lanes' offsets would run backwards once pushed out (a hook at
	// the corner): the legs either side of it meet directly instead
	const hit = (p, ux, uy, q, vx, vy) => {
		const den = ux * vy - uy * vx;
		if (Math.abs(den) < 1e-9) return null;
		const t = ((q[0] - p[0]) * vy - (q[1] - p[1]) * vx) / den;
		return [p[0] + ux * t, p[1] + uy * t];
	};
	for (let pass = 0; pass < 6; pass++) {
		let cut = false;
		for (let j = 1; j + 1 < legs.length; j++) {
			const A = legs[j - 1], B = legs[j], N = legs[j + 1];
			if (B.pts.length > 2) continue;
			if (Math.abs(A.ux * N.uy - A.uy * N.ux) < 1e-3) continue;   // a Z: keep its step
			const q1 = hit(A.pts[A.pts.length - 1], A.ux, A.uy, B.pts[0], B.ux, B.uy);
			const q2 = hit(B.pts[B.pts.length - 1], B.ux, B.uy, N.pts[0], N.ux, N.uy);
			if (!q1 || !q2) continue;
			if ((q2[0] - q1[0]) * B.ux + (q2[1] - q1[1]) * B.uy > unit * 0.6) continue;
			legs.splice(j, 1); cut = true; break;
		}
		if (!cut) break;
	}
	const out = legs[0].pts.slice();
	for (let j = 1; j < legs.length; j++) {
		const A = legs[j - 1], B = legs[j];
		const cross = A.ux * B.uy - A.uy * B.ux, dot = A.ux * B.ux + A.uy * B.uy;
		if (Math.abs(cross) < 1e-3 && dot > 0) { for (const p of B.pts) out.push(p); continue; }
		// the corner: where the two offset lines meet
		const a = out[out.length - 1], b = B.pts[0];
		const den = A.ux * B.uy - A.uy * B.ux;
		const t = ((b[0] - a[0]) * B.uy - (b[1] - a[1]) * B.ux) / den;
		const Qc = [a[0] + A.ux * t, a[1] + A.uy * t];
		// the fillet: one centre for the bundle
		const theta = Math.acos(Math.max(-1, Math.min(1, dot)));
		const side = cross >= 0 ? 1 : -1;
		const row = geo.rowAt[B.k] || 1;
		const legIn = A.ll * (j === 1 ? 0.9 : 0.48), legOut = B.ll * (j === legs.length - 1 ? 0.9 : 0.48);
		const tan = Math.tan(theta / 2);
		const rc = Math.min(unit * ((row - 1) / 2 + 1.7), Math.min(legIn, legOut) / tan);
		const dc = (A.d1 + B.d0) / 2;
		let r = rc - side * dc;
		// room: back to the last point of A not in the corner, on to B's next point
		const prevA = out.length >= 2 ? out[out.length - 2] : null;
		const roomIn = Math.hypot(Qc[0] - (prevA ? prevA[0] : a[0]), Qc[1] - (prevA ? prevA[1] : a[1])) * (prevA && out.length === 2 && j === 1 ? 0.95 : 0.5) + 0;
		const nextB = B.pts.length >= 2 ? B.pts[1] : B.pts[0];
		const roomOut = Math.hypot(nextB[0] - Qc[0], nextB[1] - Qc[1]) * 0.5;
		let tl = Math.max(0, r) * tan;
		tl = Math.min(tl, roomIn, roomOut);
		out.pop();
		if (tl < 0.3 || theta < 0.1) { out.push(Qc); for (let i = 1; i < B.pts.length; i++) out.push(B.pts[i]); continue; }
		const rr = tl / tan;
		const sx = Qc[0] - A.ux * tl, sy = Qc[1] - A.uy * tl;
		const cx = sx - A.uy * rr * side, cy = sy + A.ux * rr * side;
		const a0 = Math.atan2(sy - cy, sx - cx);
		const steps = Math.max(2, Math.ceil(theta / 0.14));
		for (let i = 0; i <= steps; i++) {
			const ang = a0 + side * theta * i / steps;
			out.push([cx + Math.cos(ang) * rr, cy + Math.sin(ang) * rr]);
		}
		const ex = Qc[0] + B.ux * tl, ey = Qc[1] + B.uy * tl;
		for (let i = 1; i < B.pts.length; i++) {
			const p = B.pts[i];
			// points of B inside the fillet are dropped
			if ((p[0] - ex) * B.ux + (p[1] - ey) * B.uy > 0.01) out.push(p);
		}
		if (B.pts.length === 1 || (B.pts[B.pts.length - 1][0] - ex) * B.ux + (B.pts[B.pts.length - 1][1] - ey) * B.uy <= 0.01) out.push(B.pts[B.pts.length - 1]);
	}
	return out;
}
api.lanePath = lanePath;

/** Draw a ribbon that carries several services: one strip per service, a peak one dotted. */
function strokeLanes(g, rb, unit, w) {
	const keep = rb.slots;
	for (const q of rb.subLanes) {
		rb.slots = q.slots;
		const line = ribbonScreenPath(rb, unit);
		rb.slots = keep;
		if (line.length < 2) continue;
		if (g.ai) g.ai.to(["Lines", aiLineName(rb.hex)], aiPartName(rb.partA) + " – " + aiPartName(rb.partB) + " (" + bulletText(q.key) + ")", { swatch: true });
		if (q.dotted) { hatchPath(g, line, w, rb.hex); continue; }
		strokePath(g, line);
	}
	g.setLineDash([]);
}

/**
 * A peak-direction express, the MTA way: the line's width in white, crossed by
 * colour stripes at 45 degrees to the line (one compound path, stripes cut square
 * at both ends of the strip).
 */
function hatchPath(g, line, w, hex) {
	const keepStyle = g.strokeStyle, keepCap = g.lineCap;
	g.setLineDash([]);
	g.strokeStyle = "#ffffff";
	g.lineCap = "butt";
	strokePath(g, line);
	g.lineCap = keepCap;
	const cum = [0];
	for (let i = 1; i < line.length; i++) cum.push(cum[i - 1] + Math.hypot(line[i][0] - line[i - 1][0], line[i][1] - line[i - 1][1]));
	const L = cum[cum.length - 1];
	if (L <= 0) { g.strokeStyle = keepStyle; return; }
	let k = 0;
	// position and unit tangent at arc length t (clamped to the strip)
	const at = (t) => {
		t = Math.max(0, Math.min(L, t));
		while (k > 0 && cum[k] > t) k--;
		while (k < cum.length - 2 && cum[k + 1] < t) k++;
		const a = line[k], b = line[k + 1], l = (cum[k + 1] - cum[k]) || 1, f = (t - cum[k]) / l;
		return [a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f, (b[0] - a[0]) / l, (b[1] - a[1]) / l];
	};
	const h = w / 2, period = w * 0.42, thick = period * 0.5;
	g.beginPath();
	// a stripe crosses the strip from (s - h) on one edge to (s + h) on the other
	for (let s = -h; s < L + h; s += period) {
		// the stripe in (arc length, side) terms, cut square at the strip's two ends
		let poly = [[s - h, -1], [s + h, 1], [s + h + thick, 1], [s - h + thick, -1]];
		for (const [lim, sg] of [[0, 1], [L, -1]]) {
			const out = [];
			for (let i = 0; i < poly.length; i++) {
				const P = poly[i], Q = poly[(i + 1) % poly.length];
				const pin = (P[0] - lim) * sg >= 0, qin = (Q[0] - lim) * sg >= 0;
				if (pin) out.push(P);
				if (pin !== qin) { const f = (lim - P[0]) / (Q[0] - P[0]); out.push([lim, P[1] + (Q[1] - P[1]) * f]); }
			}
			poly = out;
			if (poly.length < 3) break;
		}
		if (poly.length < 3) continue;
		poly.forEach(([t, side], i) => {
			const p = at(t), x = p[0] - p[3] * side * h, y = p[1] + p[2] * side * h;
			if (i) g.lineTo(x, y); else g.moveTo(x, y);
		});
		g.closePath();
	}
	g.fillStyle = hex;
	g.fill();
	g.strokeStyle = keepStyle;
}
api.strokeLanes = strokeLanes;
api.begin = begin;
api.end = end;
api.layout = layout;
api.lanes = lanes;
api.drawStops = drawStops;
api.drawEnds = drawEnds;
root.MtaMap = api;
})(typeof window !== "undefined" ? window : globalThis);
