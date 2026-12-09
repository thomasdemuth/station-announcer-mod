/* Map+ "Straighten lines" harness: runs dispatch/map.js in a node vm with a stub DOM.
 *
 *   node tools/mapplus_test/straighten.mjs            demo city (?demo=1)
 *   node tools/mapplus_test/straighten.mjs --real     + the saved offline copy in run/mapdev/offline.js
 *
 * Asserts, with the pref ON: every leg of every straightened ribbon runs at a 45-degree
 * multiple (a single-leg chord may be up to OCT_STRAIGHT_DEG off), the ends sit on the
 * station parts, the real centreline strays no further than the threshold, overlapping
 * ribbons keep their lanes apart, trains ride the drawn line; with the pref OFF: the
 * geometry is exactly the unstraightened one. */
import { readFileSync, existsSync } from "node:fs";
import vm from "node:vm";
import { fileURLToPath } from "node:url";

const ROOT = fileURLToPath(new URL("../../", import.meta.url));
const SRC = readFileSync(ROOT + "src/main/resources/assets/station_announcer/dispatch/map.js", "utf8");
const REAL = process.argv.includes("--real");
const VERBOSE = process.argv.includes("-v");

function makeContext(search) {
	const fakeCtx = () => new Proxy({}, {
		get(t, k) {
			if (k === "measureText") return (s) => ({ width: String(s).length * 7 });
			if (k in t) return t[k];
			return () => {};
		},
		set(t, k, v) { t[k] = v; return true; },
		has() { return true; },
	});
	class El {
		constructor(id) {
			this.id = id; this.style = {}; this.dataset = {}; this.value = "";
			this.textContent = ""; this.innerHTML = ""; this.children = [];
			this.clientWidth = 1600; this.clientHeight = 1000; this.width = 1600; this.height = 1000;
			const set = new Set();
			this.classList = {
				add: (...c) => c.forEach((x) => set.add(x)), remove: (...c) => c.forEach((x) => set.delete(x)),
				toggle: (c, on) => { (on === undefined ? !set.has(c) : on) ? set.add(c) : set.delete(c); },
				contains: (c) => set.has(c),
			};
		}
		getContext() { return fakeCtx(); }
		addEventListener() {} removeEventListener() {} setPointerCapture() {} focus() {} remove() {}
		setAttribute() {} removeAttribute() {} getAttribute() { return null; }
		getBoundingClientRect() { return { left: 0, top: 0, width: 1600, height: 1000 }; }
		querySelector() { return new El("q"); }
		querySelectorAll() { return []; }
		appendChild(c) { this.children.push(c); return c; }
		contains() { return false; }
	}
	const els = new Map();
	const doc = {
		getElementById: (id) => { if (!els.has(id)) els.set(id, new El(id)); return els.get(id); },
		createElement: (t) => new El(t), querySelector: () => new El("q"), querySelectorAll: () => [],
		addEventListener: () => {}, body: new El("body"), documentElement: new El("html"), hidden: false,
	};
	const store = new Map();
	const ctx = {
		console, document: doc,
		window: { innerWidth: 1600, innerHeight: 1000, devicePixelRatio: 1, addEventListener() {}, matchMedia: () => ({ matches: false, addEventListener() {} }) },
		location: { search, protocol: "http:", host: "localhost", origin: "http://localhost", pathname: "/map.html", href: "http://localhost/map.html" + search },
		navigator: { userAgent: "node" },
		localStorage: { getItem: (k) => (store.has(k) ? store.get(k) : null), setItem: (k, v) => { store.set(k, String(v)); }, removeItem: (k) => { store.delete(k); } },
		Image: class { set src(v) { this._src = v; } get complete() { return false; } },
		Path2D: class { constructor(d) { this.d = d; } },
		EventSource: class { close() {} },
		requestAnimationFrame: () => 0, setInterval: () => 0, setTimeout: () => 0, clearTimeout: () => {}, clearInterval: () => {},
		performance: { now: () => Date.now() },
		fetch: () => Promise.reject(new Error("no network in harness")),
		URLSearchParams, URL, Date, Math, JSON, Map, Set, WeakMap, Promise, Object, Array, String, Number, Infinity, NaN, isNaN, parseInt, parseFloat, Error,
	};
	ctx.globalThis = ctx;
	vm.createContext(ctx);
	vm.runInContext(SRC, ctx, { filename: "map.js" });
	return (expr) => vm.runInContext(expr, ctx);
}

let fails = 0;
function check(name, cond, extra) {
	if (!cond) fails++;
	console.log((cond ? "PASS  " : "FAIL  ") + name + (extra !== undefined ? "   " + extra : ""));
}

/** Everything the assertions need, computed inside the vm for the current geometry. */
const SNAPSHOT = `(() => {
	const out = [];
	for (const s of state.ribbons) {
		const ca = partCentroid(s.partA), cb = partCentroid(s.partB);
		out.push({
			id: s.id, hex: s.hex, len: s.len, octi: s.octi ? s.octi.map((p) => p.slice()) : null,
			draw: s.drawPts.map((p) => p.slice()), raw: (s.rawDraw || s.drawPts).map((p) => p.slice()),
			pts: s.pts.map((p) => p.slice()), slots: s.slots.slice(), offSign: s.offSign, refId: s.refId || null,
			ca, cb, partA: s.partA, partB: s.partB,
		});
	}
	return JSON.stringify(out);
})()`;

function dist(a, b) { return Math.hypot(a[0] - b[0], a[1] - b[1]); }
function pointSeg(p, a, b) {
	const vx = b[0] - a[0], vz = b[1] - a[1], l2 = vx * vx + vz * vz;
	const t = l2 < 1e-12 ? 0 : Math.max(0, Math.min(1, ((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2));
	return Math.hypot(p[0] - a[0] - vx * t, p[1] - a[1] - vz * t);
}
function pointPoly(p, pts) { let b = Infinity; for (let i = 1; i < pts.length; i++) b = Math.min(b, pointSeg(p, pts[i - 1], pts[i])); return b; }
function segCross(a, b, c, d) {
	const o = (p, q, r) => (q[0] - p[0]) * (r[1] - p[1]) - (q[1] - p[1]) * (r[0] - p[0]);
	const o1 = o(a, b, c), o2 = o(a, b, d), o3 = o(c, d, a), o4 = o(c, d, b);
	return o1 * o2 < -1e-9 && o3 * o4 < -1e-9;
}
/** Proper crossings between ribbons of different colours (interior only). */
function crossings(ribs, key) {
	let n = 0;
	for (let i = 0; i < ribs.length; i++) for (let j = i + 1; j < ribs.length; j++) {
		const a = ribs[i], b = ribs[j];
		if (a.hex === b.hex) continue;
		const pa = a[key], pb = b[key];
		let hit = false;
		for (let x = 1; x < pa.length && !hit; x++) for (let y = 1; y < pb.length; y++) {
			if (segCross(pa[x - 1], pa[x], pb[y - 1], pb[y])) { hit = true; break; }
		}
		if (hit) n++;
	}
	return n;
}

function suite(label, run) {
	console.log("\n== " + label + " ==");
	const straightDeg = run("OCT_STRAIGHT_DEG");
	check("pref defaults to straightened", run("state.prefs.rawLines") === false);
	const on = JSON.parse(run(SNAPSHOT));
	run("setStraightenLines(false)");
	check("pref stored when switched off", JSON.parse(run("localStorage.getItem(PREFS_KEY)")).rawLines === true);
	const off = JSON.parse(run(SNAPSHOT));
	// the old pipeline, reached without the new code path at all
	run("globalThis.__keep = straightenSegments; straightenSegments = function () { throw new Error('straighten ran with the pref off'); }");
	let threw = false;
	try { run("prepareGeometry()"); } catch (e) { threw = true; }
	const off2 = JSON.parse(run(SNAPSHOT));
	run("straightenSegments = globalThis.__keep");
	check("pref OFF never enters the straightener", !threw);
	check("pref OFF: no ribbon is straightened", off.every((s) => !s.octi));
	check("pref OFF: draw geometry is uniform resample of old pipeline (stable across rebuilds)",
		JSON.stringify(off.map((s) => [s.id, s.draw, s.slots])) === JSON.stringify(off2.map((s) => [s.id, s.draw, s.slots])));
	// ON's remembered raw geometry is exactly what OFF draws
	const offById = new Map(off.map((s) => [s.id, s]));
	let rawSame = on.length === off.length;
	for (const s of on) { const o = offById.get(s.id); if (!o || JSON.stringify(o.draw) !== JSON.stringify(s.raw)) rawSame = false; }
	check("pref ON keeps the old geometry as rawDraw, identical to pref OFF", rawSame, on.length + " ribbons");

	const done = on.filter((s) => s.octi);
	check("ribbons straightened", done.length === on.length, done.length + " / " + on.length);

	let worstAng = 0, worstStraight = 0, badAng = [], endErr = 0, worstDev = 0, devOver = [], legs = 0, bends = 0, tiny = 0;
	for (const s of done) {
		const c = s.octi;
		for (let i = 1; i < c.length; i++) {
			const a = Math.atan2(c[i][1] - c[i - 1][1], c[i][0] - c[i - 1][0]) * 180 / Math.PI;
			const offDeg = Math.abs(a / 45 - Math.round(a / 45)) * 45;
			legs++;
			if (dist(c[i], c[i - 1]) < 1.5 && i < c.length - 1) tiny++;      // (a short jog under the far dot is allowed)
			if (c.length === 2) { worstStraight = Math.max(worstStraight, offDeg); if (offDeg > straightDeg + 0.01) badAng.push(s.id); }
			else { worstAng = Math.max(worstAng, offDeg); if (offDeg > 1) badAng.push(s.id + " leg " + i + " " + offDeg.toFixed(2)); }
		}
		bends += c.length - 2;
		endErr = Math.max(endErr, dist(c[0], s.raw[0]), dist(c[c.length - 1], s.raw[s.raw.length - 1]),
			dist(s.draw[0], s.raw[0]), dist(s.draw[s.draw.length - 1], s.raw[s.raw.length - 1]));
		if (s.ca) endErr = Math.max(endErr, Math.min(dist(c[0], s.ca), dist(c[0], s.cb)));
		let dev = 0;
		for (const p of s.raw) dev = Math.max(dev, pointPoly(p, c));
		worstDev = Math.max(worstDev, dev);
		const lim = Math.max(14, Math.min(36, s.len * 0.12)) * 1.5;
		if (dev > lim + 1e-6) devOver.push(s.id + " " + dev.toFixed(1) + " > " + lim.toFixed(1));
	}
	check("multi-leg ribbons: every leg within 1 deg of a 45 multiple", worstAng <= 1 && !badAng.length,
		"worst " + worstAng.toFixed(3) + " deg over " + legs + " legs" + (badAng.length ? "  " + badAng.slice(0, 4).join("; ") : ""));
	check("single-leg ribbons within OCT_STRAIGHT_DEG", worstStraight <= straightDeg + 0.01, "worst " + worstStraight.toFixed(2) + " deg");
	check("ends stay on the station parts", endErr < 1e-6, "max error " + endErr.toExponential(2));
	check("deviation from the real centreline under 1.5 x octDevMax", !devOver.length,
		"worst " + worstDev.toFixed(1) + " blocks" + (devOver.length ? "  " + devOver.slice(0, 4).join("; ") : ""));
	check("no unreadably short legs", tiny === 0, tiny);
	console.log("      bends: " + bends + " over " + done.length + " ribbons (" + (bends / Math.max(1, done.length)).toFixed(2) + " each)");

	// lanes: two ribbons of different colours drawn on the same world geometry must sit in
	// different slots (>= 0.9 apart), measured at draw points that coincide
	const lanesOf = (onMode) => JSON.parse(run(`(() => {
		setStraightenLines(${onMode});
		const bad = [];
		let pairs = 0;
		const R = state.ribbons;
		for (let i = 0; i < R.length; i++) for (let j = i + 1; j < R.length; j++) {
			const a = R[i], b = R[j];
			if (a.hex === b.hex) continue;
			const bb = a.drawBbox, cc = b.drawBbox;
			if (bb[2] < cc[0] - 2 || cc[2] < bb[0] - 2 || bb[3] < cc[1] - 2 || cc[3] < bb[1] - 2) continue;
			const cumB = arcTable(b.drawPts);
			for (let k = 3; k < a.drawPts.length - 3; k++) {
				const p = a.drawPts[k];
				const near = paramOfNearest(p, b.drawPts, cumB);
				if (near.dist > 1.5) continue;
				// parallel there?
				const ta = [a.drawPts[k + 1][0] - a.drawPts[k - 1][0], a.drawPts[k + 1][1] - a.drawPts[k - 1][1]];
				const tb = tangentAtArc(b.drawPts, cumB, near.at);
				const la = Math.hypot(ta[0], ta[1]) || 1;
				if (Math.abs((ta[0] * tb[0] + ta[1] * tb[1]) / la) < 0.9) continue;
				// b's slot at that arc position
				let idx = 1; while (idx < cumB.length - 1 && cumB[idx] < near.at) idx++;
				if (idx < 3 || idx > b.drawPts.length - 4) continue;
				const f = (near.at - cumB[idx - 1]) / ((cumB[idx] - cumB[idx - 1]) || 1);
				const sb = (b.slots[idx - 1] + (b.slots[idx] - b.slots[idx - 1]) * f) * b.offSign;
				const sa = a.slots[k] * a.offSign;
				// the two normals agree only if they run the same way
				const same = (ta[0] * tb[0] + ta[1] * tb[1]) >= 0 ? 1 : -1;
				pairs++;
				if (Math.abs(sa - sb * same) < 0.9) bad.push(a.id + " ~ " + b.id + " @" + k + " " + sa.toFixed(2) + "/" + (sb * same).toFixed(2));
			}
		}
		return JSON.stringify({ bad, pairs });
	})()`));

	// no jog through a station: a colour's slot is the same on both sides of a through part
	const jogOf = (onMode) => JSON.parse(run(`(() => {
		setStraightenLines(${onMode});
		const at = new Map();
		for (const s of state.ribbons) for (const end of [0, 1]) {
			const k = (end === 0 ? s.partA : s.partB) + "|" + s.hex;
			const n = s.slots.length;
			// signed against a fixed world direction so both segments are comparable
			const p = s.drawPts, a = end === 0 ? p[0] : p[n - 1], b = end === 0 ? p[1] : p[n - 2];
			const dir = [b[0] - a[0], b[1] - a[1]];
			const sl = (end === 0 ? s.slots[0] : s.slots[n - 1]) * s.offSign * (end === 0 ? 1 : -1);
			if (!at.has(k)) at.set(k, []);
			at.get(k).push({ dir, sl });
		}
		let through = 0, bad = 0, kinks = 0, straightThrough = 0;
		for (const list of at.values()) {
			if (list.length !== 2) continue;
			const [x, y] = list;
			const lx = Math.hypot(x.dir[0], x.dir[1]) || 1, ly = Math.hypot(y.dir[0], y.dir[1]) || 1;
			const cos = (x.dir[0] * y.dir[0] + x.dir[1] * y.dir[1]) / (lx * ly);
			through++;
			if (cos < -0.999) straightThrough++; else kinks++;
			if (cos > -0.7) continue;                 // a real corner station
			// leaving opposite ways: the lane on the left of one is on the right of the other
			if (Math.abs(x.sl + y.sl) > 0.6) bad++;
		}
		return JSON.stringify({ through, bad, kinks, straightThrough });
	})()`));
	// the old drawing is the yardstick: its few lane-ramp samples under 0.9 exist on the
	// real network already, straightening must not add to them (as a share of samples)
	const laneOff = lanesOf(false), jogOff = jogOf(false), laneBad = lanesOf(true), jog = jogOf(true);
	const share = (x) => x.bad.length / Math.max(1, x.pairs);
	check("lanes: coincident ribbons of different colours >= 0.9 slot apart (no worse than unstraightened)",
		share(laneBad) <= share(laneOff) + 1e-9,
		"straightened " + laneBad.bad.length + " / " + laneBad.pairs + " samples, unstraightened " + laneOff.bad.length + " / " + laneOff.pairs
		+ (VERBOSE && laneBad.bad.length ? "\n      " + laneBad.bad.slice(0, 6).join("\n      ") : ""));
	check("lanes: no jog through a station (no worse than unstraightened)", jog.bad <= jogOff.bad,
		"straightened " + jog.bad + " / " + jog.through + ", unstraightened " + jogOff.bad + " / " + jogOff.through);
	console.log("      through stations: " + jog.through + ", line runs dead straight through " + jog.straightThrough
		+ " (unstraightened " + jogOff.straightThrough + "), bends at the dot " + jog.kinks);

	// trains: a point on the real centreline lands ON the drawn line, and progress is monotone
	const veh = JSON.parse(run(`(() => {
		let worst = 0, back = 0, missed = 0, n = 0;
		for (const s of state.ribbons) {
			if (!s.octi) continue;
			let prev = -1;
			const cum = arcTable(s.drawPts);
			for (let i = 0; i <= 40; i++) {
				const at = (s.rawDraw.length - 1) * i / 40, j = Math.min(Math.floor(at), s.rawDraw.length - 2), f = at - j;
				const p = [s.rawDraw[j][0] + (s.rawDraw[j + 1][0] - s.rawDraw[j][0]) * f, s.rawDraw[j][1] + (s.rawDraw[j + 1][1] - s.rawDraw[j][1]) * f];
				const q = snapToLine(s.hex, p[0], p[1], VEHICLE_SNAP);
				n++;
				if (!q) { missed++; continue; }
				if (!(q[0] === q[0])) { missed++; continue; }
				let best = Infinity;
				for (const o of state.segsByColor.get(s.hex)) best = Math.min(best, pointPolylineDist(q, o.drawPts));
				worst = Math.max(worst, best);
				const pr = paramOfNearest(q, s.drawPts, cum);
				if (pr.dist < 0.01) { if (pr.at < prev - 0.5) back++; prev = Math.max(prev, pr.at); }
			}
		}
		return JSON.stringify({ worst, back, missed, n });
	})()`));
	check("trains ride the drawn line", veh.worst < 0.01 && veh.missed === 0, veh.n + " positions, worst off-line " + veh.worst.toFixed(4) + ", unsnapped " + veh.missed);
	check("train progress is monotone along the drawn line", veh.back === 0, veh.back + " steps back");

	const cOff = crossings(off, "draw"), cOn = crossings(on, "draw");
	console.log("      ribbon pairs (different colours) that cross: before " + cOff + ", after " + cOn);
	check("crossings not made worse by more than 10 %", cOn <= Math.ceil(cOff * 1.1) + 1, cOff + " -> " + cOn);
	if (VERBOSE) for (const s of done) console.log("      " + s.id + "  legs " + (s.octi.length - 1) + (s.refId ? "  parallel of " + s.refId : ""));
}

suite("demo city", makeContext("?demo=1"));

if (REAL) {
	const file = ROOT + "run/mapdev/offline.js";
	if (!existsSync(file)) { console.log("\n(no run/mapdev/offline.js — real-network suite skipped)"); }
	else {
		const t = readFileSync(file, "utf8");
		const data = JSON.parse(t.slice(t.indexOf("{"), t.lastIndexOf("}") + 1)).data[0];
		const run = makeContext("");
		const ctxSet = run("(function (net, md) { applyNetwork(JSON.parse(net)); applyMapdata(JSON.parse(md)); prepareGeometry(); })");
		const t0 = Date.now();
		ctxSet(JSON.stringify(data.network), JSON.stringify(data.mapdata));
		console.log("\nreal network built in " + (Date.now() - t0) + " ms");
		suite("saved offline copy (run/mapdev/offline.js)", run);
	}
}

console.log("\n" + (fails ? fails + " FAILED" : "all passed"));
process.exit(fails ? 1 : 0);
