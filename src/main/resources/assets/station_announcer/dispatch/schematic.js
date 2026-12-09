/*
 * schematic.js — the Hertz-style schematic LAYOUT for Map+ (printed looks + the
 * "Schematic layout" setting). Pure maths, no DOM, no canvas: map.js hands it station
 * parts and drawn segments in world blocks and gets back moved stations, one smooth
 * curve per corridor, and a warp for everything else on the sheet.
 *
 * WHAT A HAND-DRAWN HERTZ MAP DOES (Thomas's Baker Metro sheet is the reference):
 *   - a line is ONE flowing stroke: long straight runs, big round bends, and it goes
 *     straight THROUGH its stations; a staircase of real track becomes a diagonal;
 *   - stations move a little (geography is "simplified to show service clarity"), never
 *     a lot, and keep their order and their side of every other line;
 *   - lines that share a corridor run as one bundle and turn together;
 *   - the main lines carry the drawing; light rail, monorail, cable cars and ferries are
 *     thin background lines that simply follow the land they sit on.
 *
 * HOW (section numbers below):
 *   1. CORRIDOR GRAPH. Nodes = station parts. A main segment that runs past a part it
 *      does not serve (within PASS_TOL) is split there, so lines that share track share
 *      the edge. Edges between the same two nodes merge (one averaged centreline, the
 *      set of colours on it).
 *   2. SHAPE NODES. Each edge's centreline is simplified (Douglas-Peucker) and the
 *      surviving corners become free nodes, so a line that really bows round a lake
 *      still bows — but those nodes are held only loosely.
 *   3. ENERGY. Positions minimise
 *        anchor   stay near the real place (free for the first few blocks)
 *        smooth   every line passage a-b-c turns as little as possible (unit vectors)
 *        octi     edge chords lean to 0/45/90/135 degrees (soft: Hertz is not strict)
 *        spacing  no edge shorter than a station spacing
 *        repel    stations of different complexes keep apart; nodes keep off edges
 *      by plain gradient descent with a capped step (numerical gradients over each
 *      node's own terms; the graph is a few hundred nodes).
 *   4. CURVES. Per node end of an edge the tangent is the mean through-direction of the
 *      lines using that end; every edge is one cubic (Hermite) between its two nodes, so
 *      every colour on the edge follows the SAME curve and the bundle stays parallel.
 *   5. WARP. Node displacements interpolated (inverse distance, local) move everything
 *      that is not a main line: secondary lines, places, labels' anchors, terrain.
 */
(function (root) {
"use strict";

const PASS_TOL = 9;            // blocks: a part this close to a segment lies on it
const EXPRESS_STRAY = 110;     // blocks: an express this close to another line's local chain runs beside it
const EDGE_SAMPLES = 24;       // resample for averaging
const CURVE_STEPS = 18;        // samples per drawn edge cubic

function dist(a, b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }
function len(pts) { let s = 0; for (let i = 1; i < pts.length; i++) s += dist(pts[i - 1], pts[i]); return s; }

function resample(pts, n) {
	const cum = [0];
	for (let i = 1; i < pts.length; i++) cum.push(cum[i - 1] + dist(pts[i - 1], pts[i]));
	const L = cum[cum.length - 1];
	if (L < 1e-9) return Array.from({ length: n }, () => pts[0].slice());
	const out = [];
	let j = 1;
	for (let k = 0; k < n; k++) {
		const t = L * k / (n - 1);
		while (j < pts.length - 1 && cum[j] < t) j++;
		const s = cum[j] - cum[j - 1] || 1;
		const f = Math.min(1, Math.max(0, (t - cum[j - 1]) / s));
		out.push([pts[j - 1][0] + (pts[j][0] - pts[j - 1][0]) * f, pts[j - 1][1] + (pts[j][1] - pts[j - 1][1]) * f]);
	}
	return out;
}

/** Nearest point on a polyline: {d, s (arc length), i (segment index)}. */
function nearest(p, pts, cum) {
	let best = { d: Infinity, s: 0, i: 0 };
	for (let i = 1; i < pts.length; i++) {
		const a = pts[i - 1], b = pts[i];
		const vx = b[0] - a[0], vz = b[1] - a[1];
		const l2 = vx * vx + vz * vz;
		let t = l2 > 1e-9 ? ((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2 : 0;
		t = Math.max(0, Math.min(1, t));
		const x = a[0] + vx * t, z = a[1] + vz * t;
		const d = Math.hypot(p[0] - x, p[1] - z);
		if (d < best.d) best = { d, s: cum[i - 1] + Math.sqrt(l2) * t, i };
	}
	return best;
}

function cumOf(pts) {
	const cum = [0];
	for (let i = 1; i < pts.length; i++) cum.push(cum[i - 1] + dist(pts[i - 1], pts[i]));
	return cum;
}

/** The piece of `pts` between arc lengths s0 < s1, endpoints interpolated. */
function slice(pts, cum, s0, s1) {
	const at = (s) => {
		let i = 1;
		while (i < pts.length - 1 && cum[i] < s) i++;
		const l = cum[i] - cum[i - 1] || 1;
		const f = Math.max(0, Math.min(1, (s - cum[i - 1]) / l));
		return { i, p: [pts[i - 1][0] + (pts[i][0] - pts[i - 1][0]) * f, pts[i - 1][1] + (pts[i][1] - pts[i - 1][1]) * f] };
	};
	const A = at(s0), B = at(s1);
	const out = [A.p];
	for (let i = A.i; i < B.i; i++) out.push(pts[i].slice());
	out.push(B.p);
	return out;
}

function douglasPeucker(pts, tol) {
	const keep = new Uint8Array(pts.length);
	keep[0] = keep[pts.length - 1] = 1;
	const stack = [[0, pts.length - 1]];
	while (stack.length) {
		const [i0, i1] = stack.pop();
		const a = pts[i0], b = pts[i1];
		const vx = b[0] - a[0], vz = b[1] - a[1];
		const l = Math.hypot(vx, vz) || 1;
		let worst = -1, wd = 0;
		for (let i = i0 + 1; i < i1; i++) {
			const d = Math.abs((pts[i][0] - a[0]) * vz - (pts[i][1] - a[1]) * vx) / l;
			if (d > wd) { wd = d; worst = i; }
		}
		if (worst > 0 && wd > tol) { keep[worst] = 1; stack.push([i0, worst], [worst, i1]); }
	}
	const out = [];
	for (let i = 0; i < pts.length; i++) if (keep[i]) out.push(i);
	return out;
}

/* ============================================================================
 * 1-2. corridor graph + shape nodes
 * ========================================================================== */

function buildGraph(parts, segs, opt) {
	const nodes = new Map();           // id -> {id, p0:[x,z], p:[x,z], station, shape:false}
	for (const pt of parts) nodes.set(pt.id, { id: pt.id, p0: [pt.x, pt.z], p: [pt.x, pt.z], station: pt.station, shape: false });
	const main = segs.filter((s) => s.main && nodes.has(s.a) && nodes.has(s.b) && s.pts && s.pts.length >= 2);
	const servedParts = new Set();
	const stops = new Map();           // hex -> parts the line stops at (not runs through)
	for (const s of main) {
		servedParts.add(s.a); servedParts.add(s.b);
		if (!stops.has(s.hex)) stops.set(s.hex, new Set());
		stops.get(s.hex).add(s.a); stops.get(s.hex).add(s.b);
	}

	/* an EXPRESS on its own track beside another line's local stops (the 3 from Idlewild to
	   Canarsie, 25-100 blocks off the C/E through Russet Slopes and Carrot Field): run it
	   through those stops' corridor, so it is printed BESIDE the local as on the PDF, not as a
	   second corridor squeezed on top of it. Needs a chain of other main segments joining the
	   same two parts, every part of it near the express, the express never further than
	   EXPRESS_STRAY from it, and not much of a detour. */
	const byPart = new Map();
	for (const o of main) for (const q of [o.a, o.b]) {
		if (!byPart.has(q)) byPart.set(q, []);
		byPart.get(q).push(o);
	}
	function expressBeside(s, pts, cum, L) {
		if (L < 80) return [];
		const stray = Math.max(EXPRESS_STRAY, L * 0.15);
		const near = new Map();
		const isNear = (pid) => {
			if (!near.has(pid)) near.set(pid, nearest(nodes.get(pid).p0, pts, cum));
			return near.get(pid).d <= stray;
		};
		// Dijkstra over the other segments that stay by the express; the chain may start and
		// end at ANOTHER part of the express's end stations (the 3 uses Idlewild's and
		// Canarsie's lower levels, the C/E the other platforms)
		const stA = nodes.get(s.a).station, stB = nodes.get(s.b).station;
		const ends = (st, own) => [...servedParts].filter((q) => q === own
			|| st && nodes.get(q).station === st && dist(nodes.get(q).p0, nodes.get(own).p0) <= stray);
		const starts = ends(stA, s.a), goals = new Set(ends(stB, s.b));
		const best = new Map(starts.map((q) => [q, 0])), prev = new Map(), open = starts.slice(), done = new Set();
		let goal = null;
		while (open.length) {
			open.sort((x, y) => best.get(x) - best.get(y));
			const u = open.shift();
			if (done.has(u)) continue;
			done.add(u);
			if (goals.has(u)) { goal = u; break; }
			for (const o of byPart.get(u) || []) {
				if (o === s || o.hex === s.hex) continue;
				const v = o.a === u ? o.b : o.a;
				if (done.has(v) || !isNear(v) && !goals.has(v)) continue;
				const dv = best.get(u) + len(o.pts);
				if (dv > L * 1.35) continue;
				if (!best.has(v) || dv < best.get(v)) { best.set(v, dv); prev.set(v, { u, o }); open.push(v); }
			}
		}
		if (goal === null) return [];
		const via = [], segsOf = [];
		for (let v = goal; prev.has(v); v = prev.get(v).u) { segsOf.push(prev.get(v).o); if (prev.has(prev.get(v).u)) via.push(prev.get(v).u); }
		if (!via.length || via.some((q) => q === s.a || q === s.b)) return [];
		// the express must stay by that chain all along, not only at its stops
		for (let i = 0; i < pts.length; i += 2) {
			let d = Infinity;
			for (const o of segsOf) { d = Math.min(d, nearest(pts[i], o.pts, cumOf(o.pts)).d); if (d <= stray) break; }
			if (d > stray) return [];
		}
		const out = via.map((pid) => ({ pid, s: near.get(pid).s })).sort((x, y) => x.s - y.s);
		// in order along the express, well clear of its ends
		via.reverse();
		for (let k = 0; k < out.length; k++) if (out[k].pid !== via[k] || out[k].s < 20 || out[k].s > L - 20) return [];
		// the chain ends at another part of the express's last station: run through that part
		// too, so the two share the corridor right up to the station (else they part just short
		// of it and cross — the 3 and the C/E at Canarsie); same for the first station
		const sideEnd = (q, last) => {
			if (q === s.a || q === s.b) return null;
			const n = nearest(nodes.get(q).p0, pts, cum);
			return n.s > 6 && n.s < L - 6 && (last ? n.s > out[out.length - 1].s + 6 : n.s < out[0].s - 6) ? { pid: q, s: n.s } : null;
		};
		const first = starts.length > 1 ? (() => { let v = goal; while (prev.has(v)) v = prev.get(v).u; return v; })() : s.a;
		const head = sideEnd(first, false), tail = sideEnd(goal, true);
		return [...(head ? [head] : []), ...out, ...(tail ? [tail] : [])];
	}

	/* pass-through splitting: seg -> [{node, pts}] pieces in order */
	const pieces = new Map();
	for (const s of main) {
		let pts = s.pts.map((p) => p.slice());
		const A = nodes.get(s.a).p0, B = nodes.get(s.b).p0;
		if (dist(pts[0], A) + dist(pts[pts.length - 1], B) > dist(pts[0], B) + dist(pts[pts.length - 1], A)) pts.reverse();
		pts[0] = A.slice(); pts[pts.length - 1] = B.slice();
		const cum = cumOf(pts), L = cum[cum.length - 1];
		const hits = [];
		for (const pid of servedParts) {
			if (pid === s.a || pid === s.b) continue;
			const n = nodes.get(pid);
			const sibA = n.station === nodes.get(s.a).station, sibB = n.station === nodes.get(s.b).station;
			const bb = n.p0;
			const near = nearest(bb, pts, cum);
			// another part of the station this segment starts or ends at: passed through only
			// when it sits right on the line well clear of the end (Route 19's upper-level stub
			// at Kalamazoo lies on BakerLink's track 40 blocks before BakerLink's own platform;
			// left out, 19 got its own corridor and crossed A/D to reach it)
			if (sibA || sibB) {
				const clear = sibA ? near.s : L - near.s;
				if (sibA && sibB || near.d > PASS_TOL * 0.5 || clear < 25) continue;
			}
			if (near.d <= PASS_TOL && near.s > Math.min(20, L * 0.1) && near.s < L - Math.min(20, L * 0.1)) hits.push({ pid, s: near.s });
		}
		if (!hits.length) hits.push(...expressBeside(s, pts, cum, L));
		hits.sort((x, y) => x.s - y.s);
		const chain = [{ pid: s.a, s: 0 }];
		for (const h of hits) if (h.s - chain[chain.length - 1].s > 6) chain.push(h);
		chain.push({ pid: s.b, s: L });
		const out = [];
		for (let k = 0; k + 1 < chain.length; k++) {
			const piece = slice(pts, cum, chain[k].s, chain[k + 1].s);
			piece[0] = nodes.get(chain[k].pid).p0.slice();
			piece[piece.length - 1] = nodes.get(chain[k + 1].pid).p0.slice();
			out.push({ from: chain[k].pid, to: chain[k + 1].pid, pts: piece, hex: s.hex });
		}
		pieces.set(s.id, out);
	}

	/* merge pieces into corridor edges */
	const edges = new Map();           // key -> {key, a, b, polys:[], lines:Set}
	const keyOf = (a, b) => (a < b ? a + ">" + b : b + ">" + a);
	for (const s of main) {
		for (const pc of pieces.get(s.id)) {
			if (pc.from === pc.to) continue;
			const key = keyOf(pc.from, pc.to);
			let e = edges.get(key);
			if (!e) { e = { key, a: pc.from < pc.to ? pc.from : pc.to, b: pc.from < pc.to ? pc.to : pc.from, polys: [], lines: new Set(), w: 0 }; edges.set(key, e); }
			const poly = pc.from === e.a ? pc.pts : pc.pts.slice().reverse();
			e.polys.push(resample(poly, EDGE_SAMPLES));
			e.lines.add(s.hex);
		}
	}
	for (const e of edges.values()) {
		const n = e.polys.length;
		e.pts = e.polys[0].map((_, i) => {
			let x = 0, z = 0;
			for (const p of e.polys) { x += p[i][0]; z += p[i][1]; }
			return [x / n, z / n];
		});
		e.pts[0] = nodes.get(e.a).p0.slice();
		e.pts[e.pts.length - 1] = nodes.get(e.b).p0.slice();
		e.w = e.lines.size;
		delete e.polys;
	}

	/* shape nodes: corners of the simplified centreline -> sub-edges. A corridor with no
	   corner but some length gets one free BEND node in the middle, so the line can turn
	   between two stations instead of at them. */
	const sub = [];                     // {a, b, lines, corridor}
	let shapeId = 0;
	for (const e of edges.values()) {
		const L = len(e.pts);
		const dense = resample(e.pts, Math.max(8, Math.min(64, Math.round(L / 6))));
		const tol = Math.max(opt.shapeTolMin, Math.min(opt.shapeTolMax, L * opt.shapeTolFrac));
		let idx = douglasPeucker(dense, tol);
		if (idx.length - 2 > opt.maxShape) idx = douglasPeucker(dense, tol * 2);
		if (idx.length - 2 > opt.maxShape) idx = [0, ...idx.slice(1, -1).slice(0, opt.maxShape), dense.length - 1];
		if (idx.length === 2 && L > opt.bendMinLen) idx = [0, dense.length >> 1, dense.length - 1];
		const chain = [e.a];
		for (let k = 1; k + 1 < idx.length; k++) {
			const id = "~" + (shapeId++);
			const p = dense[idx[k]];
			nodes.set(id, { id, p0: p.slice(), p: p.slice(), station: null, shape: true });
			chain.push(id);
		}
		chain.push(e.b);
		e.chain = chain;
		for (let k = 0; k + 1 < chain.length; k++) sub.push({ a: chain[k], b: chain[k + 1], lines: e.lines, corridor: e });
	}
	return { nodes, edges, sub, pieces, stops };
}

/* ============================================================================
 * 3. energy
 * ========================================================================== */

function passagesOf(graph) {
	// per node, per colour: the incident sub-edges carrying that colour
	const inc = new Map();
	for (const n of graph.nodes.keys()) inc.set(n, []);
	for (const e of graph.sub) { inc.get(e.a).push(e); inc.get(e.b).push(e); }
	const passages = [];               // {n, e1, e2, w}
	for (const [nid, list] of inc) {
		const byLine = new Map();
		for (const e of list) for (const h of e.lines) {
			if (!byLine.has(h)) byLine.set(h, []);
			byLine.get(h).push(e);
		}
		const pairW = new Map();
		for (const [h, es] of byLine) {
			if (es.length < 2) continue;
			// pair the edges that continue most straight through the node (real geometry)
			const dirs = es.map((e) => {
				const o = e.a === nid ? graph.nodes.get(e.b).p0 : graph.nodes.get(e.a).p0;
				const p = graph.nodes.get(nid).p0;
				const l = dist(o, p) || 1;
				return [(o[0] - p[0]) / l, (o[1] - p[1]) / l];
			});
			for (let i = 0; i < es.length; i++) for (let j = i + 1; j < es.length; j++) {
				const dot = dirs[i][0] * dirs[j][0] + dirs[i][1] * dirs[j][1];
				if (es.length > 2 && dot > -0.3) continue;      // a branch pairs only with what it continues
				const k = i + "," + j;
				const key = [es[i], es[j]];
				const id = graph.sub.indexOf(es[i]) + ":" + graph.sub.indexOf(es[j]);
				const cur = pairW.get(id) || { e1: key[0], e2: key[1], w: 0 };
				cur.w += 1;
				pairW.set(id, cur);
				void k;
			}
		}
		for (const pw of pairW.values()) passages.push({ n: nid, e1: pw.e1, e2: pw.e2, w: pw.w });
	}
	return { inc, passages };
}

/* Parts of one station within `maxD` blocks whose lines must CROSS there (one part's line
   enters between the other's two arms, by the real track around the station): drawn as one
   circle the crossing lands under it, as at Idlewild on the PDF. Parts whose lines only run
   side by side stay apart (merged, Sherwood's 3 and 4 were forced across each other). */
function crossingSiblings(graph, maxD) {
	const parts = [...graph.nodes.values()].filter((n) => n.station);
	const byStation = new Map();
	for (const n of parts) { if (!byStation.has(n.station)) byStation.set(n.station, []); byStation.get(n.station).push(n); }
	const ok = new Set();
	for (const list of byStation.values()) {
		if (list.length < 2) continue;
		for (let i = 0; i < list.length; i++) for (let j = i + 1; j < list.length; j++) {
			const A = list[i], B = list[j];
			if (dist(A.p0, B.p0) >= maxD) continue;
			const c = [(A.p0[0] + B.p0[0]) / 2, (A.p0[1] + B.p0[1]) / 2];
			const armsOf = (n) => {
				const m = new Map();
				for (const pcs of graph.pieces.values()) for (const pc of pcs) {
					if (pc.from !== n.id && pc.to !== n.id) continue;
					const pts = pc.from === n.id ? pc.pts : pc.pts.slice().reverse();
					const cum = cumOf(pts), L = cum[cum.length - 1];
					const sl = slice(pts, cum, 0, Math.min(80, L * 0.6)), q = sl[sl.length - 1];
					if (!m.has(pc.hex)) m.set(pc.hex, []);
					m.get(pc.hex).push(Math.atan2(q[1] - c[1], q[0] - c[0]));
				}
				return [...m.entries()].filter(([h, a]) => a.length >= 2);
			};
			const la = armsOf(A), lb = armsOf(B);
			const between = (x, a, b) => { const t = (v) => ((v - a) % (2 * Math.PI) + 2 * Math.PI) % (2 * Math.PI); return t(x) < t(b); };
			const apart = (x, y) => Math.abs(((x - y) % (2 * Math.PI) + 3 * Math.PI) % (2 * Math.PI) - Math.PI) > 0.45;
			// every pair of arms of each line (a line through a junction has three)
			const pairs = (a) => { const o = []; for (let p = 0; p < a.length; p++) for (let q = p + 1; q < a.length; q++) o.push([a[p], a[q]]); return o; };
			let cross = false;
			for (const [ha, aa] of la) for (const [hb, bb] of lb) {
				if (ha === hb) continue;
				for (const [a0, a1] of pairs(aa)) for (const [b0, b1] of pairs(bb)) {
					// lines running alongside (the 3 and 4 at Sherwood) are not a crossing,
					// whatever a few degrees of noise say
					if (![b0, b1].every((b) => apart(b, a0) && apart(b, a1))) continue;
					if (between(b0, a0, a1) !== between(b1, a0, a1)) cross = true;
				}
			}
			if (cross) { ok.add(A.id + "|" + B.id); ok.add(B.id + "|" + A.id); }
		}
	}
	return ok;
}

function optimise(graph, opt) {
	const nodes = [...graph.nodes.values()];
	const index = new Map(nodes.map((n, i) => [n.id, i]));
	const P = new Float64Array(nodes.length * 2);
	const P0 = new Float64Array(nodes.length * 2);
	nodes.forEach((n, i) => { P[2 * i] = P0[2 * i] = n.p0[0]; P[2 * i + 1] = P0[2 * i + 1] = n.p0[1]; });
	const { inc, passages } = passagesOf(graph);
	const E = graph.sub.map((e) => ({ a: index.get(e.a), b: index.get(e.b), w: e.lines.size, L0: dist(graph.nodes.get(e.a).p0, graph.nodes.get(e.b).p0) }));
	const subIdx = new Map(graph.sub.map((e, i) => [e, i]));
	const pas = passages.map((p) => {
		const e1 = graph.sub[subIdx.get(p.e1)], e2 = graph.sub[subIdx.get(p.e2)];
		const n = index.get(p.n);
		const o1 = index.get(e1.a === p.n ? e1.b : e1.a), o2 = index.get(e2.a === p.n ? e2.b : e2.a);
		return { n, o1, o2, w: p.w };
	});
	const isStation = nodes.map((n) => !n.shape);
	const stationOf = nodes.map((n) => n.station);
	const mergeOK = opt.mergeClose ? crossingSiblings(graph, opt.mergeClose) : new Set();

	// terms touching each node
	const nodeEdges = nodes.map(() => []), nodePas = nodes.map(() => []);
	E.forEach((e, k) => { nodeEdges[e.a].push(k); nodeEdges[e.b].push(k); });
	pas.forEach((p, k) => { nodePas[p.n].push(k); nodePas[p.o1].push(k); nodePas[p.o2].push(k); });
	// ANGULAR RESOLUTION: two corridors leaving one node must splay, or they read as one
	// line drifting off another
	// (a station's parts count as one node here: a line leaving one platform level must
	// not drift off the trunk leaving the next)
	const angPairs = [];
	const groupOf = nodes.map((n, i) => (n.station != null ? "s" + n.station : "n" + i));
	const leaving = new Map();          // group -> [{n, o}]
	const seenPair = new Set();
	E.forEach((e) => {
		for (const [n, o] of [[e.a, e.b], [e.b, e.a]]) {
			if (groupOf[n] === groupOf[o]) continue;
			const key = n + ">" + o;
			if (seenPair.has(key)) continue;
			seenPair.add(key);
			if (!leaving.has(groupOf[n])) leaving.set(groupOf[n], []);
			leaving.get(groupOf[n]).push({ n, o });
		}
	});
	for (const list of leaving.values()) {
		for (let i = 0; i < list.length; i++) for (let j = i + 1; j < list.length; j++) {
			if (list[i].o === list[j].o) continue;
			angPairs.push({ n1: list[i].n, o1: list[i].o, n2: list[j].n, o2: list[j].o });
		}
	}
	const nodeAng = nodes.map(() => []);
	angPairs.forEach((p, k) => { for (const v of new Set([p.n1, p.n2, p.o1, p.o2])) nodeAng[v].push(k); });
	const adjacent = nodes.map(() => new Set());
	E.forEach((e) => { adjacent[e.a].add(e.b); adjacent[e.b].add(e.a); });

	const { wAnchor, freeR, wSmooth, wBend, wSharp, wOct, wLen, Lmin, wRep, Dmin, DminEdge, wShapeAnchor } = opt;

	function anchorE(i) {
		const dx = P[2 * i] - P0[2 * i], dz = P[2 * i + 1] - P0[2 * i + 1];
		const d = Math.hypot(dx, dz);
		const over = Math.max(0, d - freeR);
		return (isStation[i] ? wAnchor : wShapeAnchor) * (over * over + 0.02 * d * d);
	}
	function unit(i, j) {
		const dx = P[2 * j] - P[2 * i], dz = P[2 * j + 1] - P[2 * i + 1];
		const l = Math.hypot(dx, dz) || 1e-9;
		return [dx / l, dz / l, l];
	}
	function pasE(k) {
		const p = pas[k];
		const u1 = unit(p.o1, p.n), u2 = unit(p.n, p.o2);
		const c = Math.max(-1, Math.min(1, u1[0] * u2[0] + u1[1] * u2[1]));
		const th = Math.acos(c);
		// concave-ish (L1) in the turn: a line turns in FEW decisive bends, not a steady
		// drift; hard above 60 degrees; much dearer at a station than at a free bend
		const sharp = Math.max(0, th - Math.PI / 3);
		const w = (isStation[p.n] ? wSmooth : wBend) * p.w;
		return w * Math.sqrt(th * th + eps2) * 40 + wSharp * p.w * sharp * sharp * 400;
	}
	function angE(k) {
		const p = angPairs[k];
		const u1 = unit(p.n1, p.o1), u2 = unit(p.n2, p.o2);
		const a = Math.acos(Math.max(-1, Math.min(1, u1[0] * u2[0] + u1[1] * u2[1])));
		const lack = Math.max(0, opt.minAngle - a);
		return opt.wAngle * lack * lack * 400;
	}
	function edgeE(k) {
		const e = E[k];
		const u = unit(e.a, e.b);
		const th = Math.atan2(u[1], u[0]);
		const oct = (1 - Math.cos(8 * th)) / 2;               // 0 on multiples of 45
		const short = Math.max(0, Lmin - u[2]);
		let snap = 0;
		if (snapOn && e.snap != null) {
			const d = Math.sin(th - e.snap);
			snap = opt.wSnap * Math.sqrt(e.w) * Math.sqrt(d * d + 1e-5) * Math.min(u[2], 400);
		}
		return wOct * Math.sqrt(e.w) * oct * Math.min(u[2], 400) + wLen * short * short + snap;
	}
	// repulsion via grid
	let grid = null;
	const CELL = Math.max(Dmin, DminEdge) * 1.5;
	function rebuildGrid() {
		grid = new Map();
		for (let i = 0; i < nodes.length; i++) {
			const k = Math.floor(P[2 * i] / CELL) + "," + Math.floor(P[2 * i + 1] / CELL);
			if (!grid.has(k)) grid.set(k, []);
			grid.get(k).push(i);
		}
	}
	function repE(i) {
		const gx = Math.floor(P[2 * i] / CELL), gz = Math.floor(P[2 * i + 1] / CELL);
		let s = 0;
		for (let dx = -1; dx <= 1; dx++) for (let dz = -1; dz <= 1; dz++) {
			const list = grid.get((gx + dx) + "," + (gz + dz));
			if (!list) continue;
			for (const j of list) {
				if (j === i || adjacent[i].has(j)) continue;
				const same = stationOf[i] && stationOf[i] === stationOf[j];
				const d = Math.hypot(P[2 * i] - P[2 * j], P[2 * i + 1] - P[2 * j + 1]);
				// parts of ONE station sit close (joined by the interchange bar) but never on
				// top of each other: two hub circles must not overlap
				// ...except on a sheet that merges overlapping parts into ONE circle (the export):
				// platforms really this close are one station point there (Idlewild on the PDF)
				if (same && mergeOK.has(nodes[i].id + "|" + nodes[j].id)) {
					const d0 = dist(nodes[i].p0, nodes[j].p0);
					{
						// and drawn together: pulled back to their real spacing (straight runs
						// on either side would otherwise hold them a lane or more apart)
						if (d > d0) s += wRep * opt.mergePull * (d - d0) * (d - d0);
						continue;
					}
				}
				const lim = same ? opt.Dsame : isStation[i] && isStation[j] ? Dmin : Dmin * 0.5;
				if (d < lim) s += wRep * (lim - d) * (lim - d);
			}
		}
		return s;
	}
	// node vs non-incident edge (stations only — keeps lines off dots they do not serve)
	function nodeEdgeE(i) {
		if (!isStation[i]) return 0;
		let s = 0;
		const x = P[2 * i], z = P[2 * i + 1];
		for (const e of edgeNear(i)) {
			if (e.a === i || e.b === i) continue;
			if (stationOf[i] && (stationOf[e.a] === stationOf[i] || stationOf[e.b] === stationOf[i])) continue;
			const ax = P[2 * e.a], az = P[2 * e.a + 1], bx = P[2 * e.b], bz = P[2 * e.b + 1];
			const vx = bx - ax, vz = bz - az, l2 = vx * vx + vz * vz;
			let t = l2 > 1e-9 ? ((x - ax) * vx + (z - az) * vz) / l2 : 0;
			t = Math.max(0, Math.min(1, t));
			const d = Math.hypot(x - ax - vx * t, z - az - vz * t);
			if (d < DminEdge) s += wRep * (DminEdge - d) * (DminEdge - d);
		}
		return s;
	}
	let edgeBuckets = null;
	function rebuildEdgeBuckets() {
		edgeBuckets = new Map();
		E.forEach((e) => {
			const x0 = Math.min(P[2 * e.a], P[2 * e.b]) - DminEdge, x1 = Math.max(P[2 * e.a], P[2 * e.b]) + DminEdge;
			const z0 = Math.min(P[2 * e.a + 1], P[2 * e.b + 1]) - DminEdge, z1 = Math.max(P[2 * e.a + 1], P[2 * e.b + 1]) + DminEdge;
			for (let gx = Math.floor(x0 / CELL); gx <= Math.floor(x1 / CELL); gx++)
				for (let gz = Math.floor(z0 / CELL); gz <= Math.floor(z1 / CELL); gz++) {
					const k = gx + "," + gz;
					if (!edgeBuckets.has(k)) edgeBuckets.set(k, new Set());
					edgeBuckets.get(k).add(e);
				}
		});
	}
	function edgeNear(i) {
		const k = Math.floor(P[2 * i] / CELL) + "," + Math.floor(P[2 * i + 1] / CELL);
		return edgeBuckets.get(k) || [];
	}

	function localE(i) {
		let s = anchorE(i) + repE(i) + nodeEdgeE(i);
		for (const k of nodeEdges[i]) s += edgeE(k);
		for (const k of nodePas[i]) s += pasE(k);
		for (const k of nodeAng[i]) s += angE(k);
		// moving i also moves the edges it ends: other stations near those edges
		return s;
	}

	const iters = opt.iters;
	let eps2 = 0.04;
	let snapOn = false;
	const h = 0.25;
	const g = new Float64Array(nodes.length * 2);
	for (let it = 0; it < iters; it++) {
		if (it % 10 === 0) { rebuildGrid(); rebuildEdgeBuckets(); }
		// phase 2: a run that is NEARLY on an axis goes exactly onto it (a 4-degree lean
		// reads as a mistake); a genuinely odd angle stays free, as on a Hertz sheet
		if (it === Math.floor(iters * 0.65)) {
			snapOn = true;
			for (const e of E) {
				const u = unit(e.a, e.b);
				const th = Math.atan2(u[1], u[0]);
				const k = Math.round(th / (Math.PI / 4));
				e.snap = Math.abs(th - k * Math.PI / 4) <= opt.snapDeg * Math.PI / 180 && u[2] >= opt.snapMinLen ? k * Math.PI / 4 : null;
			}
		}
		if (opt.debug && it % 100 === 0) {
			let a = 0, pp = 0, ee = 0, r = 0;
			for (let i = 0; i < nodes.length; i++) { a += anchorE(i); r += repE(i) + nodeEdgeE(i); }
			for (let k = 0; k < pas.length; k++) pp += pasE(k);
			for (let k = 0; k < E.length; k++) ee += edgeE(k);
			opt.debug(it, { anchor: a.toFixed(0), turn: pp.toFixed(0), edge: ee.toFixed(0), rep: r.toFixed(0) });
		}
		const stepMax = opt.step * (1 - it / iters) + 0.05;
		// anneal the turn penalty from smooth (L2-like, moves whole runs) to sharp (L1:
		// few decisive bends) so runs straighten together before bends lock in
		const f = Math.min(1, it / (iters * 0.6));
		eps2 = Math.pow(0.25 * (1 - f) + 0.02 * f, 2);
		for (let i = 0; i < nodes.length; i++) {
			for (let c = 0; c < 2; c++) {
				const o = P[2 * i + c];
				P[2 * i + c] = o + h; const ep = localE(i);
				P[2 * i + c] = o - h; const em = localE(i);
				P[2 * i + c] = o;
				g[2 * i + c] = (ep - em) / (2 * h);
			}
		}
		// normalise: capped step along the gradient per node
		for (let i = 0; i < nodes.length; i++) {
			const gx = g[2 * i], gz = g[2 * i + 1];
			const gl = Math.hypot(gx, gz);
			if (gl < 1e-9) continue;
			const step = Math.min(stepMax, gl * opt.rate);
			P[2 * i] -= gx / gl * step;
			P[2 * i + 1] -= gz / gl * step;
		}
	}
	nodes.forEach((n, i) => { n.p = [P[2 * i], P[2 * i + 1]]; });
	return { inc, passages };
}

/* ============================================================================
 * 4. curves
 * ========================================================================== */

function buildCurves(graph, opt) {
	const N = graph.nodes;
	const inc = new Map();
	for (const e of graph.sub) {
		if (!inc.has(e.a)) inc.set(e.a, []);
		if (!inc.has(e.b)) inc.set(e.b, []);
		inc.get(e.a).push(e); inc.get(e.b).push(e);
	}
	const other = (e, nid) => (e.a === nid ? e.b : e.a);
	// per (node, sub-edge): the half fillet arc, ordered FROM the arc middle outward
	const half = new Map();
	const onLine = new Map();          // node id -> where the drawn line passes it
	/* JUNCTIONS (3+ pieces meet): a line that turns there used to turn on a hard angle
	   (the D at Independence, the L and the 4 at Mulberry Park). The station stays put —
	   other lines run straight through it — so ONE of the line's two pieces takes the
	   turn: the line leaves the node straight on from the other piece and a cubic eases it
	   onto its own. A piece another line runs straight on stays straight; when both are
	   free the one already curving the same way (else the longer) turns. jt: "node|sub index" -> {tau, alpha}. */
	const jt = new Map();
	const subIdx = new Map(graph.sub.map((e, i) => [e, i]));
	for (const [nid, es] of inc) {
		if (es.length < 3) continue;
		const P = N.get(nid).p;
		const away = (e) => { const Q = N.get(other(e, nid)).p, l = dist(P, Q); return l > 1e-6 ? [(Q[0] - P[0]) / l, (Q[1] - P[1]) / l] : null; };
		// the pairs of pieces each line runs through here
		const pairs = new Map();          // "i,j" -> [e1, e2]
		const partners = new Map();       // piece -> Set of partner pieces
		const hexes = new Set();
		for (const e of es) for (const h of e.lines) hexes.add(h);
		const locked = new Set();         // pieces of a line that meets itself here (Route 19's loop)
		for (const h of hexes) {
			const on = es.filter((e) => e.lines.has(h));
			if (on.length > 2) for (const e of on) locked.add(e);
			if (on.length !== 2) continue;
			const [e1, e2] = on;
			const k = Math.min(subIdx.get(e1), subIdx.get(e2)) + "," + Math.max(subIdx.get(e1), subIdx.get(e2));
			pairs.set(k, [e1, e2]);
			for (const [x, y] of [[e1, e2], [e2, e1]]) {
				if (!partners.has(x)) partners.set(x, new Set());
				partners.get(x).add(y);
			}
		}
		for (const [e1, e2] of pairs.values()) {
			const d1 = away(e1), d2 = away(e2);
			if (!d1 || !d2) continue;
			const u1 = [-d1[0], -d1[1]];                 // travel: in along e1 ...
			const th = Math.acos(Math.max(-1, Math.min(1, u1[0] * d2[0] + u1[1] * d2[1])));   // ... out along e2
			if (th < 0.06 || th > 2.4) continue;
			const free1 = partners.get(e1).size === 1 && !locked.has(e1), free2 = partners.get(e2).size === 1 && !locked.has(e2);
			// a piece may take the turn only if easing it does not run it along another piece
			// leaving this node (the L at LavaLand would set off up the 2's track and cross it)
			const clearOf = (e, tau) => es.every((o) => {
				if (o === e) return true;
				const d = away(o);
				return !d || d[0] * tau[0] + d[1] * tau[1] < Math.cos(0.9);
			});
			const tau2 = u1, tau1 = [-d2[0], -d2[1]];
			const ok2 = free2 && clearOf(e2, tau2), ok1 = free1 && clearOf(e1, tau1);
			// which one: the piece whose far end already bends the same way (the curves merge
			// into one; turning the straight piece instead left a hump on the 4 east of
			// Mulberry Park), else the longer
			const turnSign = Math.sign(u1[0] * d2[1] - u1[1] * d2[0]);
			const score = (e) => {
				const Q = other(e, nid), qs = inc.get(Q);
				let sc = dist(P, N.get(Q).p) / 1e6;
				if (qs && qs.length === 2) {
					const R = other(qs[0] === e ? qs[1] : qs[0], Q);
					const A = N.get(Q).p, B = N.get(R).p, a0 = away(e);
					// travel along e away from P, then on to R; for e1 the travel runs the other way
					const v = [B[0] - A[0], B[1] - A[1]];
					const c = a0[0] * v[1] - a0[1] * v[0];
					const sg = e === e2 ? Math.sign(c) : -Math.sign(c);
					if (sg === turnSign && Math.abs(c) > 1e-6 * Math.hypot(...v)) sc += 1;
				}
				return sc;
			};
			const bend2 = ok2 && (!ok1 || score(e2) >= score(e1));
			if (bend2) jt.set(nid + "|" + subIdx.get(e2), { tau: tau2, alpha: th });
			else if (ok1) jt.set(nid + "|" + subIdx.get(e1), { tau: tau1, alpha: th });
		}
	}
	// the eased end of a piece at a junction: P along tau, onto the piece at S (from P outward)
	const easeEnd = (nid, i, Q, room) => {
		const j = jt.get(nid + "|" + i);
		if (!j) return null;
		const P = N.get(nid).p, L = dist(P, Q);
		if (L < 1e-6) return null;
		const d = [(Q[0] - P[0]) / L, (Q[1] - P[1]) / L];
		const t = Math.min(opt.radius * j.alpha * 1.1, L * room);
		if (t < 1e-6) return null;
		const S = [P[0] + d[0] * t, P[1] + d[1] * t];
		const k1 = t * 0.55, k2 = t * 0.45;
		const c1 = [P[0] + j.tau[0] * k1, P[1] + j.tau[1] * k1], c2 = [S[0] - d[0] * k2, S[1] - d[1] * k2];
		const steps = Math.max(6, Math.min(60, Math.ceil(t / (4 * opt.scale))));
		const out = [];
		for (let k = 0; k <= steps; k++) {
			const u = k / steps, w = 1 - u;
			out.push([w * w * w * P[0] + 3 * w * w * u * c1[0] + 3 * w * u * u * c2[0] + u * u * u * S[0],
				w * w * w * P[1] + 3 * w * w * u * c1[1] + 3 * w * u * u * c2[1] + u * u * u * S[1]]);
		}
		return out;
	};
	for (const [nid, es] of inc) {
		if (es.length !== 2) continue;
		const P = N.get(nid).p;
		const Q1 = N.get(other(es[0], nid)).p, Q2 = N.get(other(es[1], nid)).p;
		const l1 = dist(P, Q1), l2 = dist(P, Q2);
		if (l1 < 1e-6 || l2 < 1e-6) continue;
		const u1 = [(P[0] - Q1[0]) / l1, (P[1] - Q1[1]) / l1];
		const u2 = [(Q2[0] - P[0]) / l2, (Q2[1] - P[1]) / l2];
		const c = Math.max(-1, Math.min(1, u1[0] * u2[0] + u1[1] * u2[1]));
		const th = Math.acos(c);
		if (th < 0.01) continue;
		// half the piece when its other end bends too (a 2-way node or an eased junction)
		const busy = (e) => inc.get(other(e, nid)).length === 2 || jt.has(other(e, nid) + "|" + subIdx.get(e));
		const tt = Math.tan(th / 2);
		// a piece shared by two bends goes to them by how sharp each is, not half and half:
		// a right angle 56 blocks from a slight bend got a 28-block radius (Kransfield's 2)
		const ttAt = (m) => {
			const ms = inc.get(m);
			if (!ms || ms.length !== 2) return null;
			const Pm = N.get(m).p, A = N.get(other(ms[0], m)).p, B = N.get(other(ms[1], m)).p;
			const la = dist(Pm, A), lb = dist(Pm, B);
			if (la < 1e-6 || lb < 1e-6) return null;
			const cc = ((Pm[0] - A[0]) * (B[0] - Pm[0]) + (Pm[1] - A[1]) * (B[1] - Pm[1])) / (la * lb);
			return Math.tan(Math.acos(Math.max(-1, Math.min(1, cc))) / 2);
		};
		const share = (e) => {
			if (!busy(e)) return 0.85;
			const to = ttAt(other(e, nid));
			if (to == null) return 0.5;
			return Math.max(0.15, Math.min(0.85, tt / ((tt + to) || 1)));
		};
		const lim1 = share(es[0]);
		const lim2 = share(es[1]);
		// a gentle bend is a long gentle curve, never a kink
		const t = Math.min(Math.max(opt.radius * tt, opt.gentle * Math.min(l1, l2)), l1 * lim1, l2 * lim2);
		const R = t / tt;
		const cross = u1[0] * u2[1] - u1[1] * u2[0];
		const side = cross > 0 ? 1 : -1;
		const S1 = [P[0] - u1[0] * t, P[1] - u1[1] * t];
		const n1 = side > 0 ? [-u1[1], u1[0]] : [u1[1], -u1[0]];
		const C = [S1[0] + n1[0] * R, S1[1] + n1[1] * R];
		const a0 = Math.atan2(S1[1] - C[1], S1[0] - C[0]);
		// fine enough that a long gentle arc never shows its chords as kinks
		const steps = Math.min(240, Math.max(2, Math.ceil(th / 0.025), Math.ceil(R * th / (6 * opt.scale))));
		const arc = [];
		for (let k = 0; k <= steps; k++) {
			const a = a0 + side * th * k / steps;
			arc.push([C[0] + R * Math.cos(a), C[1] + R * Math.sin(a)]);
		}
		const mid = steps >> 1;
		// toward es[0]: from middle back to S1; toward es[1]: from middle on to S2
		half.set(nid + "|" + graph.sub.indexOf(es[0]), arc.slice(0, mid + 1).reverse());
		half.set(nid + "|" + graph.sub.indexOf(es[1]), arc.slice(mid));
		onLine.set(nid, arc[mid]);
	}
	const curves = new Map();          // sub-edge -> pts (a -> b)
	graph.sub.forEach((e, i) => {
		const A = N.get(e.a).p, B = N.get(e.b).p;
		const ha = half.get(e.a + "|" + i) || easeEnd(e.a, i, B, jt.has(e.b + "|" + i) || inc.get(e.b).length === 2 ? 0.45 : 0.8) || [A];
		const hb = half.get(e.b + "|" + i) || easeEnd(e.b, i, A, jt.has(e.a + "|" + i) || inc.get(e.a).length === 2 ? 0.45 : 0.8) || [B];
		const pts = ha.map((p) => p.slice());
		for (let k = hb.length - 1; k >= 0; k--) pts.push(hb[k].slice());
		curves.set(e, pts);
	});
	return { curves, onLine };
}

/* ============================================================================
 * 5. warp
 * ========================================================================== */

function makeWarp(graph, radius) {
	const ctrl = [];
	for (const n of graph.nodes.values()) ctrl.push([n.p0[0], n.p0[1], n.p[0] - n.p0[0], n.p[1] - n.p0[1]]);
	const CELL = radius;
	const grid = new Map();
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
				const d2 = (c[0] - x) * (c[0] - x) + (c[1] - z) * (c[1] - z);
				const w = 1 / Math.pow(d2 + 400, 1.5) * Math.max(0, 1 - Math.sqrt(d2) / (radius * 2));
				sw += w; sx += w * c[2]; sz += w * c[3];
			}
		}
		if (sw <= 0) return [x, z];
		// fade to no move far from any control point
		return [x + sx / sw, z + sz / sw];
	};
}

/**
 * Lane order per corridor, the way a hand-drawn map avoids crossings: two lines that
 * share a corridor are followed onward (past its b end) while they keep sharing; where
 * they part, the one turning toward the corridor's left-hand normal takes the lane on
 * that side. If they never part that way (both end, or one ends), they are followed
 * back past the a end instead, with the sides swapped. Colour order breaks what is
 * left. The order is constant along a shared run (every corridor of it reaches the
 * same parting), so lines only cross where both ends force it.
 * e.order = colours in lane order for travel a -> b, index growing toward (-dz, dx).
 */
function laneOrders(graph, colorRank) {
	const inc = new Map();
	for (const e of graph.edges.values()) {
		for (const v of [e.a, e.b]) { if (!inc.has(v)) inc.set(v, []); inc.get(v).push(e); }
	}
	const P = (id) => graph.nodes.get(id).p;
	const dirOut = (e, v) => {           // unit direction leaving v along corridor e
		const ch = e.chain, nb = e.a === v ? ch[1] : ch[ch.length - 2];
		const a = P(v), b = P(nb), l = Math.hypot(b[0] - a[0], b[1] - a[1]) || 1;
		return [(b[0] - a[0]) / l, (b[1] - a[1]) / l];
	};
	const dirIn = (e, v) => { const d = dirOut(e, v); return [-d[0], -d[1]]; };
	// where a line is HEADING after a parting: toward the far end of its next corridor.
	// The first bend node can mislead when two lines leave nearly parallel (3 and 4 at
	// Intervale Square read the wrong way round on it)
	const dirFar = (e, v) => {
		const a = P(v), b = P(e.a === v ? e.b : e.a), l = Math.hypot(b[0] - a[0], b[1] - a[1]) || 1;
		return [(b[0] - a[0]) / l, (b[1] - a[1]) / l];
	};
	const other = (e, v) => (e.a === v ? e.b : e.a);
	const next = (hex, e, v) => {
		const list = (inc.get(v) || []).filter((o) => o !== e && o.lines.has(hex));
		return list.length === 1 ? list[0] : null;
	};
	// a line with SEVERAL ways on from v (the two arms of a balloon loop, a branch): where
	// it heads on average, or null when it has none or just one
	const fanDir = (hex, e, v) => {
		const list = (inc.get(v) || []).filter((o) => o !== e && o.lines.has(hex));
		if (list.length < 2) return null;
		let x = 0, y = 0;
		for (const o of list) { const d = dirFar(o, v); x += d[0]; y += d[1]; }
		const l = Math.hypot(x, y);
		return l > 1e-6 ? [x / l, y / l] : null;
	};
	const turn = (din, dout) => Math.atan2(din[0] * dout[1] - din[1] * dout[0], din[0] * dout[0] + din[1] * dout[1]);
	// walk from node v having arrived along e; > 0: h1 belongs on the left (-dz, dx) side
	const walk = (h1, h2, e, v) => {
		let soft = 0;
		for (let guard = 0; guard < 300; guard++) {
			const n1 = next(h1, e, v), n2 = next(h2, e, v);
			const din = dirIn(e, v);
			if (n1 && n2 && n1 === n2) { e = n1; v = other(n1, v); continue; }
			if (n1 && n2) {
				let d = turn(din, dirOut(n1, v)) - turn(din, dirOut(n2, v));
				const far = turn(din, dirFar(n1, v)) - turn(din, dirFar(n2, v));
				if (Math.abs(d) < 0.35 || Math.sign(far) !== Math.sign(d) && Math.abs(far) > Math.abs(d)) d = far;
				return { hard: Math.sign(d), soft: 0, at: v, mag: Math.abs(d) };
			}
			// one line fans out here (Route 19's balloon loop at Kamiezoo): its arms' mean
			// heading against the other line's way on is a real parting too
			const f1 = !n1 && n2 ? fanDir(h1, e, v) : null, f2 = n1 && !n2 ? fanDir(h2, e, v) : null;
			if (f1 || f2) {
				const t1 = f1 ? turn(din, f1) : turn(din, dirFar(n1, v));
				const t2 = f2 ? turn(din, f2) : turn(din, dirFar(n2, v));
				const d = t1 - t2;
				if (Math.abs(d) > 0.05) return { hard: Math.sign(d), soft: 0, at: v, mag: Math.abs(d) };
			}
			// one line ends here: the other's turn says which side it leaves from
			let mag = 0;
			if (n1) { const t = turn(din, dirOut(n1, v)); soft = Math.sign(t); mag = Math.abs(t); }
			else if (n2) { const t = turn(din, dirOut(n2, v)); soft = -Math.sign(t); mag = Math.abs(t); }
			return { hard: 0, soft, at: v, mag };
		}
		return { hard: 0, soft: 0, at: "" };
	};
	for (const e of graph.edges.values()) {
		const lines = [...e.lines];
		// Both ends of the shared run are looked at, and the choice between them must not
		// depend on which way this one corridor happens to be stored, or the run's
		// corridors disagree and the lanes swap halfway: a real parting beats a line
		// ending, and between two of a kind the parting node with the smaller id wins
		// (the same two nodes for every corridor of the run).
		// Between two real partings, the order comes from the one where the lines do NOT
		// both stop: if they must cross, the swap then happens at the other end, under a
		// capsule both stop at, not at a plain dot one runs through (3 and 4 crossed at
		// Intervale Square, where 3 does not stop, instead of under Barnfield's capsule).
		const shared = (h1, h2, v) => {
			const s1 = graph.stops && graph.stops.get(h1), s2 = graph.stops && graph.stops.get(h2);
			return s1 && s2 && s1.has(v) && s2.has(v) ? 1 : 0;
		};
		const cmp = (h1, h2) => {
			const f = walk(h1, h2, e, e.b);
			const b = walk(h1, h2, e, e.a);     // walking back: left and right swap
			const fs = shared(h1, h2, f.at), bs = shared(h1, h2, b.at);
			// two partings of a kind that tie on stops: the clearer turn decides (19 and A/D part
			// at Hatstaf Street almost parallel, but at Kamiezoo 19 swings west into its loop)
			const cands = [
				{ v: f.hard, k: 2, at: f.at, sh: fs, m: f.mag || 0 }, { v: -b.hard, k: 2, at: b.at, sh: bs, m: b.mag || 0 },
				{ v: f.soft, k: 1, at: f.at, sh: fs, m: f.mag || 0 }, { v: -b.soft, k: 1, at: b.at, sh: bs, m: b.mag || 0 },
			].filter((c) => c.v).sort((x, y) => y.k - x.k || x.sh - y.sh
				|| (Math.abs(x.m - y.m) > 0.15 ? y.m - x.m : 0) || (x.at < y.at ? -1 : x.at > y.at ? 1 : 0));
			if (cands.length) return cands[0].v;
			return (colorRank(h1) - colorRank(h2)) || (h1 < h2 ? -1 : 1);
		};
		// index grows toward the left normal: a line that belongs left sorts later
		e.order = lines.sort(cmp);
	}
}

/**
 * Density equalising, one axis at a time: x' blends x with the smoothed share of
 * stations west of it (a histogram equalisation), and the same for z. Columns and rows
 * crowded with stations widen, empty ones narrow; the network's extent stays put, the
 * order of everything along each axis is kept and a level line stays level, so the
 * optimiser starts from a map that already looks like a hand-drawn one's proportions.
 * `alpha` 0 = true scale, 1 = full equalisation.
 */
function densityMap(parts, alpha, band, box) {
	if (!(alpha > 0) || parts.length < 3) return (x, z) => [x, z];
	const axis = (vals, lo, hi) => {
		if (!(hi - lo > 1)) return (v) => v;
		const sig = (t) => 1 / (1 + Math.exp(-t));
		const S = (v) => { let a = 0; for (const u of vals) a += sig((v - u) / band); return a; };
		// a lookup table: the sum over every station is too slow for the terrain warp
		const N = 512, pad = (hi - lo) * 0.25, a0 = lo - pad, a1 = hi + pad, tab = new Float64Array(N + 1);
		for (let i = 0; i <= N; i++) tab[i] = S(a0 + (a1 - a0) * i / N);
		const s = (v) => {
			const f = (v - a0) / (a1 - a0) * N;
			if (f <= 0) return tab[0] + (tab[1] - tab[0]) * f;
			if (f >= N) return tab[N] + (tab[N] - tab[N - 1]) * (f - N);
			const i = Math.floor(f);
			return tab[i] + (tab[i + 1] - tab[i]) * (f - i);
		};
		const s0 = s(lo), s1 = s(hi);
		if (!(s1 - s0 > 1e-9)) return (v) => v;
		return (v) => lo + (hi - lo) * ((1 - alpha) * (v - lo) / (hi - lo) + alpha * (s(v) - s0) / (s1 - s0));
	};
	const fx = axis(parts.map((p) => p.x), box[0], box[1]);
	const fz = axis(parts.map((p) => p.z), box[2], box[3]);
	return (x, z) => [fx(x), fz(z)];
}

/* ============================================================================
 * public
 * ========================================================================== */

/** DEFAULTS that are lengths in blocks (scaled with the network's size). */
const LENGTHS = ["Dsame", "freeR", "Lmin", "Dmin", "DminEdge", "shapeTolMin", "shapeTolMax", "bendMinLen", "radius", "warpRadius", "snapMinLen", "step"];

const DEFAULTS = {
	wAnchor: 0.02, freeR: 45, wShapeAnchor: 0.002,
	wSmooth: 1.0, wBend: 0.4, wSharp: 0.6, wOct: 0.05, wLen: 0.05, Lmin: 55,
	wRep: 0.08, Dmin: 60, DminEdge: 24, Dsame: 30,
	mergePull: 3,                        // export: pull between parts of one station within mergeClose blocks
	wAngle: 1.0, minAngle: 25 * Math.PI / 180,
	shapeTolMin: 14, shapeTolMax: 110, shapeTolFrac: 0.12, maxShape: 2, bendMinLen: 70,
	iters: 900, step: 3, rate: 2,
	radius: 260, gentle: 0.6,
	wSnap: 1.0, snapDeg: 10, snapMinLen: 20,
	warpRadius: 220,
	equalize: 0, equalizeBand: 260,      // 0 = true geography (Thomas: the centre-enlarging warp distorted it)
};

/**
 * parts: [{id, x, z, station}]; segs: [{id, hex, a, b, pts, main}].
 * Returns {pos: Map partId -> [x,z], segPaths: Map segId -> pts (a -> b order of the
 * seg), warp(x,z), graph}.
 */
function layout(parts, segs, options) {
	// lengths in DEFAULTS are tuned on Baker City (~6700 blocks across); a network of
	// another size scales them, so spacing and bend radii stay the same ON THE SHEET
	let minx = Infinity, maxx = -Infinity, minz = Infinity, maxz = -Infinity;
	for (const p of parts) { minx = Math.min(minx, p.x); maxx = Math.max(maxx, p.x); minz = Math.min(minz, p.z); maxz = Math.max(maxz, p.z); }
	const k = parts.length ? Math.max(0.15, Math.max(maxx - minx, maxz - minz) / 6700) : 1;
	const scaled = {};
	for (const key of LENGTHS) scaled[key] = DEFAULTS[key] * k;
	const opt = Object.assign({}, DEFAULTS, scaled, options || {});
	opt.scale = k;
	// the hand-drawn map's big move: the busy centre gets room, the empty outskirts give it
	const D = densityMap(parts, opt.equalize, opt.equalizeBand * k, [minx, maxx, minz, maxz]);
	parts = parts.map((p) => { const q = D(p.x, p.z); return Object.assign({}, p, { x: q[0], z: q[1] }); });
	segs = segs.map((sg) => sg.pts ? Object.assign({}, sg, { pts: sg.pts.map((q) => D(q[0], q[1])) }) : sg);
	const graph = buildGraph(parts, segs, opt);
	const passInfo = optimise(graph, opt);
	const { curves, onLine } = buildCurves(graph, opt);
	void passInfo;
	laneOrders(graph, opt.colorRank || ((h) => parseInt(String(h).replace("#", ""), 16) || 0));
	const subByPair = new Map();
	for (const e of graph.sub) { subByPair.set(e.a + ">" + e.b, { e, rev: false }); subByPair.set(e.b + ">" + e.a, { e, rev: true }); }
	const corridorPath = (from, to, e) => {
		// node chain of the corridor e oriented from -> to
		const ch = e.a === from ? e.chain : e.chain.slice().reverse();
		const out = [];
		for (let k = 0; k + 1 < ch.length; k++) {
			const s = subByPair.get(ch[k] + ">" + ch[k + 1]);
			let pts = curves.get(s.e);
			if (s.rev) pts = pts.slice().reverse();
			for (let i = out.length ? 1 : 0; i < pts.length; i++) out.push(pts[i]);
		}
		return out;
	};
	const keyOf = (a, b) => (a < b ? a + ">" + b : b + ">" + a);
	const segPaths = new Map(), segOrders = new Map();
	for (const s of segs) {
		if (!s.main) continue;
		const pcs = graph.pieces.get(s.id);
		if (!pcs) continue;
		const out = [], ord = [];
		for (const pc of pcs) {
			const e = graph.edges.get(keyOf(pc.from, pc.to));
			if (!e) continue;
			const pts = corridorPath(pc.from, pc.to, e);
			// lane order in THIS segment's direction of travel
			const o = pc.from === e.a ? e.order : e.order.slice().reverse();
			// straight runs are only their two end points (70-220 px apart on the sheet); the
			// lane slots, ramps and end joins work per point, so a lane change was spread over
			// the whole chord as a long diagonal (Valley Lake, 187 St, Albany): densify them
			const STEP = 8 * k;
			for (let i = out.length ? 1 : 0; i < pts.length; i++) {
				if (out.length) {
					const a = out[out.length - 1], b = pts[i], n = Math.floor(Math.hypot(b[0] - a[0], b[1] - a[1]) / STEP);
					for (let m = 1; m < n; m++) { out.push([a[0] + (b[0] - a[0]) * m / n, a[1] + (b[1] - a[1]) * m / n]); ord.push(o); }
				}
				out.push(pts[i]); ord.push(o);
			}
		}
		// pieces run seg.a -> seg.b in buildGraph's orientation
		segPaths.set(s.id, out);
		segOrders.set(s.id, ord);
	}
	const pos = new Map();
	for (const n of graph.nodes.values()) if (!n.shape) pos.set(n.id, (onLine.get(n.id) || n.p).slice());
	const residual = makeWarp(graph, opt.warpRadius);
	const warp = (x, z) => { const q = D(x, z); return residual(q[0], q[1]); };
	return { pos, segPaths, segOrders, warp, graph, curves, density: D };
}

const api = { layout, DEFAULTS, resample, douglasPeucker };
if (typeof module !== "undefined" && module.exports) module.exports = api;
if (root) root.Schematic = api;
})(typeof window !== "undefined" ? window : typeof globalThis !== "undefined" ? globalThis : null);
