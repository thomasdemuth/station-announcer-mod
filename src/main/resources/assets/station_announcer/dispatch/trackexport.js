/*
 * trackexport.js — "Save .ai" for the dispatch screen's track map.
 *
 * The dispatch map is the TRACK map: every rail where it really is. The saved file keeps
 * that geometry (the same `state.rails` points the canvas strokes) and dresses it the way
 * Vanshnookenraggen's track maps do: white ground with pale water and parks under it,
 * every track a thin line in the colour of the service that runs on it, platforms as grey
 * bars, yards and unused track in grey, station names in black with their bullets.
 *
 * Layers, bottom to top (aiexport.js writes the file):
 *   Background · Terrain (Water / Parks & woodland / Snow) · Station areas · Platforms ·
 *   Tracks (one sublayer per line, + "No service" and "Sidings & yards") ·
 *   Speed limits (hidden, one sublayer per limit) · Signals (hidden) ·
 *   Platform numbers · Station labels · Route bullets
 * Trains are not saved.
 *
 * Which service runs on which rail comes from api/mapdata (each route leg lists its
 * rails); the basemap from api/satmeta + the class-mask tiles. Both are optional: without
 * them (demo mode, an older server) the tracks are grey and the ground is plain.
 */
(function () {
"use strict";

const AX = window.AiExport;
if (!AX || typeof state === "undefined") return;

const LOOK = AX.LOOKS.track.palette;
const hex = (c) => "#" + ((+c || 0) & 0xFFFFFF).toString(16).padStart(6, "0");
const first = (s) => String(s == null ? "" : s).split("|")[0].trim();

/** "BakerLink||D|South" -> {line: "BakerLink", label: "D"}; a route number wins as the label. */
function routeNames(r) {
	const raw = String(r.name == null ? "" : r.name);
	const parts = raw.split("||");
	const line = first(parts[0]) || "Line";
	const tail = parts.length > 1 ? first(parts[1]) : "";
	let label = String(r.bulletLabel || r.number || "").replace(/[*#~]+$/, "").trim();
	if (!label && tail && tail.length <= 2) label = tail;
	if (!label) {
		const word = line.split(/\s+/).find((w) => !/^(line|route|the)$/i.test(w)) || line;
		label = /^\d/.test(word) ? word.replace(/\D.*$/, "") : word.charAt(0).toUpperCase();
	}
	return { line, label: label.slice(0, 3) };
}

async function fetchJsonSafe(url) {
	try {
		const res = await fetch(url);
		if (!res.ok) return null;
		const body = await res.json();
		return body && body.data !== undefined && body.schemaVersion === undefined ? body.data : body;
	} catch (e) { return null; }
}

/**
 * Joins rails that continue each other (same sublayer, exactly two of them meeting at a
 * node) into one polyline, so a stretch of track is one path, not one per rail.
 */
function chainRails(rails) {
	const key = (p) => Math.round(p[0] * 2) + "," + Math.round(p[2] * 2);
	const ends = new Map();
	rails.forEach((r, i) => {
		for (const p of [r.points[0], r.points[r.points.length - 1]]) {
			const k = key(p);
			if (!ends.has(k)) ends.set(k, []);
			ends.get(k).push(i);
		}
	});
	const used = new Uint8Array(rails.length);
	const out = [];
	const walk = (start) => {
		used[start] = 1;
		let pts = rails[start].points.map((p) => [p[0], p[2]]);
		const ids = [rails[start].id];
		for (const dir of [1, -1]) {
			for (;;) {
				const tip = dir > 0 ? pts[pts.length - 1] : pts[0];
				const k = Math.round(tip[0] * 2) + "," + Math.round(tip[1] * 2);
				const at = ends.get(k) || [];
				if (at.length !== 2) break;
				const next = at.find((i) => !used[i]);
				if (next === undefined) break;
				used[next] = 1;
				ids.push(rails[next].id);
				let add = rails[next].points.map((p) => [p[0], p[2]]);
				const a = add[0], b = add[add.length - 1];
				const nearA = Math.abs(a[0] - tip[0]) + Math.abs(a[1] - tip[1]) <= Math.abs(b[0] - tip[0]) + Math.abs(b[1] - tip[1]);
				if (!nearA) add = add.reverse();
				if (dir > 0) pts = pts.concat(add.slice(1)); else pts = add.reverse().slice(0, -1).concat(pts);
			}
		}
		out.push({ pts, count: ids.length });
	};
	// open ends first so chains start at a junction or a buffer stop, then closed loops
	rails.forEach((r, i) => {
		if (used[i]) return;
		const a = ends.get(key(r.points[0])).length, b = ends.get(key(r.points[r.points.length - 1])).length;
		if (a !== 2 || b !== 2) walk(i);
	});
	rails.forEach((r, i) => { if (!used[i]) walk(i); });
	return out;
}

async function buildTrackDocument(onStep) {
	const box = state.networkBox;
	if (!box || !state.rails.size) return null;
	const step = (t) => { if (onStep) onStep(t); };
	const demo = typeof DEMO !== "undefined" && DEMO;

	/* ---- services per rail ---- */
	step("Reading routes…");
	const mapdata = demo ? null : await fetchJsonSafe(`${API}/mapdata?dimension=${state.dim}`);
	// The stations' scanned layouts — the same data the station page's 3D view draws — hold the
	// real platform floors. A station that was never scanned keeps a plain bar on its track.
	const platformFloors = new Map();               // platform id -> [[x0, z0, x1, z1, y], …]
	const paidFloors = new Map();                   // platform id -> its station's paid-area floors
	if (!demo) {
		step("Reading station layouts…");
		const queue = state.stations.slice();
		const worker = async () => {
			for (let st; (st = queue.pop());) {
				const body = await fetchJsonSafe(`${API}/station?dimension=${state.dim}&id=${encodeURIComponent(st.id)}`);
				const floors = body && body.geometry && body.geometry.floors;
				if (!Array.isArray(floors)) continue;
				const paid = [], here = new Set();
				for (const f of floors) {
					if (f[0] === "paid") paid.push([f[1], f[2], f[3], f[4], f[5]]);
					if (typeof f[0] !== "string" || !f[0].startsWith("platform:")) continue;
					const id = f[0].slice(9);
					here.add(id);
					if (!platformFloors.has(id)) platformFloors.set(id, []);
					platformFloors.get(id).push([f[1], f[2], f[3], f[4], f[5]]);
				}
				for (const id of here) paidFloors.set(id, paid);
			}
		};
		await Promise.all([0, 1, 2, 3].map(worker));
	}
	const routes = (mapdata && Array.isArray(mapdata.routes) && mapdata.routes.length ? mapdata.routes : [...state.routes.values()]);
	const lines = new Map();                        // colour hex -> {hex, colorInt, names, labels}
	const lineOfRoute = new Map();
	for (const r of routes) {
		const h = hex(r.color);
		let line = lines.get(h);
		if (!line) { line = { hex: h, colorInt: (+r.color || 0) & 0xFFFFFF, names: new Map(), labels: [] }; lines.set(h, line); }
		const n = routeNames(r);
		line.names.set(n.line, (line.names.get(n.line) || 0) + 1);
		if (!line.labels.includes(n.label)) line.labels.push(n.label);
		lineOfRoute.set(String(r.id), line);
	}
	for (const line of lines.values()) {
		line.labels.sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
		const name = [...line.names.entries()].sort((a, b) => b[1] - a[1] || (a[0] < b[0] ? -1 : 1))[0][0];
		line.name = line.labels.join(" ") + " · " + name;
	}
	const votes = new Map();                        // rail id -> Map(line -> routes using it)
	for (const r of routes) {
		const line = lineOfRoute.get(String(r.id));
		for (const leg of r.legs || []) {
			for (const id of (leg && leg.rails) || []) {
				let v = votes.get(id);
				if (!v) { v = new Map(); votes.set(id, v); }
				v.set(line, (v.get(line) || 0) + 1);
			}
		}
	}
	// platform tracks know their routes even without baked legs
	const platformOfRail = new Map();
	for (const p of state.platforms.values()) {
		let best = null, bd = 9;
		for (const r of state.rails.values()) {
			if (!r.platform) continue;
			const a = r.points[0], b = r.points[r.points.length - 1];
			const d = Math.hypot((a[0] + b[0]) / 2 - p.mid[0], (a[2] + b[2]) / 2 - p.mid[2]);
			if (d < bd) { bd = d; best = r; }
		}
		if (!best) continue;
		platformOfRail.set(best.id, p);
		if (!votes.has(best.id)) {
			const v = new Map();
			for (const rid of p.routeIds || []) {
				const line = lineOfRoute.get(String(rid));
				if (line) v.set(line, (v.get(line) || 0) + 1);
			}
			if (v.size) votes.set(best.id, v);
		}
	}
	const lineOfRail = (r) => {
		const v = votes.get(r.id);
		if (!v) return null;
		return [...v.entries()].sort((a, b) => b[1] - a[1] || a[0].colorInt - b[0].colorInt)[0][0];
	};

	/* ---- what to draw, in world blocks ---- */
	const tint = (h, t) => {
		const c = AX.parseColor(h).hex, mix = (i) => Math.round(parseInt(c.slice(i, i + 2), 16) * (1 - t) + 255 * t).toString(16).padStart(2, "0");
		return "#" + mix(1) + mix(3) + mix(5);
	};
	const inkOn = (h) => {
		const c = AX.parseColor(h).hex;
		return (parseInt(c.slice(1, 3), 16) * 299 + parseInt(c.slice(3, 5), 16) * 587 + parseInt(c.slice(5, 7), 16) * 114) / 1000 > 160 ? "#000000" : "#ffffff";
	};
	const DIRECTION_WORD = /^(in|out|up|dn|down|nb|sb|eb|wb)$/i;
	for (const line of lines.values()) {
		line.display = line.name.split(" · ").pop();
		// a bullet letter where the line has one; a pill with the line's name where its
		// "numbers" are only direction words (IN / OUT on the light rail)
		line.marks = line.labels.filter((l) => l.length <= 2 && !DIRECTION_WORD.test(l));
		line.pill = (line.display.split(/\s+/).find((w) => !/^(line|route|the|light|rail)$/i.test(w)) || line.display).slice(0, 12);
	}
	const stationName = new Map(state.stations.map((st) => [st.id, first(st.name)]));
	/* ---- legibility geometry: spread parallel tracks, offset stacked ones ----
	 * A track map at true scale draws a four-track line as one fat stripe. So, the way
	 * Vanshnookenraggen draws his: tracks running side by side are moved apart to SPREAD
	 * times their real spacing about the middle of their group, and a track that runs
	 * directly UNDER another (two levels, same alignment) is slid sideways a little and
	 * drawn dashed. Both moves are smoothed along the track and agree at every switch, so
	 * the track layout stays connected. Insets keep the true spacing (only the stacked
	 * offset), and are simply bigger. */
	const SPREAD = 2.2, REACH = 80, GAP = 12, STEP = 3, STACK = 3.2;
	const railList = [...state.rails.values()].filter((r) => r.points && r.points.length > 1);
	const qx = [], qz = [], qy = [], tx = [], tz = [], qrail = [], ranges = [];
	railList.forEach((r, ri) => {
		const start = qx.length, P = r.points;
		const put = (x, y, z) => { qx.push(x); qy.push(y); qz.push(z); qrail.push(ri); };
		for (let i = 0; i < P.length; i++) {
			if (i > 0) {
				const a = P[i - 1], b = P[i];
				const n = Math.max(1, Math.ceil(Math.hypot(b[0] - a[0], b[2] - a[2]) / STEP));
				for (let k = 1; k < n; k++) put(a[0] + (b[0] - a[0]) * k / n, a[1] + (b[1] - a[1]) * k / n, a[2] + (b[2] - a[2]) * k / n);
			}
			put(P[i][0], P[i][1], P[i][2]);
		}
		const end = qx.length;
		for (let i = start; i < end; i++) {
			const a = Math.max(start, i - 1), b = Math.min(end - 1, i + 1);
			const dx = qx[b] - qx[a], dz = qz[b] - qz[a], l = Math.hypot(dx, dz);
			tx.push(l > 1e-6 ? dx / l : 1); tz.push(l > 1e-6 ? dz / l : 0);
		}
		ranges.push([start, end]);
	});
	const N = qx.length, GC = 16;
	const cells = new Map();
	for (let i = 0; i < N; i++) {
		const k = Math.floor(qx[i] / GC) + "," + Math.floor(qz[i] / GC);
		let a = cells.get(k);
		if (!a) { a = []; cells.set(k, a); }
		a.push(i);
	}
	const rawX = new Float64Array(N), rawZ = new Float64Array(N), stkX = new Float64Array(N), stkZ = new Float64Array(N);
	const reach = Math.ceil(REACH / GC);
	// Where rail ends meet: one entry per node, the end samples of every rail there.
	const nodeKey = (i) => Math.round(qx[i] * 2) + "," + Math.round(qz[i] * 2) + "," + Math.round(qy[i] / 3);
	const endsAt = new Map();
	ranges.forEach(([a, b]) => {
		for (const i of [a, b - 1]) {
			const k = nodeKey(i);
			if (!endsAt.has(k)) endsAt.set(k, []);
			endsAt.get(k).push(i);
		}
	});
	// Links: a crossover, or any run of rail that leaves one track at a switch and joins a
	// parallel one at another. A shallow crossover runs almost alongside both tracks, so
	// without this it would count as a track of their group: it would bridge two tracks too
	// far apart to be one group (they bulge apart round it), and the smoothing would pull
	// them towards each other through it (they pinch). A link is never part of a group and
	// never moves its tracks; it only follows them, from where one went to where the other went.
	const link = new Uint8Array(railList.length);
	const linkRuns = [];                                  // each link as its samples in order, switch to switch
	/** The rail ends at a node that set its move: all but the links, which only follow. */
	const leadOf = (members) => { const l = members.filter((i) => !link[qrail[i]]); return l.length ? l : members; };
	{
		const otherEnd = (i) => { const [a, b] = ranges[qrail[i]]; return i === a ? b - 1 : a; };
		const through = (m) => {                          // the straightest pair of rail ends at a node
			let best = null, bd = 0.966;
			for (let p = 0; p < m.length; p++) for (let q = p + 1; q < m.length; q++) {
				const d = Math.abs(tx[m[p]] * tx[m[q]] + tz[m[p]] * tz[m[q]]);
				if (d > bd) { bd = d; best = [m[p], m[q]]; }
			}
			return best;
		};
		const seen = new Uint8Array(railList.length);
		ranges.forEach(([a, b], ri) => {
			if (seen[ri]) return;
			seen[ri] = 1;
			const chain = [ri], outer = [];                 // this rail and the ones continuing it, switch to switch
			for (const start of [a, b - 1]) {
				let e = start;
				for (let guard = 0; guard < 256 && e >= 0; guard++) {
					const m = endsAt.get(nodeKey(e));
					if (m.length !== 2 || qrail[m[0]] === qrail[m[1]]) break;
					const next = m[0] === e ? m[1] : m[0];
					if (seen[qrail[next]]) { e = -1; break; }  // a closed loop
					seen[qrail[next]] = 1;
					chain.push(qrail[next]);
					e = otherEnd(next);
				}
				outer.push(e);
			}
			const [e0, e1] = outer;
			if (e0 < 0 || e1 < 0) return;
			const m0 = endsAt.get(nodeKey(e0)), m1 = endsAt.get(nodeKey(e1));
			if (m0.length < 3 || m1.length < 3) return;   // a link starts and ends at a switch
			const p0 = through(m0), p1 = through(m1);
			const off0 = !!p0 && !p0.includes(e0), off1 = !!p1 && !p1.includes(e1);
			if (!off0 && !off1) return;                    // the through track at both ends: a main line
			if (off0 && off1 && Math.abs(tx[p0[0]] * tx[p1[0]] + tz[p0[0]] * tz[p1[0]]) < 0.966) return;
			let ux = 0, uz = 0;                            // the direction of the tracks it joins
			for (const [p, on] of [[p0, off0], [p1, off1]]) {
				if (!on) continue;
				const s = ux * tx[p[0]] + uz * tz[p[0]] < 0 ? -1 : 1;
				ux += s * tx[p[0]]; uz += s * tz[p[0]];
			}
			const ul = Math.hypot(ux, uz) || 1, cx = qx[e1] - qx[e0], cz = qz[e1] - qz[e0];
			const side = Math.abs(cx * uz - cz * ux) / ul, ahead = Math.abs(cx * ux + cz * uz) / ul;
			// short and plainly sideways: a long run beside the tracks is a track of its own, and a
			// platform track is always a real track, never a link
			let len = 0;
			for (const r of chain) { const [ra, rb] = ranges[r]; for (let i = ra + 1; i < rb; i++) len += Math.hypot(qx[i] - qx[i - 1], qz[i] - qz[i - 1]); }
			if (!(side >= 1 && ahead >= side && ahead <= side * 14 && len <= 180 && !chain.some((r) => railList[r].platform))) return;
			for (const r of chain) link[r] = 1;
			const run = [];
			for (let e = e0, guard = 0; guard < 256; guard++) {
				const [ra, rb] = ranges[qrail[e]];
				if (e === ra) for (let i = ra; i < rb; i++) run.push(i); else for (let i = rb - 1; i >= ra; i--) run.push(i);
				const end = otherEnd(e);
				if (end === e1) break;
				const m = endsAt.get(nodeKey(end));
				e = m[0] === end ? m[1] : m[0];
			}
			linkRuns.push(run);
		});
	}
	// Pass 1 — each sample's view of its group. Only tracks that really run ALONGSIDE count
	// (within ~15 degrees): a crossover or a diverging route is not part of the group, it
	// just joins two tracks of it and is carried by its ends. The group's edge is soft — a
	// track coming closer joins it gradually between 16 and 8 blocks, and one on a ramp
	// leaves it gradually between 6 and 10 blocks of height — so nothing ever snaps.
	const underN = new Uint16Array(N);
	const free = new Uint8Array(N);                     // samples at a switch / on a crossover: carried by their neighbours
	for (let i = 0; i < N; i++) {
		if (link[qrail[i]]) { free[i] = 1; continue; }     // a link follows the tracks it joins
		const nx = -tz[i], nz = tx[i];
		const cx = Math.floor(qx[i] / GC), cz = Math.floor(qz[i] / GC);
		const pos = [], neg = [];
		for (let gx = cx - reach; gx <= cx + reach; gx++) for (let gz = cz - reach; gz <= cz + reach; gz++) {
			const a = cells.get(gx + "," + gz);
			if (!a) continue;
			for (const j of a) {
				if (qrail[j] === qrail[i] || link[qrail[j]]) continue;
				const dx = qx[j] - qx[i], dz = qz[j] - qz[i];
				if (Math.abs(dx * tx[i] + dz * tz[i]) > STEP) continue;              // across from us, not along
				const lat = dx * nx + dz * nz, dy = qy[j] - qy[i];
				const along = Math.abs(tx[i] * tx[j] + tz[i] * tz[j]);
				if (along < 0.966) {                                                 // not alongside: a switch or a crossing here
					if (along > 0.3 && Math.abs(lat) < 16 && Math.abs(dy) < 6) free[i] = 1;
					continue;
				}
				if (Math.abs(lat) < 1.5) { if (dy > 4) underN[i] = 1; continue; }
				const wy = Math.max(0, Math.min(1, (10 - Math.abs(dy)) / 4));
				if (wy <= 0) continue;                                               // another level: not our group
				(lat > 0 ? pos : neg).push([Math.abs(lat), wy]);
			}
		}
		const extent = (list) => {
			list.sort((a, b) => a[0] - b[0]);
			let prev = 0, carry = 1, ext = 0;
			for (const [d, wy] of list) {
				const gap = d - prev;
				if (gap < 0.75) continue;                                            // the same track again
				carry *= Math.max(0, Math.min(1, (16 - gap) / 8)) * wy;
				if (carry <= 0) break;
				ext += gap * carry;
				prev = d;
			}
			return ext;
		};
		const c = (extent(pos) - extent(neg)) / 2;                               // the group's middle, seen from this track
		rawX[i] = -c * (SPREAD - 1) * nx; rawZ[i] = -c * (SPREAD - 1) * nz;
	}
	// Pass 2 — a running median along the track (across rail joints) throws out what is left
	// of the noise: a sample that briefly sees one track more or less than its neighbours.
	const joint = new Map();                             // an end sample -> the sample beyond the joint
	{
		const ends = new Map();
		ranges.forEach(([a, b]) => {
			for (const i of [a, b - 1]) {
				const k = Math.round(qx[i] * 2) + "," + Math.round(qz[i] * 2) + "," + Math.round(qy[i] / 3);
				if (!ends.has(k)) ends.set(k, []);
				ends.get(k).push(i);
			}
		});
		for (const m of ends.values()) {
			if (m.length !== 2 || qrail[m[0]] === qrail[m[1]]) continue;         // a switch or a buffer: the walk stops
			const inner = (i) => (ranges[qrail[i]][0] === i ? i + 1 : i - 1);
			joint.set(m[0], inner(m[1])); joint.set(m[1], inner(m[0]));
		}
	}
	const walk = (i, dir, steps, out) => {
		let cur = i, d = dir;
		for (let k = 0; k < steps; k++) {
			const [a, b] = ranges[qrail[cur]];
			let next = cur + d;
			if (next < a || next >= b) {
				next = joint.get(cur);
				if (next === undefined) return;
				const [na] = ranges[qrail[next]];
				d = next === na + 1 ? 1 : -1;                                        // we entered that rail at its start, or its end
			}
			out.push(next);
			cur = next;
		}
	};
	{
		const WIN = 7, mx = new Float64Array(N), mz = new Float64Array(N);
		const med = (idx, v) => { const a = idx.map((j) => v[j]).sort((p, q) => p - q); return a[a.length >> 1]; };
		for (let i = 0; i < N; i++) {
			const idx = [i];
			walk(i, 1, WIN, idx); walk(i, -1, WIN, idx);
			mx[i] = med(idx, rawX); mz[i] = med(idx, rawZ);
		}
		rawX.set(mx); rawZ.set(mz);
	}
	// Pass 3 — a sample at a switch, or on the crossover itself, has no group of its own: it
	// takes its move from the track on either side of it, so a crossover runs straight from
	// where one track went to where the other went, and a switch leaves no dent.
	{
		const groupsAt = new Map();
		ranges.forEach(([a, b]) => {
			for (const i of [a, b - 1]) {
				const k = Math.round(qx[i] * 2) + "," + Math.round(qz[i] * 2) + "," + Math.round(qy[i] / 3);
				if (!groupsAt.has(k)) groupsAt.set(k, []);
				groupsAt.get(k).push(i);
			}
		});
		const inner = (i) => (ranges[qrail[i]][0] === i ? i + 1 : i - 1);
		for (let pass = 0; pass < 160; pass++) {
			for (const [a, b] of ranges) {
				for (let i = a + 1; i < b - 1; i++) if (free[i]) { rawX[i] = (rawX[i - 1] + rawX[i + 1]) / 2; rawZ[i] = (rawZ[i - 1] + rawZ[i + 1]) / 2; }
			}
			for (const m of groupsAt.values()) {
				const firm = m.filter((i) => !free[i]);
				const lead = leadOf(m);
				const from = firm.length ? firm : lead.filter((i) => qrail[inner(i)] === qrail[i]).map(inner);
				if (!from.length) continue;
				let x = 0, z = 0;
				for (const j of from) { x += rawX[j]; z += rawZ[j]; }
				x /= from.length; z /= from.length;
				for (const i of m) if (free[i] || firm.length > 1) { rawX[i] = x; rawZ[i] = z; }
			}
		}
	}
	// stacked tracks: a whole rail is "under" or it is not, and keeps one side
	const underRail = new Uint8Array(railList.length);
	ranges.forEach(([a, b], ri) => {
		let n = 0;
		for (let i = a; i < b; i++) n += underN[i];
		underRail[ri] = n > (b - a) * 0.5 ? 1 : 0;
		if (!underRail[ri]) return;
		const m = (a + b) >> 1;
		const flip = -tz[m] < -0.01 || (Math.abs(tz[m]) <= 0.01 && tx[m] < 0) ? -1 : 1;
		for (let i = a; i < b; i++) {
			const nx = -tz[i] * flip, nz = tx[i] * flip;
			stkX[i] = nx * STACK; stkZ[i] = nz * STACK;
			rawX[i] += nx * STACK * SPREAD * 0.6; rawZ[i] += nz * STACK * SPREAD * 0.6;
		}
	});
	// rails meeting at a node must move together: smooth along rails and across nodes
	const nodeOf = new Map();
	ranges.forEach(([a, b]) => {
		for (const i of [a, b - 1]) {
			const k = Math.round(qx[i] * 2) + "," + Math.round(qz[i] * 2) + "," + Math.round(qy[i] / 3);
			if (!nodeOf.has(k)) nodeOf.set(k, []);
			nodeOf.get(k).push(i);
		}
	});
	const smooth = (vx, vz, passes) => {
		let ax = vx, az = vz;
		for (let pass = 0; pass < passes; pass++) {
			const bx = new Float64Array(N), bz = new Float64Array(N);
			for (const [a, b] of ranges) {
				for (let i = a + 1; i < b - 1; i++) { bx[i] = (ax[i - 1] + 2 * ax[i] + ax[i + 1]) / 4; bz[i] = (az[i - 1] + 2 * az[i] + az[i + 1]) / 4; }
			}
			for (const members of nodeOf.values()) {
				let sxm = 0, szm = 0, n = 0;
				for (const i of leadOf(members)) {
					sxm += ax[i] * 2; szm += az[i] * 2; n += 2;
					const inner = ranges[qrail[i]][0] === i ? i + 1 : i - 1;
					if (qrail[inner] === qrail[i] && inner !== i) { sxm += ax[inner]; szm += az[inner]; n++; }
				}
				for (const i of members) { bx[i] = sxm / n; bz[i] = szm / n; }
			}
			ax = bx; az = bz;
		}
		return [ax, az];
	};
	// The map's move is smoothed as ONE NUMBER per sample — how far the track slides sideways —
	// not as a vector: a vector average shrinks round a curve and pinches the tracks there.
	// The long reach (about 30 blocks either way) turns every change in the number of tracks
	// into a gentle flare instead of a wobble. At a node the rails agree on one vector.
	const mvX = new Float64Array(N), mvZ = new Float64Array(N);
	{
		let s = new Float64Array(N);
		for (let i = 0; i < N; i++) s[i] = rawX[i] * -tz[i] + rawZ[i] * tx[i];
		const innerOf = (i) => (ranges[qrail[i]][0] === i ? i + 1 : i - 1);
		for (let pass = 0; pass < 200; pass++) {
			const t = new Float64Array(N);
			for (const [a, b] of ranges) for (let i = a + 1; i < b - 1; i++) t[i] = (s[i - 1] + 2 * s[i] + s[i + 1]) / 4;
			for (const members of nodeOf.values()) {
				let vx = 0, vz = 0, n = 0;
				for (const i of leadOf(members)) {
					vx += 2 * s[i] * -tz[i]; vz += 2 * s[i] * tx[i]; n += 2;
					const j = innerOf(i);
					if (qrail[j] === qrail[i] && j !== i) { vx += s[j] * -tz[j]; vz += s[j] * tx[j]; n++; }
				}
				vx /= n; vz /= n;
				for (const i of members) t[i] = vx * -tz[i] + vz * tx[i];
			}
			s = t;
		}
		for (let i = 0; i < N; i++) { mvX[i] = s[i] * -tz[i]; mvZ[i] = s[i] * tx[i]; }
		// a link takes the very move of the tracks at each end and runs straight between them
		const endMove = (i) => {
			const lead = endsAt.get(nodeKey(i)).filter((j) => !link[qrail[j]]);
			if (!lead.length) return [mvX[i], mvZ[i]];
			let x = 0, z = 0;
			for (const j of lead) { x += mvX[j]; z += mvZ[j]; }
			return [x / lead.length, z / lead.length];
		};
		for (const run of linkRuns) {
			const a = endMove(run[0]), b = endMove(run[run.length - 1]);
			const cum = [0];
			for (let k = 1; k < run.length; k++) cum.push(cum[k - 1] + Math.hypot(qx[run[k]] - qx[run[k - 1]], qz[run[k]] - qz[run[k - 1]]));
			const L = cum[cum.length - 1] || 1;
			run.forEach((i, k) => { const t = cum[k] / L; mvX[i] = a[0] + (b[0] - a[0]) * t; mvZ[i] = a[1] + (b[1] - a[1]) * t; });
		}
	}
	const [inX, inZ] = smooth(stkX, stkZ, 20);                  // the insets
	const thin = (pts, tol) => {                              // Douglas-Peucker, ends kept
		const keep = new Uint8Array(pts.length);
		keep[0] = keep[pts.length - 1] = 1;
		const stack = [[0, pts.length - 1]];
		while (stack.length) {
			const [a, b] = stack.pop();
			let far = -1, fd = tol;
			const ex = pts[b][0] - pts[a][0], ez = pts[b][1] - pts[a][1], el = Math.hypot(ex, ez) || 1;
			for (let i = a + 1; i < b; i++) {
				const d = Math.abs((pts[i][0] - pts[a][0]) * ez - (pts[i][1] - pts[a][1]) * ex) / el;
				if (d > fd) { fd = d; far = i; }
			}
			if (far > 0) { keep[far] = 1; stack.push([a, far], [far, b]); }
		}
		return pts.filter((p, i) => keep[i]);
	};
	const geoMain = new Map(), geoInset = new Map(), isUnder = new Map();
	railList.forEach((r, ri) => {
		const [a, b] = ranges[ri];
		const m = [], t = [];
		for (let i = a; i < b; i++) { m.push([qx[i] + mvX[i], qz[i] + mvZ[i]]); t.push([qx[i] + inX[i], qz[i] + inZ[i]]); }
		geoMain.set(r.id, thin(m, 0.2)); geoInset.set(r.id, thin(t, 0.1)); isUnder.set(r.id, !!underRail[ri]);
	});
	/** Where a point beside the track (a platform number, a signal) lands on the map. */
	const moved = (x, z) => {
		const cx = Math.floor(x / GC), cz = Math.floor(z / GC);
		let best = -1, bd = 30 * 30;
		for (let gx = cx - 2; gx <= cx + 2; gx++) for (let gz = cz - 2; gz <= cz + 2; gz++) {
			for (const j of cells.get(gx + "," + gz) || []) {
				const d = (qx[j] - x) * (qx[j] - x) + (qz[j] - z) * (qz[j] - z);
				if (d < bd) { bd = d; best = j; }
			}
		}
		return best < 0 ? [x, z] : [x + mvX[best], z + mvZ[best]];
	};
	/** A world box grown to hold where its tracks went. */
	const grown = (r) => {
		const out = r.slice();
		for (let i = 0; i < N; i++) {
			if (qx[i] < r[0] || qx[i] > r[2] || qz[i] < r[1] || qz[i] > r[3]) continue;
			const x = qx[i] + mvX[i], z = qz[i] + mvZ[i];
			if (x - 3 < out[0]) out[0] = x - 3; if (x + 3 > out[2]) out[2] = x + 3;
			if (z - 3 < out[1]) out[1] = z - 3; if (z + 3 > out[3]) out[3] = z + 3;
		}
		return out;
	};
	/** Where any point near the tracks lands: the moves of the tracks around it, the nearest
	 *  counting by far the most — so a platform's edge stays against its own track. */
	const fieldAt = (x, z, y, vx, vz) => {
		const cx = Math.floor(x / GC), cz = Math.floor(z / GC);
		const near = new Map();
		for (let gx = cx - 2; gx <= cx + 2; gx++) for (let gz = cz - 2; gz <= cz + 2; gz++) {
			for (const j of cells.get(gx + "," + gz) || []) {
				if (Math.abs(qy[j] - y) > 5) continue;
				const d = (qx[j] - x) * (qx[j] - x) + (qz[j] - z) * (qz[j] - z);
				if (d > 28 * 28) continue;
				const o = near.get(qrail[j]);
				if (!o || d < o[0]) near.set(qrail[j], [d, j]);
			}
		}
		let sx = 0, sz = 0, sw = 0;
		for (const [d, j] of near.values()) { const w = 1 / (d * d + 1); sx += vx[j] * w; sz += vz[j] * w; sw += w; }
		return sw ? [x + sx / sw, z + sz / sw] : [x, z];
	};
	/** The outline of a set of floor rectangles: gaps up to 3 blocks (columns, stair heads) closed. */
	const outline = (rects) => {
		const Q = 2, PAD = 4, R = 3;
		let x0 = Infinity, z0 = Infinity, x1 = -Infinity, z1 = -Infinity;
		for (const r of rects) { x0 = Math.min(x0, r[0]); z0 = Math.min(z0, r[1]); x1 = Math.max(x1, r[2]); z1 = Math.max(z1, r[3]); }
		const W = Math.round((x1 - x0) * Q) + PAD * 2, H = Math.round((z1 - z0) * Q) + PAD * 2;
		if (!(W > 0 && H > 0) || W * H > 4e6) return [];
		let g = new Uint8Array(W * H);
		for (const r of rects) {
			const a = Math.round((r[0] - x0) * Q) + PAD, b = Math.round((r[2] - x0) * Q) + PAD;
			const c = Math.round((r[1] - z0) * Q) + PAD, d = Math.round((r[3] - z0) * Q) + PAD;
			for (let cz = c; cz < d; cz++) g.fill(1, cz * W + a, cz * W + b);
		}
		const morph = (src, grow) => {
			const pass = (inp, dx, dy) => {
				const out = new Uint8Array(W * H);
				for (let cz = 0; cz < H; cz++) for (let cx = 0; cx < W; cx++) {
					let v = grow ? 0 : 1;
					for (let k = -R; k <= R; k++) {
						const nx = cx + dx * k, nz = cz + dy * k;
						const c = nx >= 0 && nz >= 0 && nx < W && nz < H ? inp[nz * W + nx] : 0;
						if (grow ? c : !c) { v = grow ? 1 : 0; break; }
					}
					out[cz * W + cx] = v;
				}
				return out;
			};
			return pass(pass(src, 1, 0), 0, 1);
		};
		g = morph(morph(g, true), false);
		const at = (cx, cz) => cx >= 0 && cz >= 0 && cx < W && cz < H && g[cz * W + cx];
		const next = new Map(), key = (px, pz) => pz * (W + 1) + px;
		const edge = (ax, az, bx, bz) => { const k = key(ax, az); if (!next.has(k)) next.set(k, []); next.get(k).push([bx, bz]); };
		for (let cz = 0; cz < H; cz++) for (let cx = 0; cx < W; cx++) {
			if (!g[cz * W + cx]) continue;
			if (!at(cx, cz - 1)) edge(cx + 1, cz, cx, cz);
			if (!at(cx + 1, cz)) edge(cx + 1, cz + 1, cx + 1, cz);
			if (!at(cx, cz + 1)) edge(cx, cz + 1, cx + 1, cz + 1);
			if (!at(cx - 1, cz)) edge(cx, cz, cx, cz + 1);
		}
		const loops = [];
		for (const k0 of [...next.keys()]) {
			while (next.has(k0)) {
				const loop = [];
				let px = k0 % (W + 1), pz = Math.floor(k0 / (W + 1));
				for (let guard = 0; guard < 1e6; guard++) {
					const k = key(px, pz), list = next.get(k);
					if (!list) break;
					const [bx, bz] = list.pop();
					if (!list.length) next.delete(k);
					const n = loop.length;
					if (n > 1 && (loop[n - 1][0] - loop[n - 2][0]) * (bz - pz) === (loop[n - 1][1] - loop[n - 2][1]) * (bx - px)) loop.pop();   // straight on
					loop.push([px, pz]);
					px = bx; pz = bz;
					if (key(px, pz) === k0) break;
				}
				if (loop.length > 3) loops.push(loop.map((q) => [x0 + (q[0] - PAD) / Q, z0 + (q[1] - PAD) / Q]));
			}
		}
		return loops;
	};
	/** A world outline carried along with the tracks' move (edges cut up so they can bend). */
	const bend = (loop, y, vx, vz) => {
		const out = [];
		for (let i = 0; i < loop.length; i++) {
			const a = loop[i], b = loop[(i + 1) % loop.length];
			const n = Math.max(1, Math.ceil(Math.hypot(b[0] - a[0], b[1] - a[1]) / 3));
			for (let k = 0; k < n; k++) out.push(fieldAt(a[0] + (b[0] - a[0]) * k / n, a[1] + (b[1] - a[1]) * k / n, y, vx, vz));
		}
		let m = 0, far = -1;                          // a closed loop is thinned as two open halves
		for (let i = 1; i < out.length; i++) { const d = Math.hypot(out[i][0] - out[0][0], out[i][1] - out[0][1]); if (d > far) { far = d; m = i; } }
		return thin(out.slice(0, m + 1), 0.2).slice(0, -1).concat(thin(out.slice(m).concat([out[0]]), 0.2).slice(0, -1));
	};
	const shadow = (rails, geo) => rails.map((r) => ({ id: r.id, points: (geo.get(r.id) || []).map((p) => [p[0], 0, p[1]]) })).filter((r) => r.points.length > 1);

	const areas = state.stations.map((st) => ({ name: first(st.name), r: [st.bounds[0], st.bounds[2], st.bounds[3] + 1, st.bounds[5] + 1] }));
	for (const a of areas) a.rMain = grown(a.r);
	const areaOf = new Map(state.stations.map((st, i) => [st.id, areas[i]]));
	const plats = [];
	for (const r of state.rails.values()) {
		if (!r.platform) continue;
		const p = platformOfRail.get(r.id), line = lineOfRail(r);
		if (p && platformFloors.has(String(p.id))) continue;          // drawn as its real floor instead
		plats.push({ name: p ? (stationName.get(p.stationId) || "Station") + " – platform " + first(p.name) : "Platform",
			pts: geoInset.get(r.id) || [], ptsMain: geoMain.get(r.id) || [], hex: line ? tint(line.hex, 0.55) : LOOK.platform, line });
	}
	const platShapes = [];                           // real platform floors from the station scans
	{
		const railOfPlatform = new Map();
		for (const [rid, p] of platformOfRail) railOfPlatform.set(String(p.id), state.rails.get(rid));
		for (const p of state.platforms.values()) {
			const rects = platformFloors.get(String(p.id));
			if (!rects) continue;
			const rail = railOfPlatform.get(String(p.id)), line = rail ? lineOfRail(rail) : null;
			// the scan calls only the strip along the edge "platform"; the rest of the same floor
			// (the middle of an island, the back of a side platform) is paid area at that level
			const y = rects.map((r) => r[4]).sort((a, b) => a - b)[rects.length >> 1];
			let bx0 = Infinity, bz0 = Infinity, bx1 = -Infinity, bz1 = -Infinity;
			for (const r of rects) { bx0 = Math.min(bx0, r[0]); bz0 = Math.min(bz0, r[1]); bx1 = Math.max(bx1, r[2]); bz1 = Math.max(bz1, r[3]); }
			const long = bx1 - bx0 > bz1 - bz0, G = 7;                 // grow across the platform only
			const rest = (paidFloors.get(String(p.id)) || []).filter((f) => Math.abs(f[4] - y) <= 1
				&& f[0] >= bx0 - (long ? 0 : G) && f[2] <= bx1 + (long ? 0 : G) && f[1] >= bz0 - (long ? G : 0) && f[3] <= bz1 + (long ? G : 0));
			const loops = outline(rects.concat(rest));
			if (!loops.length) continue;
			platShapes.push({ name: (stationName.get(p.stationId) || "Station") + " – platform " + first(p.name), line,
				hex: line ? tint(line.hex, 0.55) : LOOK.platform,
				main: loops.map((l) => bend(l, y, mvX, mvZ)), inset: loops.map((l) => bend(l, y, inX, inZ)) });
		}
	}
	const groups = new Map();
	const groupOf = (name, order, style) => {
		let g = groups.get(name);
		if (!g) { g = { name, order, rails: [], style }; groups.set(name, g); }
		return g;
	};
	for (const r of state.rails.values()) {
		if (!r.points || r.points.length < 2) continue;
		const line = lineOfRail(r);
		if (r.siding) groupOf("Sidings & yards", 2e9, { stroke: LOOK.yard, thin: true }).rails.push(r);
		else if (line) groupOf(line.name, line.colorInt, { stroke: line.hex }).rails.push(r);
		else groupOf("No service", 1e9, { stroke: LOOK.unused, thin: true }).rails.push(r);
	}
	const ordered = [...groups.values()].sort((a, b) => b.order - a.order || (a.name < b.name ? -1 : 1));
	for (const g of ordered) {
		// stacked (lower-level) rails chain apart from the rest: they are drawn dashed
		const sets = (geo) => [false, true].flatMap((u) => chainRails(shadow(g.rails.filter((r) => isUnder.get(r.id) === u), geo)).map((c) => ({ pts: c.pts, under: u })));
		g.chains = sets(geoInset);
		g.chainsMain = sets(geoMain);
	}
	const numbers = [];
	for (const p of state.platforms.values()) {
		const label = first(p.name);
		if (label) numbers.push({ name: (stationName.get(p.stationId) || "Station") + " – platform " + label, x: p.mid[0], z: p.mid[2], main: moved(p.mid[0], p.mid[2]), label });
	}

	/* ---- insets: the busiest stations and the yards, drawn again enlarged ---- */
	const meet = (a, b) => a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1];
	const mids = [...state.rails.values()].filter((r) => r.points && r.points.length > 1).map((r) => {
		const a = r.points[0], b = r.points[r.points.length - 1];
		return { x: (a[0] + b[0]) / 2, z: (a[2] + b[2]) / 2, siding: !!r.siding };
	});
	const regions = [];
	const stationScore = state.stations.map((st) => {
		const r = [st.bounds[0] - 12, st.bounds[2] - 12, st.bounds[3] + 13, st.bounds[5] + 13];
		const rails = mids.filter((m) => m.x >= r[0] && m.x <= r[2] && m.z >= r[1] && m.z <= r[3]).length;
		return { name: first(st.name), r, rails, platforms: (st.platformIds || []).length };
	}).filter((c) => c.platforms >= 3 && c.rails >= 12).sort((a, b) => b.rails + b.platforms * 2 - (a.rails + a.platforms * 2));
	for (const c of stationScore) {
		if (regions.length >= 6) break;
		if (!regions.some((q) => meet(q.r, c.r))) regions.push({ name: c.name, r: c.r });
	}
	{   // yards: sidings that sit together
		const cellOf = (m) => Math.floor(m.x / 48) + "," + Math.floor(m.z / 48);
		const cells = new Map();
		for (const m of mids) if (m.siding) { const k = cellOf(m); if (!cells.has(k)) cells.set(k, []); cells.get(k).push(m); }
		const seen = new Set();
		const yards = [];
		for (const k of cells.keys()) {
			if (seen.has(k)) continue;
			const stack = [k], members = [];
			seen.add(k);
			while (stack.length) {
				const c = stack.pop();
				members.push(...cells.get(c));
				const [cx, cz] = c.split(",").map(Number);
				for (let dx = -1; dx <= 1; dx++) for (let dz = -1; dz <= 1; dz++) {
					const n = (cx + dx) + "," + (cz + dz);
					if (cells.has(n) && !seen.has(n)) { seen.add(n); stack.push(n); }
				}
			}
			if (members.length < 6) continue;
			const xs = members.map((m) => m.x), zs = members.map((m) => m.z);
			yards.push({ n: members.length, r: [Math.min(...xs) - 30, Math.min(...zs) - 30, Math.max(...xs) + 30, Math.max(...zs) + 30] });
		}
		yards.sort((a, b) => b.n - a.n);
		for (const y of yards) {
			if (regions.length >= 9) break;
			if (regions.some((q) => meet(q.r, y.r))) continue;
			const cx = (y.r[0] + y.r[2]) / 2, cz = (y.r[1] + y.r[3]) / 2;
			let near = null, nd = Infinity;
			for (const a of areas) { const d = Math.hypot((a.r[0] + a.r[2]) / 2 - cx, (a.r[1] + a.r[3]) / 2 - cz); if (d < nd) { nd = d; near = a; } }
			regions.push({ name: (near ? near.name + " " : "") + "yard", r: y.r });
		}
	}
	regions.forEach((q, i) => { q.tag = String.fromCharCode(65 + i); });

	/* ---- page: the map at one scale on the left, title + key + insets in a column on the right ---- */
	const spanX = Math.max(40, box.maxX - box.minX), spanZ = Math.max(40, box.maxZ - box.minZ);
	const S = Math.max(0.4, Math.min(2, 8000 / Math.max(spanX, spanZ)));     // points per block
	const M = 120;
	const mapW = spanX * S + M * 2;
	const X = (x) => (x - box.minX) * S + M, Z = (z) => (z - box.minZ) * S + M;
	const project = (x, z) => [X(x), Z(z)];
	const F = Math.max(13, Math.min(24, mapW / 380));          // body type
	const P = F * 2.4;
	const SBW = Math.max(F * 62, Math.min(mapW * 0.34, F * 110));
	const sx0 = mapW + P * 0.5;
	const worldName = first(state.dims && state.dims[state.dim] != null ? String(state.dims[state.dim]).split(/[/:]/).pop() : "") || "network";
	const doc = new AX.Doc({ width: mapW + SBW, height: spanZ * S + M * 2, title: "Track map – " + worldName });
	for (const name of ["Background", "Terrain", "Station areas", "Platforms", "Tracks", "Speed limits", "Signals",
		"Platform numbers", "Inset outlines", "Station labels", "Route bullets", "Insets", "Key"]) doc.layer([name]);
	doc.layer(["Speed limits"], { visible: false });
	doc.layer(["Signals"], { visible: false });
	const swLand = doc.swatch("Land", LOOK.paper);

	/* ---- terrain ---- */
	if (!demo) {
		step("Tracing water and parks…");
		const meta = await fetchJsonSafe(`${API}/satmeta?dimension=${state.dim}`);
		if (meta && meta.available && meta.mask && Array.isArray(meta.tiles) && meta.tiles.length) {
			const m = M / S;
			let terrain = null;
			try {
				terrain = await AX.traceTerrain({
					meta, bbox: [box.minX - m, box.minZ - m, box.maxX + m, box.maxZ + m], maxCells: 1000, minArea: 30, tolerance: 1.1,
					getMask: (tx, tz) => AX.loadImage(`${API}/sattile?dimension=${state.dim}&tx=${tx}&tz=${tz}&kind=mask`),
				});
			} catch (e) { terrain = null; }
			AX.addTerrain(doc, terrain, project, { water: LOOK.water, parks: LOOK.parks, snow: LOOK.snow });
		}
	}
	step("Drawing tracks…");

	/* ---- one drawing of the network: the whole map, or one clipped region enlarged ---- */
	// Tracks are drawn WIDER than true scale on the main sheet (a real track would be a hairline);
	// an inset is large enough to draw them near scale.
	const swPlat = doc.swatch("Platform", LOOK.platform);
	const swStation = doc.swatch("Station area", LOOK.station);
	for (const g of ordered) g.sw = doc.swatch(g.name, g.style.stroke);
	const clipSeg = (a, b, r) => {
		let t0 = 0, t1 = 1;
		const dx = b[0] - a[0], dy = b[1] - a[1];
		const p = [-dx, dx, -dy, dy], q = [a[0] - r[0], r[2] - a[0], a[1] - r[1], r[3] - a[1]];
		for (let i = 0; i < 4; i++) {
			if (p[i] === 0) { if (q[i] < 0) return null; continue; }
			const t = q[i] / p[i];
			if (p[i] < 0) { if (t > t1) return null; if (t > t0) t0 = t; } else { if (t < t0) return null; if (t < t1) t1 = t; }
		}
		return [[a[0] + dx * t0, a[1] + dy * t0], [a[0] + dx * t1, a[1] + dy * t1], t0 > 0, t1 < 1];
	};
	const clipLine = (pts, r) => {
		if (!r) return [pts];
		const out = [];
		let cur = null;
		for (let i = 1; i < pts.length; i++) {
			const s = clipSeg(pts[i - 1], pts[i], r);
			if (!s) { cur = null; continue; }
			if (!cur || s[2]) { cur = [s[0]]; out.push(cur); }
			cur.push(s[1]);
			if (s[3]) cur = null;
		}
		return out.filter((p) => p.length > 1);
	};
	const clipPoly = (pts, r) => {                 // Sutherland-Hodgman against a box
		if (!r) return pts;
		let out = pts;
		const cut = (inside, cross) => {
			const src = out; out = [];
			for (let i = 0; i < src.length; i++) {
				const a = src[i], b = src[(i + 1) % src.length], ia = inside(a), ib = inside(b);
				if (ia) out.push(a);
				if (ia !== ib) out.push(cross(a, b));
			}
		};
		const atX = (x) => (a, b) => [x, a[1] + (b[1] - a[1]) * (x - a[0]) / (b[0] - a[0])];
		const atZ = (z) => (a, b) => [a[0] + (b[0] - a[0]) * (z - a[1]) / (b[1] - a[1]), z];
		cut((q) => q[0] >= r[0], atX(r[0])); cut((q) => q[0] <= r[2], atX(r[2]));
		cut((q) => q[1] >= r[1], atZ(r[1])); cut((q) => q[1] <= r[3], atZ(r[3]));
		return out;
	};
	let trackPaths = 0;
	function drawNetwork(to, proj, k, clip, trackW) {
		for (const a of areas) {
			const r = clip ? [Math.max(a.r[0], clip[0]), Math.max(a.r[1], clip[1]), Math.min(a.r[2], clip[2]), Math.min(a.r[3], clip[3])] : a.rMain;
			if (r[2] <= r[0] || r[3] <= r[1]) continue;
			const [x, y] = proj(r[0], r[1]);
			AX.Doc.rect(to.areas, a.name, x, y, (r[2] - r[0]) * k, (r[3] - r[1]) * k,
				{ fill: LOOK.station, fillSwatch: swStation, stroke: LOOK.stationEdge, width: 0.6 }, clip ? 0 : Math.min(5, 3 * k));
		}
		for (const p of plats) {
			for (const piece of clipLine(clip ? p.pts : p.ptsMain, clip)) {
				AX.Doc.polyline(to.plats, p.name, piece.map((q) => proj(q[0], q[1])),
					{ stroke: p.hex, strokeSwatch: p.line ? null : swPlat, width: trackW * 3.1, cap: "butt", join: "round" });
			}
		}
		for (const s of platShapes) {
			const subs = [];
			for (const loop of clip ? s.inset : s.main) {
				const c = clipPoly(loop, clip);
				if (c.length > 2) subs.push({ pts: c.map((q) => proj(q[0], q[1])), closed: true });
			}
			if (subs.length) AX.Doc.path(to.plats, s.name, subs, { fill: s.hex, fillSwatch: s.line ? null : swPlat, stroke: LOOK.stationEdge, width: 0.5, join: "round" });
		}
		for (const g of ordered) {
			const target = to.tracks(g.name);
			let i = 0;
			for (const chain of clip ? g.chains : g.chainsMain) {
				for (const piece of clipLine(chain.pts, clip)) {
					const w = trackW * (g.style.thin ? 0.7 : 1);
					AX.Doc.polyline(target, g.name + (chain.under ? " lower-level track " : " track ") + (++i), piece.map((q) => proj(q[0], q[1])),
						{ stroke: g.style.stroke, strokeSwatch: g.sw, width: chain.under ? w * 0.85 : w, cap: clip || chain.under ? "butt" : "round", join: "round",
							dash: chain.under ? [w * 2.4, w * 1.3] : null });
					if (!clip) trackPaths++;
				}
			}
		}
		const numSize = Math.max(5.5, Math.min(13, 1.9 * k * (clip ? 1 : 2.4)));
		for (const n of numbers) {
			if (clip && (n.x < clip[0] || n.x > clip[2] || n.z < clip[1] || n.z > clip[3])) continue;
			const [x, y] = clip ? proj(n.x, n.z) : proj(n.main[0], n.main[1]);
			AX.Doc.text(to.numbers, n.name, x, y + numSize * 0.36, n.label, { size: numSize, weight: 700, align: "center", fill: "#111111" });
		}
	}
	const mainW = Math.max(2.2, Math.min(3.2, 2.5 * S));
	drawNetwork({
		areas: doc.layer(["Station areas"]), plats: doc.layer(["Platforms"]),
		tracks: (name) => doc.layer(["Tracks", name]), numbers: doc.layer(["Platform numbers"]),
	}, project, S, null, mainW);

	/* ---- speed limits (hidden): the canvas's speed colours, one sublayer per limit ---- */
	const bySpeed = new Map();
	for (const r of state.rails.values()) {
		if (r.platform || r.siding || !r.points || r.points.length < 2) continue;
		const kmh = Math.max(r.speedA || 0, r.speedB || 0);
		if (!bySpeed.has(kmh)) bySpeed.set(kmh, []);
		bySpeed.get(kmh).push(r);
	}
	for (const kmh of [...bySpeed.keys()].sort((a, b) => a - b)) {
		const layer = doc.layer(["Speed limits", kmh + " km/h"]);
		const colour = typeof speedColor === "function" ? AX.normHex(speedColor(kmh)) || "#5b6981" : "#5b6981";
		chainRails(shadow(bySpeed.get(kmh), geoMain)).forEach((c, i) => {
			AX.Doc.polyline(layer, kmh + " km/h " + (i + 1), c.pts.map((q) => project(q[0], q[1])),
				{ stroke: colour, width: mainW, cap: "round", join: "round" });
		});
	}
	const sigLayer = doc.layer(["Signals"]);
	(state.signalGroups || []).forEach((sg, i) => {
		AX.Doc.circle(sigLayer, "Signal block " + (i + 1), ...project(...moved(sg.x, sg.z)), 3, { fill: "#46c46e", stroke: "#111111", width: 0.5 });
	});

	/* ---- inset outlines on the map ---- */
	const measure = document.createElement("canvas").getContext("2d");
	const FONT = '"Helvetica Neue", Helvetica, Arial, sans-serif';
	const textW = (t, size, weight) => { measure.font = (weight || 700) + " " + size.toFixed(1) + "px " + FONT; return measure.measureText(t).width; };
	const placed = [];                                   // label boxes on the map, page points
	const outlineLayer = doc.layer(["Inset outlines"]);
	for (const q of regions) {
		const rm = grown(q.r);
		const [x, y] = project(rm[0], rm[1]);
		const w = (rm[2] - rm[0]) * S, h = (rm[3] - rm[1]) * S;
		const grp = AX.Doc.group(outlineLayer, "Inset " + q.tag + " – " + q.name);
		AX.Doc.rect(grp, "Outline", x, y, w, h, { stroke: "#111111", width: 1.4, dash: [6, 4] }, 4);
		const t = F * 1.15;
		AX.Doc.rect(grp, "Tag", x, y - t, t, t, { fill: "#111111" });
		AX.Doc.text(grp, "Tag letter", x + t / 2, y - t * 0.24, q.tag, { size: t * 0.72, weight: 700, align: "center", fill: "#ffffff" });
		placed.push([x, y - t, x + t, y]);
	}

	/* ---- station names + bullets: beside the station, off the tracks, never on each other ---- */
	const CELL = 40, grid = new Map();
	for (const g of ordered) for (const { pts: chain } of g.chainsMain) {
		for (let i = 1; i < chain.length; i++) {
			const a = project(chain[i - 1][0], chain[i - 1][1]), b = project(chain[i][0], chain[i][1]);
			const n = Math.max(1, Math.ceil(Math.hypot(b[0] - a[0], b[1] - a[1]) / 6));
			for (let j = 0; j <= n; j++) {
				const px = a[0] + (b[0] - a[0]) * j / n, py = a[1] + (b[1] - a[1]) * j / n;
				const key = Math.floor(px / CELL) + "," + Math.floor(py / CELL);
				let arr = grid.get(key);
				if (!arr) { arr = []; grid.set(key, arr); }
				arr.push(px, py);
			}
		}
	}
	const trackHits = (bx) => {
		let n = 0;
		for (let cx = Math.floor((bx[0] - 3) / CELL); cx <= Math.floor((bx[2] + 3) / CELL); cx++) {
			for (let cy = Math.floor((bx[1] - 3) / CELL); cy <= Math.floor((bx[3] + 3) / CELL); cy++) {
				const arr = grid.get(cx + "," + cy);
				if (!arr) continue;
				for (let i = 0; i < arr.length; i += 2) if (arr[i] >= bx[0] - 3 && arr[i] <= bx[2] + 3 && arr[i + 1] >= bx[1] - 3 && arr[i + 1] <= bx[3] + 3) n++;
			}
		}
		return n;
	};
	const labelLayer = doc.layer(["Station labels"]);
	const bulletLayer = doc.layer(["Route bullets"]);
	const size = Math.max(13, Math.min(22, F * 0.95));
	const R = size * 0.48, pillSize = size * 0.62;
	const linesAt = (st) => {
		const here = new Map();
		for (const pid of st.platformIds || []) {
			const p = state.platforms.get(pid);
			for (const rid of (p && p.routeIds) || []) {
				const line = lineOfRoute.get(String(rid));
				if (line) here.set(line.hex, line);
			}
		}
		return [...here.values()].sort((x, y) => x.colorInt - y.colorInt);
	};
	/** Bullets (or a name pill) of some lines from (x, cy); returns the width used. `dry` only measures. */
	const drawMarks = (parent, owner, list, x, cy, r, dry) => {
		let bx = x;
		for (const line of list) {
			const sw = doc.swatchFor(line.hex);
			if (line.marks.length) {
				for (const label of line.marks.slice(0, 4)) {
					if (!dry) {
						const grp = AX.Doc.group(parent, "Bullet " + label + (owner ? " – " + owner : ""));
						AX.Doc.circle(grp, "", bx + r, cy, r, { fill: line.hex, fillSwatch: sw });
						const fs = r * (label.length > 1 ? 1.05 : 1.3);
						AX.Doc.text(grp, "", bx + r, cy + fs * 0.36, label, { size: fs, weight: 700, align: "center", fill: inkOn(line.hex) });
					}
					bx += r * 2.2;
				}
			} else {
				const ps = r * 1.3, w = textW(line.pill, ps, 700) + ps * 1.1;
				if (!dry) {
					const grp = AX.Doc.group(parent, "Pill " + line.pill + (owner ? " – " + owner : ""));
					AX.Doc.rect(grp, "", bx, cy - r, w, r * 2, { fill: line.hex, fillSwatch: sw }, r);
					AX.Doc.text(grp, "", bx + w / 2, cy + ps * 0.36, line.pill, { size: ps, weight: 700, align: "center", fill: inkOn(line.hex) });
				}
				bx += w + r * 0.3;
			}
		}
		return bx - x;
	};
	const byImportance = state.stations.slice().sort((a, b) => (b.platformIds || []).length - (a.platformIds || []).length);
	for (const st of byImportance) {
		const name = first(st.name);
		const here = linesAt(st);
		const tw = textW(name, size, 700);
		const mw = here.length ? drawMarks(null, "", here, 0, 0, R, true) : 0;
		const bw = Math.max(tw, mw), bh = size * 1.1 + (mw ? R * 2 + size * 0.2 : 0);
		const rm = areaOf.get(st.id).rMain;
		const a = [X(rm[0]), Z(rm[1]), X(rm[2]), Z(rm[3])];
		const cx = (a[0] + a[2]) / 2, cy = (a[1] + a[3]) / 2, gap = size * 0.35;
		let best = null;
		for (let ring = 0; ring < 6 && !(best && best.cost < 4); ring++) {
			const g = gap + ring * size * 0.9;
			const cands = [
				[cx - bw / 2, a[1] - g - bh, "center", 0], [cx - bw / 2, a[3] + g, "center", 1],
				[a[2] + g, cy - bh / 2, "left", 1.5], [a[0] - g - bw, cy - bh / 2, "right", 2],
				[a[2] + g, a[1] - g - bh, "left", 2.5], [a[0] - g - bw, a[1] - g - bh, "right", 2.5],
				[a[2] + g, a[3] + g, "left", 3], [a[0] - g - bw, a[3] + g, "right", 3],
			];
			for (const [x0, y0, align, pref] of cands) {
				const bx = [x0 - 3, y0 - 2, x0 + bw + 3, y0 + bh + 2];
				let hard = bx[0] < 4 || bx[1] < 4 || bx[2] > mapW - 4 || bx[3] > doc.height - 4 ? 1 : 0;
				for (const p of placed) if (meet(bx, p)) hard++;
				const cost = hard * 1000 + trackHits(bx) * 2 + pref + ring * 5;
				if (!best || cost < best.cost) best = { cost, bx, x0, y0, align };
			}
		}
		placed.push(best.bx);
		const edge = (w) => best.align === "left" ? best.x0 : best.align === "right" ? best.x0 + bw - w : best.x0 + (bw - w) / 2;
		AX.Doc.text(labelLayer, name, edge(tw), best.y0 + size * 0.86, name, { size, weight: 700, align: "left", fill: LOOK.ink });
		if (mw) drawMarks(bulletLayer, name, here, edge(mw), best.y0 + size * 1.3 + R, R, false);
	}

	/* ---- the column: title, key, insets ---- */
	const keyLayer = doc.layer(["Key"]);
	let top = M * 0.7;
	AX.Doc.text(keyLayer, "Title", sx0, top + F * 3.2, "TRACK MAP", { size: F * 4, weight: 700, fill: "#111111" });
	top += F * 4.4;
	AX.Doc.text(keyLayer, "Subtitle", sx0, top + F * 1.2, worldName.charAt(0).toUpperCase() + worldName.slice(1) + " · every track where it runs",
		{ size: F * 1.2, weight: 400, fill: "#444444" });
	top += F * 3;
	const colW = SBW - P * 1.5;
	const key = AX.Doc.group(keyLayer, "Key");
	const keyLines = [...lines.values()].filter((l) => groups.has(l.name)).sort((a, b) => a.name.localeCompare(b.name, undefined, { numeric: true }));
	const rowH = F * 1.9, half = colW / 2, kCols = keyLines.length > 8 ? 2 : 1, perCol = Math.ceil(keyLines.length / kCols);
	const extras = [
		{ kind: "unused", text: "Track with no scheduled service" }, { kind: "yard", text: "Siding / yard track" },
		{ kind: "platform", text: "Platform (in its line's colour)" }, { kind: "station", text: "Station area" },
		{ kind: "inset", text: "Enlarged in an inset" }, { kind: "under", text: "Track under another (moved aside)" },
	];
	const keyH = F * 2.6 + perCol * rowH + F * 0.8 + Math.ceil(extras.length / 2) * rowH + F * 6.2;
	AX.Doc.rect(key, "Key box", sx0, top, colW, keyH, { fill: "#ffffff", stroke: "#111111", width: Math.max(1.5, F * 0.14) });
	AX.Doc.rect(key, "Key header", sx0, top, colW, F * 2.3, { fill: "#111111" });
	AX.Doc.text(key, "Key heading", sx0 + F, top + F * 1.62, "Key", { size: F * 1.45, weight: 700, fill: "#ffffff" });
	let ky = top + F * 2.6 + F * 0.4;
	const sample = (parent, x, y, style) => AX.Doc.polyline(parent, "", [[x, y], [x + F * 2.6, y]], Object.assign({ cap: "butt" }, style));
	keyLines.forEach((line, i) => {
		const x = sx0 + F + Math.floor(i / perCol) * (colW / kCols), y = ky + (i % perCol) * rowH + rowH / 2;
		const row = AX.Doc.group(key, line.name);
		const sw = doc.swatchFor(line.hex);
		sample(row, x, y - mainW * 0.9, { stroke: line.hex, strokeSwatch: sw, width: mainW });
		sample(row, x, y + mainW * 0.9, { stroke: line.hex, strokeSwatch: sw, width: mainW });
		const used = drawMarks(row, "", [line], x + F * 3.1, y, F * 0.6, false);
		AX.Doc.text(row, "", x + F * 3.5 + used, y + F * 0.35, line.display, { size: F, weight: 400, fill: "#111111" });
	});
	ky += perCol * rowH + F * 0.4;
	AX.Doc.polyline(key, "Rule", [[sx0 + F, ky], [sx0 + colW - F, ky]], { stroke: "#111111", width: Math.max(0.75, F * 0.07) });
	ky += F * 0.4;
	extras.forEach((ex, i) => {
		const x = sx0 + F + (i % 2) * half, y = ky + Math.floor(i / 2) * rowH + rowH / 2;
		const row = AX.Doc.group(key, ex.text);
		if (ex.kind === "unused") sample(row, x, y, { stroke: LOOK.unused, width: mainW * 0.7 });
		else if (ex.kind === "under") sample(row, x, y, { stroke: "#444444", width: mainW * 0.85, dash: [mainW * 2.4, mainW * 1.3] });
		else if (ex.kind === "yard") sample(row, x, y, { stroke: LOOK.yard, width: mainW * 0.7 });
		else if (ex.kind === "platform") { AX.Doc.rect(row, "", x, y + mainW * 0.9, F * 2.6, mainW * 2.6, { fill: LOOK.platform, stroke: LOOK.stationEdge, width: 0.5 }); sample(row, x, y, { stroke: "#444444", width: mainW }); }
		else if (ex.kind === "station") AX.Doc.rect(row, "", x, y - F * 0.55, F * 2.6, F * 1.1, { fill: LOOK.station, stroke: LOOK.stationEdge, width: 0.6 }, 3);
		else AX.Doc.rect(row, "", x, y - F * 0.55, F * 2.6, F * 1.1, { stroke: "#111111", width: 1.4, dash: [6, 4] }, 3);
		AX.Doc.text(row, "", x + F * 3.3, y + F * 0.33, ex.text, { size: F * 0.9, weight: 400, fill: "#111111" });
	});
	ky += Math.ceil(extras.length / 2) * rowH + F * 0.9;
	{   // scale bar: a round number of blocks
		const want = colW * 0.35 / S;
		const blocks = [50, 100, 200, 250, 500, 1000, 2000].reduce((b, v) => Math.abs(v - want) < Math.abs(b - want) ? v : b, 50);
		const bar = AX.Doc.group(key, "Scale bar");
		const x = sx0 + F, len = blocks * S;
		AX.Doc.polyline(bar, "", [[x, ky + F * 0.4], [x, ky + F], [x + len, ky + F], [x + len, ky + F * 0.4]], { stroke: "#111111", width: 1.2, cap: "butt", join: "miter" });
		AX.Doc.polyline(bar, "", [[x + len / 2, ky + F * 0.65], [x + len / 2, ky + F]], { stroke: "#111111", width: 1.2, cap: "butt" });
		AX.Doc.text(bar, "", x + len + F * 0.6, ky + F * 1.05, blocks + " blocks (map)", { size: F * 0.9, weight: 400, fill: "#111111" });
		AX.Doc.text(key, "Note", x, ky + F * 3, "On the map, tracks side by side are drawn " + SPREAD + "x further apart than they are; the insets keep the true spacing.",
			{ size: F * 0.75, weight: 400, fill: "#555555" });
		AX.Doc.text(key, "Note 2", x, ky + F * 4.1, "Signals and speed limits are on hidden layers.", { size: F * 0.75, weight: 400, fill: "#555555" });
	}
	top += keyH + P;

	/* ---- insets, two to a row, each as large as its cell allows ---- */
	const insetLayer = doc.layer(["Insets"]);
	const gapI = F * 1.6, cellW = (colW - gapI) / 2, heights = [top, top];
	for (const q of regions) {
		const rw = q.r[2] - q.r[0], rh = q.r[3] - q.r[1];
		const wide = rw > rh * 1.9;                       // a long yard takes the full column width
		const boxW = wide ? colW : cellW;
		const k = Math.min(boxW / rw, cellW * 1.25 / rh, S * 9);
		const w = rw * k, h = rh * k;
		const col = wide ? 0 : heights[0] <= heights[1] ? 0 : 1;
		const y0 = (wide ? Math.max(heights[0], heights[1]) : heights[col]) + F * 1.9;
		const x0 = sx0 + col * (cellW + gapI);
		const layer = doc.layer(["Insets", q.tag + " · " + q.name]);
		const proj = (x, z) => [x0 + (x - q.r[0]) * k, y0 + (z - q.r[1]) * k];
		const t = F * 1.3;
		const head = AX.Doc.group(layer, "Heading");
		AX.Doc.rect(head, "Tag", x0, y0 - t - F * 0.3, t, t, { fill: "#111111" });
		AX.Doc.text(head, "Tag letter", x0 + t / 2, y0 - F * 0.3 - t * 0.24, q.tag, { size: t * 0.72, weight: 700, align: "center", fill: "#ffffff" });
		AX.Doc.text(head, "Name", x0 + t + F * 0.5, y0 - F * 0.3 - t * 0.2, q.name, { size: F * 1.15, weight: 700, fill: "#111111" });
		const mag = (k / S >= 10 ? Math.round(k / S) : (k / S).toFixed(1)) + "x larger";
		AX.Doc.text(head, "Enlargement", x0 + t + F * 0.5 + textW(q.name, F * 1.15, 700) + F * 0.6, y0 - F * 0.3 - t * 0.2, mag, { size: F * 0.9, weight: 400, fill: "#555555" });
		AX.Doc.rect(AX.Doc.group(layer, "Ground"), "Land", x0, y0, w, h, { fill: LOOK.paper, fillSwatch: swLand });
		const tracks = AX.Doc.group(layer, "Tracks");
		const to = { areas: AX.Doc.group(layer, "Station areas"), plats: AX.Doc.group(layer, "Platforms"), tracks: () => tracks, numbers: null };
		layer.children.splice(layer.children.indexOf(tracks), 1);        // tracks go above areas and platforms
		layer.children.push(tracks);
		to.numbers = AX.Doc.group(layer, "Platform numbers");
		drawNetwork(to, proj, k, q.r, Math.max(2, Math.min(4.2, k * 0.55)));
		AX.Doc.rect(AX.Doc.group(layer, "Frame"), "Frame", x0, y0, w, h, { stroke: "#111111", width: Math.max(1.5, F * 0.12) });
		const bottom = y0 + h + F * 0.6;
		if (wide) { heights[0] = bottom; heights[1] = bottom; } else heights[col] = bottom;
	}
	doc.height = Math.max(doc.height, Math.max(heights[0], heights[1]) + M * 0.6);
	AX.Doc.rect(doc.layer(["Background"]), "Land", 0, 0, doc.width, doc.height, { fill: LOOK.paper, fillSwatch: swLand });

	doc.children = doc.children.filter((l) => l.children.length);
	doc.scale = S;
	doc.trackPaths = trackPaths;
	doc.insets = regions.map((q) => q.tag + " " + q.name);
	return doc;
}

let busy = false;
async function saveTrackMap(format) {
	if (busy) return;
	const btn = document.getElementById("aiBtn");
	const idle = btn ? btn.textContent : "";
	const say = (t) => { if (btn) btn.textContent = t; };
	busy = true;
	try {
		const doc = await buildTrackDocument(say);
		if (!doc) { say("No network yet"); return; }
		const stem = "track-map";
		if (format === "svg") AX.download(stem + ".svg", doc.toSVG(), "image/svg+xml");
		else AX.download(stem + ".ai", doc.toAI(), "application/postscript");
		say("Saved ✓");
	} catch (e) {
		say("Could not save");
		if (typeof console !== "undefined") console.error(e);
	} finally {
		busy = false;
		setTimeout(() => say(idle || "Save .ai"), 2500);
	}
}

const btn = document.getElementById("aiBtn");
if (btn) btn.onclick = (ev) => saveTrackMap(ev && ev.altKey ? "svg" : "ai");
window.buildTrackDocument = buildTrackDocument;
window.saveTrackMap = saveTrackMap;
})();
