"use strict";
/*
 * System Map+ — rider-facing system map and journey planner for the Station Announcer
 * MTR addon. Vanilla JS + canvas 2D, no build step, no dependencies.
 *
 * It is a sibling of app.js (the dark dispatch ops UI) and deliberately shares NO code
 * with it — only its engineering patterns: the same fetch envelope unwrap, the same SSE
 * merge + sample interpolation, the same dpr-aware canvas with a cached offscreen static
 * layer, the same pan/zoom maths. The look comes from tools/nextmap_mock/index.html.
 *
 * Endpoints (all under /dispatch/, envelope {"code":200,...,"data":{...}}):
 *   api/ping                     dimensions + stream cadence
 *   api/network?dimension=N      rails, stations, platforms, routes
 *   api/mapdata?dimension=N      routes with baked legs/durations, station parts + walks
 *   api/satmeta?dimension=N      basemap tile index; sattile?tx&tz[&kind=mask] the tiles
 *   api/stream?dimension=N       SSE: full / delta vehicle frames
 *
 * ?demo=1 builds a synthetic city in JS (no fetches, no SSE) and is the acceptance
 * harness: every rendering feature below is exercisable there.
 */

/* ============================================================================
 * 1. constants + state
 * ========================================================================== */

const SCHEMA_VERSION = 1;
/**
 * Map+ saved as ONE file (the server's api/offline, DispatchOfflineMap): the snapshot it
 * carries — network, map data, basemap tiles, the server it came from — else null.
 */
const OFFLINE = (typeof window !== "undefined" && window.MAPPLUS_OFFLINE) || null;
/** The server's API: relative on the served page, absolute in an offline copy (section 4b). */
let API = OFFLINE && OFFLINE.server ? OFFLINE.server + "api" : "api";
const DEMO = new URLSearchParams(location.search).get("demo") === "1";
/** ?player=<username> — the in-game button opens the map with this set (feature 3). */
const PLAYER_PARAM = new URLSearchParams(location.search).get("player") || "";
/* Deep links (feature 13): ?from= / ?to= with place:<id or name>, station:<id or name> or
 * point:<x>,<z>[,<y>] open the planner already aimed — MTR-Games' "Directions" links use them. */
const DEEP_FROM = new URLSearchParams(location.search).get("from") || "";
const DEEP_TO = new URLSearchParams(location.search).get("to") || "";
const PREFS_KEY = "sa_mapplus_prefs";
/** The plain hide-this-layer switches (prefs key -> true = hidden). */
const LAYER_PREFS = ["hidePlaces", "hideExits", "hideWalks", "hideBullets", "hideTerrain", "hideStreets"];


/**
 * PALETTES. The canvas cannot read CSS custom properties, so every colour the 2D
 * context uses lives here and the SAME values are mirrored in map.css as vars on
 * :root / :root[data-theme="dark"]. Switching the theme swaps this object and
 * invalidates the static layer; the DOM follows through the data-theme attribute.
 *
 * `dim` is the alpha the rest of the network fades to while a journey is selected —
 * higher in dark mode, because a 15 % white line on near-black disappears.
 */
const THEMES = {
	light: {
		paper: "#f6f3ec", water: "#bcd6ea", forest: "#d9e9cc", snow: "#eef1f4",
		ink: "#1c1f23", ink2: "#5b6470", ink3: "#8a929c",
		accent: "#1a73e8", pin: "#d93025", live: "#0f9d58",
		chip: "#ffffff", chipInk: "#3c434b", chipShadow: "rgba(20,28,40,0.22)",
		glyphFill: "#ffffff", glyphStroke: "#1c1f23",
		// the express/local ring (feature 1) has NO fill, so on paper it reads in ink;
		// on the near-black dark ground the same ink would disappear — see THEMES.dark
		openStroke: "#1c1f23",
		localFill: "#111214", localStroke: "#ffffff",
		player: "#1a73e8", playerHalo: "rgba(26,115,232,0.16)", playerOther: "#7d8792",
		// satellite imagery is drawn over the paper fill at this alpha (feature 5)
		satAlpha: 0.85,
		leader: "#9aa2ab", rawRail: "#9aa2ab", dim: 0.15,
		// streets (City Builder Tools roads, named streets): white on a pale casing
		street: "#ffffff", streetEdge: "#ddd6c8", streetMajor: "#fffaf0", areaInk: "#2f62b4", parkInk: "#4a8a52", streetInk: "#a29e92", waterInk: "#5f8bbd",
	},
	dark: {
		paper: "#101014", water: "#1b2a38", forest: "#161f17", snow: "#1b1e23",
		ink: "#f2f3f5", ink2: "#aab3bf", ink3: "#79838f",
		accent: "#6aa8ff", pin: "#ff5f52", live: "#3ddc84",
		chip: "#1a1b20", chipInk: "#dfe3e8", chipShadow: "rgba(0,0,0,0.55)",
		glyphFill: "#ffffff", glyphStroke: "#0b0b0f",
		openStroke: "#ffffff",
		localFill: "#0b0b0f", localStroke: "#ffffff",
		player: "#4c8dff", playerHalo: "rgba(76,141,255,0.22)", playerOther: "#9aa4b0",
		// darker in dark mode: full-brightness aerial imagery under white type is unreadable
		satAlpha: 0.6,
		leader: "#5c6672", rawRail: "#5c6672", dim: 0.22,
		street: "#3a3f47", streetEdge: "#24272d", streetMajor: "#454b54", areaInk: "#7fa6e0", parkInk: "#7cb487", streetInk: "#7d838c", waterInk: "#7f9fc0",
	},
};
let PALETTE = THEMES.light;

/**
 * Walking speed used for EVERY walk timing (m/s) + a fixed platform-change buffer.
 *
 * The default is Minecraft's own walking speed (4.3 m/s), not a pedestrian's 1.4 — the
 * rider is a player, and a 90 m concourse link that reads as "2 min" to a real commuter
 * is 21 s to somebody sprinting down it. The settings slider covers sneak-ish to
 * sprint-ish; changing it rebuilds the graph, drops the plan memo and re-plans, because
 * every transfer edge's `seconds` is derived from it.
 */
const WALK_SPEED_DEFAULT = 4.3;
const WALK_SPEED_MIN = 2.0;
const WALK_SPEED_MAX = 5.6;
const WALK_BUFFER_S = 30;

/* ---- schematic drawing constants (section 5) ---- */
/** Points every drawn segment is resampled to (pair averaging is pointwise). */
const SEG_SAMPLES = 32;
/** Blocks. "These two polylines run in the same corridor." Used by both the express
 *  coverage test and cross-colour bundling. */
const CORRIDOR_TOL = 14;
/** Blocks, express-coverage only: wider than CORRIDOR_TOL because on curves the
 *  pair-averaged local centreline cuts the corner tighter than the express track —
 *  the strands are still the same corridor even where they briefly spread (curved
 *  sections were breaking the interlined express view at 14). */
const COVER_TOL = 24;
/** Fraction of an express segment that must be covered by the line's own shorter
 *  segments before it is suppressed. */
const COVER_FRACTION = 0.8;
/** Fraction of the SHORTER segment's samples that must sit inside CORRIDOR_TOL of the
 *  other before two different-colour segments count as bundle companions. */
const COMPANION_FRACTION = 0.6;
/** Blocks between the samples used for coverage / companion tests. */
const SAMPLE_STEP = 8;
/** Uniform spatial grid cell for the companion broad phase. */
const GRID_CELL = 16;
/** A drawn train is snapped onto its line's nearest schematic segment within this. */
const VEHICLE_SNAP = 24;

/* ---- arriving at a station tangent-continuously (the "folding" fix) ---- */
/** The approach chord is measured over this much of the segment, capped in blocks; the
 *  whole of it is rotated RIGIDLY, so the arrival direction lands exactly on target. */
const ALIGN_HOLD_FRACTION = 0.15;
const ALIGN_HOLD_MAX = 20;
/** ...and the rotation eases back to nothing by here — inside the middle third, so the
 *  pair-averaged centre of the segment is never touched. */
const ALIGN_REACH_FRACTION = 0.30;
const ALIGN_REACH_MAX = 40;
/** How parallel the segments meeting at a part must already be (mean double-angle
 *  resultant) before they are forced collinear. A real corner station scores ~0 and is
 *  left alone — rounding a genuine 90-degree turn into a diagonal would be a lie. */
const ALIGN_COHERENCE = 0.6;
/** ...and no single arrival is ever turned by more than this. */
const ALIGN_MAX_TURN = 30 * Math.PI / 180;

/* ---- reference-centreline bundling (constant gap through corners) ---- */
/** A companion may only lend its geometry to a segment it actually CONTAINS: this much
 *  of the borrower's samples must sit inside the lender's corridor. */
const REF_CONTAIN_FRACTION = 0.85;
/** A borrowed centreline is drawn as a PARALLEL of the reference: the lateral offset is
 *  measured at both ends and ramped between them, which keeps the ends exactly on the
 *  segment's own stations. Nothing more to tune here. */

/* ---- street transfers (drawn) ---- */
/** Zoom at which the cross-station walk connectors appear (the overview stays clean). */
const STREET_LINK_SCALE = 0.5;
/** ...and at which their "120 m" chip appears. */
const STREET_LINK_CHIP_SCALE = 0.8;
/** Service bullets drawn after a station name before the list is cut. */
const MAX_LABEL_BULLETS = 8;

/* ---- station parts (section 4b) ---- */
/** Blocks of height between two platforms before they count as different LEVELS. */
const PART_LEVEL_DY = 6;
/** Blocks. Platforms on one level this close (horizontally) share a station dot. */
const PART_LINK = 24;
/** Blocks. Another line's ribbon within this of a sample runs BESIDE it (same slot row). */
const SLOT_TOL = 14;
/** Below this zoom only interchanges and line ends carry bullets (the overview stays clean). */
const BULLET_ZOOM = 0.22;
/** Below this zoom trains are plain dots in their line colour, not icon pucks. */
const TRAIN_ICON_ZOOM = 0.3;
/** Line-thickness multiplier bounds (the settings slider). */
const LINE_SCALE_MIN = 0.6;
const LINE_SCALE_MAX = 1.6;
/** Satellite-brightness multiplier bounds — multiplies the THEME's own satAlpha. */
const SAT_BRIGHT_MIN = 0.3;
const SAT_BRIGHT_MAX = 1;
/** Station-label size multiplier bounds. */
const LABEL_SCALE_MIN = 0.8;
const LABEL_SCALE_MAX = 1.3;

/* ---- train card / follow / station panel (sections 10a, 10b) ---- */
/** A followed vehicle missing from the feed this long drops follow (the pill fades
 *  meanwhile, so a rider watching the map sees it let go rather than freeze). */
const FOLLOW_LOST_MS = 10000;
/** Departures a station panel lists per line-and-destination. */
const DEPARTURES_PER_DEST = 2;
/** Departures further out than this are not worth a rider's row. */
const DEPARTURE_HORIZON_MS = 90 * 60000;
/** Gap between a train puck and its floating card, in px. */
const CARD_GAP = 18;

/* ---- live journey tracking (feature 6) ---- */
/** No self player in the feed for this long ends tracking (the banner says so first). */
const TRACK_GPS_LOST_MS = 30000;
/** The "Arrived" banner lingers this long, then tracking ends on its own. */
const TRACK_ARRIVED_LINGER_MS = 10000;
/** Blocks: "the rider is AT this platform / has reached this leg's end". */
const TRACK_NEAR_PLATFORM = 24;
/** Blocks: a live vehicle on the leg's route this close to the rider IS the rider's train. */
const TRACK_VEHICLE_MATCH = 12;
/** Blocks from the leg's own geometry before the rider counts as off course… */
const TRACK_OFF_ROUTE_DIST = 80;
/** …for this long (one GPS blip must never pop a re-plan popup). */
const TRACK_OFF_ROUTE_MS = 10000;
/** A boarding/transfer this close is "imminent" and the banner goes loud. */
const TRACK_IMMINENT_MS = 60000;
/** A re-planned journey must beat the current projection by this much to be offered. */
const TRACK_BETTER_MS = 60000;
/** Blocks/second at or above which the rider is moving like a train, not walking. */
const TRACK_RIDE_SPEED = 8;
/** Blocks: how far off the ride leg's corridor the motion test still counts as aboard. */
const TRACK_CORRIDOR = 28;

/* ---- point-to-point planning (feature 2) ---- */
/** A dropped pin reaches stations no further than this (blocks). */
const POINT_WALK_RADIUS = 300;
/** …and never more than this many of them (the nearest ones win). */
const POINT_WALK_STATIONS = 3;
/** Two DIFFERENT stations whose closest platforms are within this walk to each other. */
const STREET_TRANSFER_RADIUS = 120;
/** …capped to each station's N nearest neighbours, so a dense downtown stays sparse. */
const STREET_TRANSFER_NEIGHBOURS = 3;
/** Synthetic graph node ids for the two map points. `@` cannot collide with a platform id. */
const POINT_FROM = "@from";
const POINT_TO = "@to";

/* ---- wayfinding: places + exit pins (feature 11) ---- */
/** Exit pins (the Exit Marker blocks) are drawn from this zoom in (px per block). */
const EXIT_PIN_ZOOM = 0.6;
/** Landmarks and attractions show their icon from here… */
const PLACE_MAJOR_ZOOM = 0.12;
/** …every other place from here… */
const PLACE_ZOOM = 0.3;
/** …and a place names itself from here (majors a little earlier). */
const PLACE_LABEL_ZOOM = 0.45;
const PLACE_MAJOR = new Set(["landmark", "attraction"]);
/** Districts are area labels, not pins: drawn between these zooms. */
const DISTRICT_ZOOM_MIN = 0.05, DISTRICT_ZOOM_MAX = 1.6;
const PLACE_CATEGORY_LABELS = {
	landmark: "Landmark", attraction: "Attraction", park: "Park", shopping: "Shopping", food: "Food",
	culture: "Culture", sports: "Sports", civic: "Civic", district: "District", other: "Place", water: "Water",
};
/** Place categories drawn as a name over their area, never as a pin. */
const PLACE_AREA_LABELS = new Set(["district", "water"]);
const EXIT_GREEN = "#1e8e3e";
const ACCESS_BLUE = "#157ac0";

/* ---- live player GPS (feature 3) ---- */
/** Player samples kept for interpolation (the feed runs at 4 Hz). */
const PLAYER_SAMPLES = 4;
/** A player missing from the feed this long is dropped. */
const PLAYER_STALE_MS = 15000;
/** Other players' name labels only appear once the map is zoomed in this far. */
const PLAYER_LABEL_SCALE = 0.55;
/** "Plan from my location" re-plans once the rider has moved this far (blocks). */
const PLAYER_REPLAN_MOVE = 32;

/* ---- satellite basemap (feature 5) ---- */
/** Tile images fetched at once; the rest queue (a 60-tile city would otherwise storm). */
const SAT_MAX_INFLIGHT = 6;
/** How long the "no scan yet" chip stays up. */
const SAT_HINT_MS = 9000;

const state = {
	/* --- server / dimension --- */
	dims: [],
	dim: 0,
	updateMillis: 333,
	status: "connecting",          // connecting | live | offline
	/* --- live vs saved (section 4b) --- */
	live: false,                   // the data on screen comes from a server that answers
	offlineSnap: null,             // the saved map on screen while not live
	connecting: false,
	reconnectTimer: 0,
	refreshing: false,
	rawByDim: {},                  // dim index -> {network, mapdata, satmeta} as last fetched
	snapSavedAt: 0,
	worldId: "",
	worldName: "",
	bannerKind: "",
	es: null,
	lastEventAt: 0,
	lastServerTime: 0,
	emaInterval: 0,
	lastFrameAt: 0,

	/* --- raw payloads --- */
	network: null,
	mapdata: null,

	/* --- indexed data --- */
	throughRuns: [],               // [{from:routeId, to:routeId, platform:platformId}] (mapdata)
	rails: new Map(),              // railId -> {id, mode, pts:[[x,z]], cum, len, bbox, speed, ...}
	stations: new Map(),           // stationId -> {id, name, display, color, hex, accessible,
	                               //               bounds, parts:[], partWalks:[], platformDistances:[]}
	platforms: new Map(),          // platformId -> {id, name, stationId, partId, xz:[x,z], dir:[dx,dz],
	                               //                accessible, dwellMs, routeIds:[]}
	routes: new Map(),             // routeId -> {id, name, display, dest, number, color, hex, hidden,
	                               //             mode, platforms:[], legs:[], durations:[], headwayMs}

	/* --- derived drawing geometry (rebuilt by prepareGeometry) --- */
	legs: new Map(),               // "routeId|i" -> {routeId, i, from, to, pts, rails, straight, meters, seconds}
	parts: new Map(),              // partId -> {part, station}
	lines: new Map(),              // hex -> {hex, colorInt, routeIds:[], serviceLabels:[], modes:Set}
	ribbons: [],                   // DRAWN schematic segments (see buildSegments)
	segByPair: new Map(),          // "hex|partA>partB" -> segment (drawn OR suppressed)
	segsByColor: new Map(),        // hex -> [drawn segment]
	glyphs: [],                    // [{stationId, partId, x, z, colors:[hex], capsule, dir, accessible, weight, fullService}]
	stopMarks: new Map(),          // partId -> full-service? (feature 1, computeStopMarks)
	walks: [],                     // [{ax, az, bx, bz, dist}]
	streets: [],                   // [{id, name, kind, lanes, pts, bbox, len}] (mapdata.streets)
	areas: [],                     // merged area names: [{name, kind: district|park|city, x, z, size}]
	streetLinks: [],               // cross-STATION walk connectors: [{ax, az, bx, bz, dist, partA, partB}]
	streetPairs: null,             // cached platform pairs behind them (shared with buildGraph)
	schem: null,                   // schematic layout {pos, warp} while it is on (section 5b-v)
	networkBox: null,

	/* --- live --- */
	vehicles: new Map(),           // id -> {data, samples, route, consist, disp, screen}
	players: new Map(),            // name -> {name, samples:[{t,x,y,z}], disp:{x,z}, y, lastSeen, screen}
	selfPlayer: "",                // the streamed name of "me" (?player= / settings)
	selfManual: false,             // the rider picked "I am" by hand: it now beats ?player=

	/* --- satellite basemap (feature 5) --- */
	satmeta: null,                 // {available, mask, scale, tileSamples, originX, originZ, tiles, bbox, scannedAt}
	satTiles: new Map(),           // "tx,tz" -> {img, ok, failed, queued, mask, maskOk, maskFailed, maskQueued, styled, styledWith}
	satQueue: [],
	satInflight: 0,
	satHintAt: 0,                  // when the "no scan yet" chip was raised (0 = never)

	/* --- view / interaction --- */
	view: { x: 0, z: 0, scale: 1 },
	hover: { trainId: null, glyph: null, x: 0, y: 0 },
	selection: null,               // {kind:"journey"|"line", …} — selectJourney / selectLine
	trainCard: null,               // vehicle id whose floating card is open (10a)
	follow: null,                  // {vehicleId, since, lastSeenAt, fading} — followReduce
	stationPanel: null,            // {stationId, partId} of the open station panel (10b)
	placePanel: null,              // {placeId} of the open place panel (feature 11) — shares #stationPanel
	places: [],                    // [{id, name, category, color, description, x, y, z, radius}] (mapdata)
	placeHits: [],                 // world boxes of drawn place icons/labels -> place panel
	exitHits: [],                  // world boxes of drawn exit pins -> station panel
	labelHits: [],                 // world-space boxes of the drawn station labels
	chipHits: [],                  // world-space boxes of the bullets drawn after station names -> line view
	weakLabels: new Map(),         // name word (lower) -> the unique bullet text buildLines gave it
	mapPick: null,                 // "from" | "to" while the map is armed to drop a pin (10c)
	pointNodes: new Map(),         // POINT_FROM/POINT_TO -> {id, xz, y, label} synthetic nodes
	tracking: null,                // live journey guidance state — trackReduce (section 10d)
	trackCam: false,               // the camera is riding the self dot (broken by any pan/zoom)

	/* --- planner --- */
	plan: {
		// {stationId, partId|null} OR a map point {point:[x,z], y, label, live}
		from: null,
		to: null,
		when: { mode: "now", at: null },       // at = "HH:MM"
		prefs: { mode: "fastest", stepFree: false },
		journeys: [],
		selectedIndex: -1,
		updatedAt: 0,
		lastBucket: -1,            // minute bucket the current plan was made for
		graph: null,
	},

	/* --- "Send to game" (section 10e): this browser paired to one in-game player --- */
	nav: {
		token: "",                 // 32 hex from api/pair, persisted in sa_mapplus_prefs
		player: "",                // the paired player's name
		label: "",                 // what this browser called itself when it paired
		online: null,              // api/navstatus: true | false | null (not asked yet)
		checking: false,           // a navstatus request is in flight
		modal: null,               // {code, error, busy} while the pairing card is open
		sending: false,            // a navigate POST is in flight (the button is disabled)
		lastSendAt: 0,             // client-side mirror of the server's 1-per-3-s limit
		sentSig: "",               // signature of the journey last accepted by the HUD
		toast: null,               // {text, kind:"ok"|"err", at}
		demoOffline: false,        // ?demo=1 only: flips the stubbed player offline
		demoLastAt: 0,             // ?demo=1 only: the stub's own rate-limit clock
	},

	prefs: {
		showHidden: false,
		theme: "light",            // light | dark  (settings menu)
		lineScale: 1,              // ribbon width multiplier, LINE_SCALE_MIN..MAX
		hiddenModes: [],           // transport modes switched off in the Layers list
		basemap: "schematic",      // schematic | satellite  (feature 5)
		showPlayers: true,         // the Players layer toggle (feature 3)
		selfPlayer: "",            // remembered "I am" name; ?player= overrides and rewrites it
		walkSpeed: WALK_SPEED_DEFAULT,   // m/s, every walk timing in the planner
		hideTrains: false,         // Layers: live vehicles off (and with them their hit targets)
		hideOtherPlayers: false,   // Layers: everybody but me off
		satBrightness: 1,          // multiplies the theme's satellite alpha, 0.3..1
		labelScale: 1,             // multiplies every station label's font size, 0.8..1.3
		hideLabels: false,         // station names off (dots stay; the selection keeps its own)
		hidePlaces: false,         // places, their labels and district names off
		hideExits: false,          // exit badges off (a selected journey keeps the exits it uses)
		hideWalks: false,          // transfer walk bars + street links off
		hideBullets: false,        // line bullets beside station names off
		hideTerrain: false,        // schematic water / woods / snow off (plain paper)
		hideStreets: false,        // streets (City Builder Tools roads, named streets) and area names off
		rawLines: false,           // "Straighten lines" OFF: ribbons follow the averaged track
		schematicLayout: false,    // "Schematic layout": stations moved, lines drawn as smooth Hertz curves
	},
};

/* ============================================================================
 * 2. helpers
 * ========================================================================== */

const $ = (id) => document.getElementById(id);
const now = () => Date.now();
/** MTR names are "English|Other" — always show the first language. */
const firstLang = (s) => (s || "").split("|")[0];
/** MTR route names are "Name||Destination". */
const routeBase = (s) => firstLang((s || "").split("||")[0]);
const routeDest = (s) => firstLang((s || "").split("||")[1] || "");
const colorHex = (c) => "#" + ((c || 0) & 0xFFFFFF).toString(16).padStart(6, "0");
/** Canvas text/marker scale for big monitors (CSS media queries handle the DOM side). */
const uiScale = () => Math.min(1.45, Math.max(1, window.innerWidth / 1600));
const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));
const dist = (a, b) => Math.hypot(a[0] - b[0], a[1] - b[1]);

function esc(s) {
	return String(s == null ? "" : s).replace(/[&<>"']/g, (c) =>
		({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
}

/** 6:33 — no am/pm, matching the mock. */
function fmtTime(ms) {
	const d = new Date(ms);
	const h = d.getHours() % 12 || 12;
	return h + ":" + String(d.getMinutes()).padStart(2, "0");
}
function fmtMin(seconds) { return Math.max(1, Math.round(seconds / 60)) + " min"; }
function fmtMeters(m) { return Math.round(m) + " m"; }

/** Catmull-Rom resample — used by demo geometry so synthetic track reads as track. */
function smooth(pts, steps = 10) {
	if (pts.length < 3) return pts.map((p) => p.slice());
	const P = (i) => pts[clamp(i, 0, pts.length - 1)];
	const out = [];
	for (let i = 0; i < pts.length - 1; i++) {
		const p0 = P(i - 1), p1 = P(i), p2 = P(i + 1), p3 = P(i + 2);
		for (let s = 0; s < steps; s++) {
			const t = s / steps, t2 = t * t, t3 = t2 * t;
			out.push([
				0.5 * (2 * p1[0] + (-p0[0] + p2[0]) * t + (2 * p0[0] - 5 * p1[0] + 4 * p2[0] - p3[0]) * t2 + (-p0[0] + 3 * p1[0] - 3 * p2[0] + p3[0]) * t3),
				0.5 * (2 * p1[1] + (-p0[1] + p2[1]) * t + (2 * p0[1] - 5 * p1[1] + 4 * p2[1] - p3[1]) * t2 + (-p0[1] + 3 * p1[1] - 3 * p2[1] + p3[1]) * t3),
			]);
		}
	}
	out.push(pts[pts.length - 1].slice());
	return out;
}

function polylineLength(pts) {
	let d = 0;
	for (let i = 1; i < pts.length; i++) d += dist(pts[i - 1], pts[i]);
	return d;
}

/* ============================================================================
 * 3. canvas icon paths (24x24, same art as the <symbol> sheet in map.html)
 * ========================================================================== */

const P_TRAIN = new Path2D("M12 2c-4 0-8 .5-8 4v9.5C4 17.43 5.57 19 7.5 19L6 20.5v.5h2.23l2-2H14l2 2H18v-.5L16.5 19c1.93 0 3.5-1.57 3.5-3.5V6c0-3.5-4-4-8-4zm-5.5 15c-.83 0-1.5-.67-1.5-1.5S5.67 14 6.5 14s1.5.67 1.5 1.5S7.33 17 6.5 17zm4.5-7H6V6h5v4zm2 0V6h5v4h-5zm4.5 7c-.83 0-1.5-.67-1.5-1.5s.67-1.5 1.5-1.5 1.5.67 1.5 1.5-.67 1.5-1.5 1.5z");
const P_WALK = new Path2D("M13.5 5.5c1.1 0 2-.9 2-2s-.9-2-2-2-2 .9-2 2 .9 2 2 2zM9.8 8.9 7 23h2.1l1.8-8 2.1 2v6h2v-7.5l-2.1-2 .6-3C12.8 12 14.8 13 17 13v-2c-1.9 0-3.5-1-4.3-2.4l-1-1.6c-.4-.6-1-1-1.7-1-.3 0-.5.1-.8.1L4 8.3V13h2V9.6l1.8-.7");
const P_BOAT = new Path2D("M20 21c-1.39 0-2.78-.47-4-1.32-2.44 1.71-5.56 1.71-8 0C6.78 20.53 5.39 21 4 21H2v2h2c1.38 0 2.74-.35 4-.99 2.52 1.29 5.48 1.29 8 0 1.26.65 2.62.99 4 .99h2v-2h-2zM3.95 19H4c1.6 0 3.02-.88 4-2 .98 1.12 2.4 2 4 2s3.02-.88 4-2c.98 1.12 2.4 2 4 2h.05l1.89-6.68c.08-.26.06-.54-.06-.78s-.34-.42-.6-.5L20 10.62V6c0-1.1-.9-2-2-2h-3V1H9v3H6c-1.1 0-2 .9-2 2v4.62l-1.29.42c-.26.08-.48.26-.6.5s-.15.52-.06.78L3.95 19zM6 6h12v3.97L12 8 6 9.97V6z");
/** Destination pin, authored with its tip at (0,0). */
const P_PIN = new Path2D("M0,0 C0,0 15,-10.5 15,-19.5 C15,-27.5 9,-34 0,-34 C-9,-34 -15,-27.5 -15,-19.5 C-15,-10.5 0,0 0,0 Z");

/** The step-free badge (Thomas's artwork), drawn on the map and used in the DOM. */
const ACCESS_ICON = new Image();
ACCESS_ICON.onload = () => invalidateStatic();
ACCESS_ICON.src = assetUrl("access_badge.svg");
const ACCESS_IMG = '<svg class="badge-14"><use href="#i-badge"/></svg>';
/** The outline badge: step-free at some platforms only (the filled tile means every platform). */
const ACCESS_ICON_OUTLINE = new Image();
ACCESS_ICON_OUTLINE.onload = () => invalidateStatic();
ACCESS_ICON_OUTLINE.src = assetUrl("access_badge_outline.svg");
const ACCESS_IMG_OUTLINE = '<svg class="badge-14"><use href="#i-badge-outline"/></svg>';

/** True when a station is step-free at some, but not all, of its platforms. */
function stationPartial(st) {
	if (!st || !st.accessible) return false;
	const listed = st.accessiblePlatforms;
	if (!Array.isArray(listed) || !listed.length) return false;
	const set = new Set(listed.map(String));
	return (st.platformIds || []).some((id) => !set.has(String(id)));
}

/** The badge markup for a station record (filled = all platforms, outline = some). */
function stationBadge(st) {
	return stationPartial(st) ? ACCESS_IMG_OUTLINE : ACCESS_IMG;
}

function drawIcon(g, path, x, y, size, color) {
	g.save();
	g.translate(x, y);
	g.scale(size / 24, size / 24);
	g.translate(-12, -12);
	g.fillStyle = color;
	g.fill(path);
	g.restore();
}

/** White rounded chip with the mock's soft drop shadow. */
function chipRect(g, x, y, w, h, r) {
	g.save();
	g.shadowColor = PALETTE.chipShadow;
	g.shadowBlur = 6;
	g.shadowOffsetY = 2;
	g.fillStyle = PALETTE.chip;
	g.beginPath();
	g.roundRect(x, y, w, h, r);
	g.fill();
	g.restore();
}

/* ============================================================================
 * 4. boot + data loading
 * ========================================================================== */

async function boot() {
	loadPrefs();
	initSettings();          // theme first: applied before anything paints
	initUi();
	initPlanner();
	navBoot();               // paint the pairing controls; re-validate a stored token
	initDataUi();
	if (DEMO) { bootDemo(); return; }
	// live when the server answers; otherwise the saved map (an offline copy's own, or the
	// last one this browser kept), and a quiet retry until the server is back
	const live = await connectLive();
	if (!live && !(await bootFromSnapshot())) {
		setStatus("offline");
		showBanner("Dispatch backend unreachable — is the server (and its MTR webserver) running? Retrying…");
	}
	if (!live) scheduleReconnect();
	applyDeepLink(DEEP_FROM, DEEP_TO);
	setInterval(refetchNetwork, 60000);
	requestAnimationFrame(frame);
	setInterval(tickLive, 1000);
}

/**
 * A deep-link end: "place:<id or name>", "station:<id or name>" or "point:<x>,<z>[,<y>]".
 * Returns {kind, …} or null when it names nothing on this map.
 */
function resolveDeepTarget(spec) {
	const raw = String(spec || "").trim();
	const colon = raw.indexOf(":");
	if (colon <= 0) return null;
	const kind = raw.slice(0, colon).toLowerCase(), value = raw.slice(colon + 1).trim();
	if (!value) return null;
	if (kind === "place") {
		const lower = value.toLowerCase();
		const place = state.places.find((p) => p.id === value) || state.places.find((p) => p.name.toLowerCase() === lower);
		return place ? { kind, place } : null;
	}
	if (kind === "station") {
		const lower = value.toLowerCase();
		const st = state.stations.get(value) || [...state.stations.values()].find((x) => x.display.toLowerCase() === lower);
		return st ? { kind, stationId: st.id } : null;
	}
	if (kind === "point") {
		const n = value.split(",").map(Number);
		if (n.length < 2 || !Number.isFinite(n[0]) || !Number.isFinite(n[1])) return null;
		return { kind, x: n[0], z: n[1], y: Number.isFinite(n[2]) ? n[2] : undefined };
	}
	return null;
}

/** Fill the planner from ?from= / ?to= once the map data is in. Returns what was applied. */
function applyDeepLink(from, to) {
	const applied = [];
	for (const [which, spec] of [["from", from], ["to", to]]) {
		if (!spec) continue;
		const t = resolveDeepTarget(spec);
		if (!t) { showBanner("This link points at something not on this map: " + spec); continue; }
		if (t.kind === "place") planToPlace(which, t.place);
		else if (t.kind === "station") pickStation(t.stationId, null, which);
		else setPlanPoint(which, t.x, t.z, t.y, which === "to" ? "Destination" : "Start", false);
		applied.push(which + ":" + t.kind);
	}
	// look at where the rider is going (or starting from)
	const end = state.plan.to || state.plan.from;
	if (end) {
		const xz = end.point ? end.point : (() => {
			const st = state.stations.get(end.stationId);
			const part = st && st.parts[0];
			return part ? [part.x, part.z] : null;
		})();
		if (xz) {
			state.view.x = xz[0];
			state.view.z = xz[1];
			state.view.scale = Math.max(state.view.scale, 0.6);
			invalidateStatic();
		}
	}
	return applied;
}

async function loadDimension(n) {
	state.dim = n;
	state.prefs.dim = n;
	savePrefs();
	state.vehicles.clear();
	state.players.clear();
	// a journey in another world is not a journey the rider can follow
	stopTracking("dimension");
	clearSelection();
	stopFollow("stop");
	closeTrainCard();
	closeStationPanel();
	if (state.es) { state.es.close(); state.es = null; }

	// network + mapdata + basemap index in parallel — mapdata and the basemap are
	// optional, the map degrades to raw rails / plain paper rather than failing. Not live,
	// the same three payloads come out of the saved map instead (section 4b).
	state.satmeta = null;
	state.satTiles = new Map();
	state.satQueue = [];
	state.satInflight = 0;
	let net, md, sat;
	if (state.live) {
		[net, md, sat] = await Promise.all([
			fetchJson(`${API}/network?dimension=${n}`),
			fetchJson(`${API}/mapdata?dimension=${n}`).catch(() => null),
			fetchJson(`${API}/satmeta?dimension=${n}`).catch(() => null),
		]);
		rememberPayloads(n, net, md, sat);
	} else {
		const saved = state.offlineSnap && Array.isArray(state.offlineSnap.data) ? state.offlineSnap.data[n] : null;
		if (!saved || !saved.network) throw new Error("this world is not in the saved map");
		net = saved.network; md = saved.mapdata || null; sat = saved.satmeta || null;
	}
	applyNetwork(net);
	if (md) applyMapdata(md);
	if (sat) applySatmeta(sat);
	prepareGeometry();
	fitView();
	syncDimUi();
	if (state.live) {
		openStream();
		hideBanner();
		saveSnapshot(true);
	}
}

async function fetchJson(url) {
	// no-store: the browser must never answer a map request from its own cache
	const body = await (await fetch(url, { cache: "no-store" })).json();
	return body.data || body;   // envelope unwrap, exactly like app.js
}

/**
 * Re-read the current dimension from the server, keeping the view, the selection and the
 * plan. {@code fresh} = Refresh: the server rebuilds its 30 s caches now. {@code forceSat}
 * applies the basemap index even when unchanged (coming back from a saved map).
 */
async function reloadData(fresh, forceSat) {
	const d = state.dim, q = fresh ? "&fresh=1" : "";
	// the basemap index rides along: a scan running while the page is open publishes
	// new tiles every batch, and this is what makes them appear without a reload
	const [net, md, sat] = await Promise.all([
		fetchJson(`${API}/network?dimension=${d}${q}`),
		fetchJson(`${API}/mapdata?dimension=${d}${q}`).catch(() => null),
		fetchJson(`${API}/satmeta?dimension=${d}`).catch(() => null),
	]);
	if (d !== state.dim) return;              // the world was switched meanwhile
	// a mapdata hiccup keeps the last one rather than collapsing every station to a dot
	const mapdata = md || state.mapdata;
	applyNetwork(net);
	if (mapdata) applyMapdata(mapdata);
	// only when the index actually changed: an identical index every 60 s must never be
	// "applied" (applySatmeta keeps only the tiles whose draw time did not move)
	if (sat && (forceSat || satmetaChanged(state.satmeta, sat))) applySatmeta(sat);
	prepareGeometry();
	rememberPayloads(d, net, mapdata, sat);
	saveSnapshot(fresh);
}

async function refetchNetwork() {
	if (DEMO || document.hidden || !state.live) return;   // not live: the reconnect timer works
	try {
		await reloadData(false, false);
	} catch (e) { /* transient — the stream status covers visibility */ }
}

function applyNetwork(net) {
	state.network = net;
	// through runs belong to mapdata; a dimension whose mapdata never arrives must not
	// inherit the previous one's collapsed termini
	state.throughRuns = [];
	state.rails.clear();
	state.platforms.clear();
	state.routes.clear();
	state.stations.clear();
	if (net.dimensions) state.dims = net.dimensions;

	let minX = Infinity, minZ = Infinity, maxX = -Infinity, maxZ = -Infinity;
	for (const r of net.rails || []) {
		const pts = (r.points || []).map((p) => [p[0], p[2]]);   // drop y: this is a plan view
		if (pts.length < 2) continue;
		const cum = [0];
		let bMinX = Infinity, bMinZ = Infinity, bMaxX = -Infinity, bMaxZ = -Infinity;
		for (let i = 0; i < pts.length; i++) {
			if (i) cum.push(cum[i - 1] + dist(pts[i - 1], pts[i]));
			bMinX = Math.min(bMinX, pts[i][0]); bMaxX = Math.max(bMaxX, pts[i][0]);
			bMinZ = Math.min(bMinZ, pts[i][1]); bMaxZ = Math.max(bMaxZ, pts[i][1]);
		}
		minX = Math.min(minX, bMinX); maxX = Math.max(maxX, bMaxX);
		minZ = Math.min(minZ, bMinZ); maxZ = Math.max(maxZ, bMaxZ);
		state.rails.set(r.id, {
			id: r.id, mode: r.mode || "train", pts, cum, len: cum[cum.length - 1],
			bbox: [bMinX, bMinZ, bMaxX, bMaxZ],
			speed: Math.max(r.speedA || 0, r.speedB || 0) || 60,
			platform: !!r.platform, siding: !!r.siding,
		});
	}
	state.networkBox = maxX < minX ? null : { minX, minZ, maxX, maxZ };

	for (const r of net.routes || []) {
		state.routes.set(r.id, {
			id: r.id, name: r.name, display: routeBase(r.name), dest: routeDest(r.name),
			number: r.number || "", color: r.color || 0, hex: colorHex(r.color),
			hidden: !!r.hidden, mode: "train",
			platforms: [], legs: [], durations: [], durationsValid: false, headwayMs: 0,
		});
	}
	for (const p of net.platforms || []) {
		const dir = p.p1 && p.p2 ? [p.p2[0] - p.p1[0], p.p2[2] - p.p1[2]] : [1, 0];
		state.platforms.set(p.id, {
			id: p.id, name: firstLang(p.name), stationId: p.stationId, partId: null,
			// y is kept for the 3D walk distance a dropped pin / a live player uses (feature 2)
			xz: p.mid ? [p.mid[0], p.mid[2]] : [0, 0], y: p.mid ? p.mid[1] : 0, dir,
			accessible: !!p.accessible, dwellMs: p.dwellMs || 0, routeIds: p.routeIds || [],
		});
	}
	for (const s of net.stations || []) {
		state.stations.set(s.id, {
			id: s.id, name: s.name, display: firstLang(s.name),
			color: s.color || 0, hex: colorHex(s.color),
			accessible: !!s.accessible, accessiblePlatforms: s.accessiblePlatforms || null,
			bounds: s.bounds || null, platformIds: s.platformIds || [],
			parts: [], partWalks: [], platformDistances: [],
		});
	}
	state.plan.graph = null;
}

function applyMapdata(md) {
	state.mapdata = md;
	// THROUGH RUNNING (feature 7). Newer mapdata publishes the collapsed termini: route
	// `from` arriving at `platform` continues as route `to` on the SAME physical train.
	// An older payload simply has no field, which is an empty list, not an error.
	state.throughRuns = (Array.isArray(md.throughRuns) ? md.throughRuns : [])
		.filter((t) => t && t.from && t.to && t.platform && t.from !== t.to)
		.map((t) => ({ from: String(t.from), to: String(t.to), platform: String(t.platform) }));
	for (const r of md.routes || []) {
		let rt = state.routes.get(r.id);
		if (!rt) {
			rt = { id: r.id, name: r.name, display: routeBase(r.name), dest: routeDest(r.name),
				number: r.number || "", color: r.color || 0, hex: colorHex(r.color), hidden: !!r.hidden };
			state.routes.set(r.id, rt);
		}
		rt.mode = r.mode || "train";
		rt.routeType = r.routeType || null;          // normal | light_rail | high_speed, or our apm | bus (newer servers)
		// the Line style editor's bullet (text / shape / lettering) — routeLabelInfo reads
		// these; they used to be dropped here, so Map+ never showed a styled bullet
		rt.bulletLabel = r.bulletLabel != null ? String(r.bulletLabel) : null;
		rt.bulletShape = r.bulletShape || null;
		rt.bulletText = r.bulletText || null;
		rt.platforms = r.platforms || [];
		rt.legs = r.legs || [];
		rt.durations = r.durations || [];
		rt.durationsValid = !!r.durationsValid;
		rt.headwayMs = r.headwayMs || 0;
	}

	for (const s of md.stations || []) {
		let st = state.stations.get(s.id);
		if (!st) {
			st = { id: s.id, name: s.name, display: firstLang(s.name), color: s.color || 0,
				hex: colorHex(s.color), bounds: null, platformIds: [], parts: [], partWalks: [], platformDistances: [] };
			state.stations.set(s.id, st);
		}
		if (s.accessible !== undefined) st.accessible = !!s.accessible;
		if (s.accessiblePlatforms) st.accessiblePlatforms = s.accessiblePlatforms;
		// exits are a newer mapdata field: absent on older payloads, so never overwrite
		// what a previous payload gave us with nothing
		if (Array.isArray(s.exits)) st.exits = s.exits;
		// the scanned walking layout (feature 12), when the station has been scanned
		if (s.layout !== undefined) st.layout = normalizeLayout(s.layout);
		st.accessibleSource = s.accessibleSource || null;
		// where the exits ARE: every Exit Marker pinned to one (feature 11), tied to the
		// layout's anchors; a station with no pinned exit walks through the street
		// openings its scan found instead
		st.exitPoints = exitPointsOf(st.exits, st.layout);
		st.partWalks = s.partWalks || [];
		st.platformDistances = s.platformDistances || [];
		st.platformDistancesTruncated = !!s.platformDistancesTruncated;

		// platforms carried by mapdata fill in anything the network payload lacked
		for (const p of s.platforms || []) {
			let pl = state.platforms.get(p.id);
			if (!pl) {
				pl = { id: p.id, name: "", stationId: s.id, xz: [0, 0], y: 0, dir: [1, 0], routeIds: [] };
				state.platforms.set(p.id, pl);
			}
			pl.stationId = s.id;
			if (p.mid) { pl.xz = [p.mid[0], p.mid[2]]; pl.y = p.mid[1]; }
			if (p.accessible !== undefined) pl.accessible = !!p.accessible;
			if (p.dwellMs !== undefined) pl.dwellMs = p.dwellMs;
			if (!st.platformIds.includes(p.id)) st.platformIds.push(p.id);
		}

		st.parts = (s.parts || []).map((part, i) => ({
			id: part.id || `${s.id}:${i}`,
			index: i,
			// `name` is not in the API contract; demo data supplies it and real payloads
			// fall back to a height-delta sub-label computed in prepareGeometry().
			name: part.name || null,
			platforms: part.platforms || [],
			x: part.centroid ? part.centroid[0] : 0,
			z: part.centroid ? part.centroid[2] : 0,
			y: part.y || 0,
		}));
		for (const part of st.parts) for (const pid of part.platforms) {
			const pl = state.platforms.get(pid);
			if (pl) pl.partId = part.id;
		}
	}

	// PLACES (feature 11): named points of interest from Place Marker blocks and /place.
	// Absent on older payloads, which simply means no places.
	state.places = (Array.isArray(md.places) ? md.places : [])
		.filter((p) => p && p.id && Array.isArray(p.pos) && p.pos.length >= 3)
		.map((p) => ({
			id: String(p.id), name: String(p.name || "Place"), category: String(p.category || "other"),
			color: Number.isFinite(p.color) ? colorHex(p.color) : "#8a8a94",
			description: String(p.description || ""),
			x: +p.pos[0], y: +p.pos[1], z: +p.pos[2], radius: Math.max(0, +p.radius || 0),
		}));

	// STREETS + AREAS: City Builder Tools roads / districts / cities and hand-named
	// streets (StreetData on the server). Absent on older payloads = none.
	state.streets = (Array.isArray(md.streets) ? md.streets : [])
		.filter((r) => r && Array.isArray(r.pts) && r.pts.length >= 2)
		.map((r) => {
			const pts = r.pts.map((p) => [+p[0], +p[1]]);
			return { id: String(r.id), name: String(r.name || ""), kind: String(r.kind || "street"), lanes: +r.lanes || 2,
				pts, bbox: bboxOf(pts), len: polylineLength(pts) };
		});
	state.areas = buildAreaNames(Array.isArray(md.areas) ? md.areas : []);

	// route ids per platform: mapdata is authoritative about which route calls where
	for (const rt of state.routes.values()) {
		for (const pid of rt.platforms) {
			const pl = state.platforms.get(pid);
			if (pl && !pl.routeIds.includes(rt.id)) pl.routeIds.push(rt.id);
		}
	}
	state.plan.graph = null;
}

/* ============================================================================
 * 4b. LIVE vs SAVED — reconnecting, the offline snapshot, Refresh, the offline copy
 * ----------------------------------------------------------------------------
 * The page is LIVE while its server answers. When it does not (game closed, server
 * down, an offline copy opened from disk) it shows the newest SAVED map it has — the
 * snapshot an offline copy carries, or the one this browser kept in IndexedDB the last
 * time it was live — and keeps looking for the server; the moment it answers (and is
 * the same world: ping's worldId) the map goes live without losing the view.
 * ========================================================================== */

/** How long a ping may take before the server counts as unreachable. */
const PING_TIMEOUT_MS = 3500;
/** While showing a saved map, how often to look for the server again. */
const RECONNECT_MS = 10000;
/** While live, the kept snapshot is rewritten at most this often (and on every Refresh). */
const SNAPSHOT_EVERY_MS = 5 * 60000;
const SNAP_DB = "sa_mapplus", SNAP_STORE = "snapshots";

/** A page asset: inlined in an offline copy, a sibling file on the served page. */
function assetUrl(name) {
	return (OFFLINE && OFFLINE.assets && OFFLINE.assets[name]) || name;
}

/** The server's /dispatch/ address this page belongs to — also the snapshot's key. */
function serverBase() {
	if (OFFLINE && OFFLINE.server) return OFFLINE.server;
	return location.origin + location.pathname.replace(/[^/]*$/, "");
}

function hostLabel() {
	try { return new URL(serverBase()).host || "the server"; } catch (e) { return "the server"; }
}

async function fetchTimeout(url, ms) {
	const ctl = typeof AbortController === "function" ? new AbortController() : null;
	const timer = ctl ? setTimeout(() => ctl.abort(), ms) : 0;
	try {
		return await fetch(url, ctl ? { cache: "no-store", signal: ctl.signal } : { cache: "no-store" });
	} finally {
		if (timer) clearTimeout(timer);
	}
}

/**
 * API bases to try, the page's own first. An offline copy of a SINGLEPLAYER world also
 * tries the next ports: MTR starts its webserver on the first free port from 8888, so the
 * same world can come back on another one. The worldId check keeps it from going live
 * against a different world.
 */
function apiCandidates() {
	const own = OFFLINE && OFFLINE.server ? OFFLINE.server + "api" : "api";
	const list = [own];
	if (OFFLINE && OFFLINE.server) {
		try {
			const u = new URL(OFFLINE.server);
			if (/^(localhost|127\.0\.0\.1|\[::1\])$/i.test(u.hostname)) {
				for (let port = 8888; port <= 8897; port++) {
					if (String(port) !== u.port) list.push(`${u.protocol}//${u.hostname}:${port}${u.pathname}api`);
				}
			}
		} catch (e) { /* not a URL: the saved address only */ }
	}
	return list;
}

/** The first server that answers ping and is this page's world, as {api, ping}; else null. */
async function findServer() {
	const want = (OFFLINE && OFFLINE.worldId) || "";
	for (const api of apiCandidates()) {
		try {
			const res = await fetchTimeout(`${api}/ping`, PING_TIMEOUT_MS);
			if (!res.ok) continue;
			const body = await res.json();
			const p = body.data || body;
			if (want && p.worldId && p.worldId !== want) continue;
			return { api, ping: p };
		} catch (e) { /* unreachable — try the next */ }
	}
	return null;
}

/** Go live: find the server and load from it. True on success. */
async function connectLive() {
	if (state.connecting || DEMO) return false;
	state.connecting = true;
	const fromSaved = !state.live && !!state.offlineSnap && !!state.network;
	try {
		const found = await findServer();
		if (!found) return false;
		const p = found.ping;
		if (p.schemaVersion && p.schemaVersion !== SCHEMA_VERSION) {
			showBanner(`Schema mismatch: server v${p.schemaVersion}, map v${SCHEMA_VERSION} — update the mod or hard-refresh`);
		}
		API = found.api;
		const dims = p.dimensions || [];
		const sameWorlds = dims.length === state.dims.length && dims.every((d, i) => d === state.dims[i]);
		state.dims = dims;
		state.updateMillis = p.updateMillis || 333;
		state.worldId = p.worldId || "";
		state.worldName = p.worldName || "";
		state.live = true;
		if (fromSaved && sameWorlds) {
			// coming back from the saved map: swap the data under the rider's view
			await reloadData(false, true);
			openStream();
			hideBanner();
			navShowToast("Connected — the map is live again", "ok");
		} else {
			await loadDimension(clamp(state.prefs.dim | 0, 0, Math.max(0, state.dims.length - 1)));
		}
		state.offlineSnap = null;
		renderDataUi();
		return true;
	} catch (e) {
		state.live = false;
		return false;
	} finally {
		state.connecting = false;
	}
}

function scheduleReconnect() {
	if (state.reconnectTimer) return;
	state.reconnectTimer = setInterval(async () => {
		if (state.live) { clearInterval(state.reconnectTimer); state.reconnectTimer = 0; return; }
		if (document.hidden) return;
		if (await connectLive()) { clearInterval(state.reconnectTimer); state.reconnectTimer = 0; }
	}, RECONNECT_MS);
}

/** The snapshot an offline copy was saved with, in the kept-snapshot shape. */
function embeddedSnapshot() {
	if (!OFFLINE || !Array.isArray(OFFLINE.data)) return null;
	return {
		key: serverBase(), savedAt: OFFLINE.savedAt || 0,
		worldId: OFFLINE.worldId || "", worldName: OFFLINE.worldName || "",
		dims: OFFLINE.dimensions || [], updateMillis: OFFLINE.updateMillis || 333,
		data: OFFLINE.data.map((d) => d ? { network: d.network, mapdata: d.mapdata, satmeta: d.satmeta } : null),
	};
}

/** Show the newest saved map there is. False when there is none. */
async function bootFromSnapshot() {
	const want = (OFFLINE && OFFLINE.worldId) || "";
	const options = [];
	const embedded = embeddedSnapshot();
	if (embedded) options.push(embedded);
	const kept = await snapLoad(serverBase());
	if (kept && Array.isArray(kept.data) && (!want || !kept.worldId || kept.worldId === want)) options.push(kept);
	if (!options.length) return false;
	options.sort((a, b) => (b.savedAt || 0) - (a.savedAt || 0));
	const snap = options[0];
	state.offlineSnap = snap;
	state.live = false;
	state.dims = snap.dims || [];
	state.updateMillis = snap.updateMillis || 333;
	state.worldName = snap.worldName || "";
	try {
		await loadDimension(clamp(state.prefs.dim | 0, 0, Math.max(0, state.dims.length - 1)));
	} catch (e) {
		try { await loadDimension(0); } catch (e2) { state.offlineSnap = null; return false; }
	}
	setStatus("offline");
	showBanner(`Offline — showing the map as it was ${fmtSavedAt(snap.savedAt)}. It goes live by itself when ${hostLabel()} answers.`, "info");
	renderDataUi();
	return true;
}

function fmtSavedAt(ms) {
	if (!ms) return "when it was saved";
	const d = new Date(ms);
	const today = new Date();
	const sameDay = d.toDateString() === today.toDateString();
	return (sameDay ? "today" : "on " + d.toLocaleDateString()) + " at " + d.toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
}

function rememberPayloads(dim, network, mapdata, satmeta) {
	const prev = state.rawByDim[dim] || {};
	state.rawByDim[dim] = {
		network: network || prev.network || null,
		mapdata: mapdata || prev.mapdata || null,
		satmeta: satmeta || prev.satmeta || null,
	};
}

/** Keep what is on screen as this server's saved map (IndexedDB; any failure is silent). */
async function saveSnapshot(force) {
	if (DEMO || !state.live) return;
	if (!force && now() - state.snapSavedAt < SNAPSHOT_EVERY_MS) return;
	state.snapSavedAt = now();
	const kept = (await snapLoad(serverBase())) || null;
	const keptMatches = kept && Array.isArray(kept.data) && Array.isArray(kept.dims)
		&& kept.dims.length === state.dims.length && kept.dims.every((d, i) => d === state.dims[i]);
	const data = state.dims.map((d, i) => state.rawByDim[i] || (keptMatches ? kept.data[i] : null) || null);
	await snapPut({
		key: serverBase(), savedAt: now(), worldId: state.worldId, worldName: state.worldName,
		dims: state.dims.slice(), updateMillis: state.updateMillis, data,
	});
}

function snapDb() {
	if (state.snapDb) return state.snapDb;
	state.snapDb = new Promise((resolve) => {
		try {
			if (typeof indexedDB === "undefined" || !indexedDB) { resolve(null); return; }
			const req = indexedDB.open(SNAP_DB, 1);
			req.onupgradeneeded = () => req.result.createObjectStore(SNAP_STORE, { keyPath: "key" });
			req.onsuccess = () => resolve(req.result);
			req.onerror = () => resolve(null);
			req.onblocked = () => resolve(null);
		} catch (e) { resolve(null); }
	});
	return state.snapDb;
}

async function snapLoad(key) {
	const db = await snapDb();
	if (!db) return null;
	return new Promise((resolve) => {
		try {
			const req = db.transaction(SNAP_STORE, "readonly").objectStore(SNAP_STORE).get(key);
			req.onsuccess = () => resolve(req.result || null);
			req.onerror = () => resolve(null);
		} catch (e) { resolve(null); }
	});
}

async function snapPut(record) {
	const db = await snapDb();
	if (!db) return false;
	return new Promise((resolve) => {
		try {
			const tx = db.transaction(SNAP_STORE, "readwrite");
			tx.objectStore(SNAP_STORE).put(record);
			tx.oncomplete = () => resolve(true);
			tx.onerror = () => resolve(false);
			tx.onabort = () => resolve(false);
		} catch (e) { resolve(false); }
	});
}

/** The embedded basemap tiles of an offline copy for the current world: {"tx,tz": {m, c}}. */
function offlineTiles() {
	const d = OFFLINE && Array.isArray(OFFLINE.data) ? OFFLINE.data[state.dim] : null;
	return (d && d.tiles) || {};
}

/**
 * Refresh: rebuild the server's map data now (instead of up to a minute and a half of
 * caches), ask it to redraw the terrain tiles whose chunks were saved since they were
 * drawn, and re-plan. Not live: try to reconnect right away.
 */
async function refreshNow() {
	if (DEMO || state.refreshing) return;
	state.refreshing = true;
	setRefreshBusy(true);
	try {
		if (!state.live) {
			if (!(await connectLive())) navShowToast(`${hostLabel()} is not answering — still showing the saved map`, "err");
			return;
		}
		await reloadData(true, false);
		let basemap = "";
		try {
			const res = await fetchTimeout(`${API}/basemaprefresh?dimension=${state.dim}`, 5000);
			const body = await res.json();
			basemap = (body && body.basemap) || "";
		} catch (e) { /* an older server: data refresh only */ }
		if (state.plan.from && state.plan.to) replan(true);
		navShowToast(basemap === "started" ? "Map refreshed — redrawing changed terrain" : "Map refreshed", "ok");
		// the redrawn tiles land over the next seconds; pick them up without a reload
		if (basemap === "started" || basemap === "busy") {
			setTimeout(refetchNetwork, 12000);
			setTimeout(refetchNetwork, 40000);
		}
	} catch (e) {
		navShowToast("Refresh failed — the server did not answer", "err");
	} finally {
		state.refreshing = false;
		setRefreshBusy(false);
		renderDataUi();
	}
}

function setRefreshBusy(busy) {
	const btn = $("refreshBtn");
	if (btn && btn.classList) btn.classList.toggle("busy", !!busy);
}

function initDataUi() {
	const top = $("refreshBtn");
	if (top) top.onclick = () => refreshNow();
	const inCard = $("dataRefresh");
	if (inCard) inCard.onclick = () => refreshNow();
	initAiUi();
	renderDataUi();
}

/** The settings card's Data group: where the map comes from, and the offline copy links. */
function renderDataUi() {
	const note = $("dataNote");
	if (note) {
		note.textContent = DEMO ? "Demo data — nothing to refresh."
			: state.live ? `Live from ${hostLabel()}. Refresh updates now; changed terrain shows once the world has saved.`
			: state.offlineSnap ? `Showing the map saved ${fmtSavedAt(state.offlineSnap.savedAt)}. It reconnects to ${hostLabel()} by itself.`
			: `Not connected to ${hostLabel()} — retrying.`;
	}
	for (const [id, satellite] of [["saveOffline", false], ["saveOfflineSat", true]]) {
		const a = $(id);
		if (!a || !a.classList) continue;
		const can = state.live && !DEMO;
		a.classList.toggle("off", !can);
		if (can) a.setAttribute("href", `${API}/offline?download=1${satellite ? "&satellite=1" : ""}`);
		else a.removeAttribute("href");
	}
}

/* ----------------------------------------------------------------------------
 * 4a. SATELLITE BASEMAP (feature 5) — tile index, tile maths, tile loading
 * --------------------------------------------------------------------------
 * The server scans the world into square PNG tiles and publishes an index:
 *
 *   scale        blocks per sample = blocks per PNG pixel      (2)
 *   tileSamples  pixels per tile edge                          (256)
 *   originX/Z    world coords of pixel (0,0) of tile (0,0); always multiples of 512
 *
 * so one tile covers scale x tileSamples = 512 blocks square, and
 *
 *   world -> tile:  gx = floor((worldX - originX) / scale); tx = floor(gx / tileSamples)
 *   tile  -> world: worldX = originX + (tx * tileSamples + px) * scale
 *
 * Everything below is that arithmetic and nothing else; the drawing (section 7) just
 * turns a tile extent into a screen rect. `+z` is south, i.e. down-screen, like the
 * rest of the map.
 * ------------------------------------------------------------------------- */

/** Blocks covered by one tile edge. */
function satTileSpan(meta) {
	return (meta && meta.scale ? meta.scale : 2) * (meta && meta.tileSamples ? meta.tileSamples : 256);
}

/** World point -> {tx, tz, px, pz}: which tile it is in, and where inside it. */
function satTileOf(meta, worldX, worldZ) {
	const scale = (meta && meta.scale) || 2;
	const n = (meta && meta.tileSamples) || 256;
	const ox = (meta && meta.originX) || 0, oz = (meta && meta.originZ) || 0;
	const gx = Math.floor((worldX - ox) / scale), gz = Math.floor((worldZ - oz) / scale);
	const tx = Math.floor(gx / n), tz = Math.floor(gz / n);
	return { tx, tz, px: gx - tx * n, pz: gz - tz * n };
}

/** Tile pixel -> the world coordinate of that pixel's top-left corner. */
function satWorldOf(meta, tx, tz, px, pz) {
	const scale = (meta && meta.scale) || 2;
	const n = (meta && meta.tileSamples) || 256;
	return [
		((meta && meta.originX) || 0) + (tx * n + px) * scale,
		((meta && meta.originZ) || 0) + (tz * n + pz) * scale,
	];
}

/** The world rectangle a tile covers: [x0, z0, x1, z1], half-open at x1/z1. */
function satTileExtent(meta, tx, tz) {
	const span = satTileSpan(meta);
	const [x0, z0] = satWorldOf(meta, tx, tz, 0, 0);
	return [x0, z0, x0 + span, z0 + span];
}

function satEnabled() {
	return state.prefs.basemap === "satellite";
}

/** Is there actually imagery to draw? (satellite selected but never scanned = no) */
function satHasTiles() {
	return !!(state.satmeta && state.satmeta.available && state.satmeta.tiles.length);
}

function satKey(tx, tz) { return tx + "," + tz; }

/**
 * The tile index changed? The server's own `scannedAt` stamp
 * decides, and a first payload counts as a change as soon as it carries tiles.
 */
function satmetaChanged(current, payload) {
	if (!payload) return false;
	if (!current) return !!payload.available && (payload.tiles || []).length > 0;
	return (payload.scannedAt || 0) !== (current.scannedAt || 0);
}

function applySatmeta(meta) {
	if (!meta) return;
	const prev = state.satmeta;
	const oldTiles = state.satTiles;
	const tiles = (meta.tiles || []).filter((t) => Array.isArray(t) && t.length >= 2);
	// [tx, tz, drawnAt]: a tile is fetched again only when the server redrew it
	const versions = new Map();
	for (const t of tiles) versions.set(satKey(t[0], t[1]), t.length > 2 ? t[2] : 0);
	state.satmeta = {
		available: !!meta.available,
		dimension: meta.dimension,
		scannedAt: meta.scannedAt || 0,
		scale: meta.scale || 2,
		tileSamples: meta.tileSamples || 256,
		originX: meta.originX || 0,
		originZ: meta.originZ || 0,
		tiles,
		versions,
		bbox: meta.bbox || null,
		mask: !!meta.mask,               // this server writes class-mask tiles
		scanning: !!meta.scanning,
	};
	// A changed index drops every bitmap whose tile was redrawn (its drawnAt moved) or is
	// gone; the rest stay, so a refresh that redrew three tiles refetches three tiles. An
	// older server (no drawnAt) or a moved grid drops everything, as before.
	state.satTiles = new Map();
	const sameGrid = prev && prev.versions && prev.dimension === state.satmeta.dimension
		&& prev.scale === state.satmeta.scale && prev.tileSamples === state.satmeta.tileSamples
		&& prev.originX === state.satmeta.originX && prev.originZ === state.satmeta.originZ;
	if (sameGrid && oldTiles) {
		for (const [key, v] of versions) {
			const rec = oldTiles.get(key);
			if (rec && v && prev.versions.get(key) === v && (rec.ok || rec.maskOk)) state.satTiles.set(key, rec);
		}
	}
	state.satQueue = [];
	state.satInflight = 0;
	invalidateStatic();                  // either basemap may draw from these tiles
	maybeSatHint();
}

function satTileRecord(tx, tz) {
	const key = satKey(tx, tz);
	let rec = state.satTiles.get(key);
	if (!rec) {
		rec = { img: null, ok: false, failed: false, queued: false,
			mask: null, maskOk: false, maskFailed: false, maskQueued: false,
			styled: null, styledWith: null };
		state.satTiles.set(key, rec);
	}
	return rec;
}

/**
 * The colour (satellite) tile, or null while it is still coming / after a 404. Demo
 * mode paints its own (a canvas is a perfectly good drawImage source); the real page
 * fetches `api/sattile`, at most SAT_MAX_INFLIGHT at a time.
 */
function satTileImage(tx, tz) {
	const rec = satTileRecord(tx, tz);
	if (rec.ok) return rec.img;
	if (rec.failed || rec.queued) return null;
	if (DEMO) {
		try {
			rec.img = demoSatTile(tx, tz);
			rec.ok = !!rec.img;
		} catch (e) { rec.failed = true; }
		return rec.ok ? rec.img : null;
	}
	rec.queued = true;
	state.satQueue.push([tx, tz, "color"]);
	pumpSatQueue();
	return null;
}

/**
 * The class-mask tile STYLED for the current theme (a canvas), or null while it loads.
 * Styling happens once per tile per theme: the mask's red channel is a class code
 * (1 water, 2 woodland, 3 snow — the server's CLASS_* constants), painted with the
 * palette's fills; every other class stays transparent so the paper shows through.
 */
function maskTileCanvas(tx, tz) {
	const rec = satTileRecord(tx, tz);
	if (rec.maskOk) {
		if (!rec.styled || rec.styledWith !== PALETTE) {
			rec.styled = styleMask(rec.mask, state.satmeta ? state.satmeta.tileSamples : 256);
			rec.styledWith = PALETTE;
		}
		return rec.styled;
	}
	if (rec.maskFailed || rec.maskQueued) return null;
	if (DEMO) {
		try {
			rec.mask = demoMaskTile(tx, tz);
			rec.maskOk = !!rec.mask;
		} catch (e) { rec.maskFailed = true; }
		return rec.maskOk ? maskTileCanvas(tx, tz) : null;
	}
	rec.maskQueued = true;
	state.satQueue.push([tx, tz, "mask"]);
	pumpSatQueue();
	return null;
}

const MASK_WATER = 1, MASK_FOREST = 2, MASK_SNOW = 3, MASK_PAVED = 7;

/** The theme fill for one mask class, or null for "paper shows through". */
function maskClassColor(cls) {
	if (cls === MASK_WATER) return PALETTE.water;
	if (cls === MASK_FOREST) return PALETTE.forest;
	if (cls === MASK_SNOW) return PALETTE.snow;
	// roads the basemap scan found (grey/black concrete, asphalt): street white, unnamed
	if (cls === MASK_PAVED && !state.prefs.hideStreets) return PALETTE.street || null;
	return null;
}

function hexRgb(hex) {
	const h = String(hex || "").replace("#", "");
	if (h.length !== 6) return null;
	return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)];
}

/** Mask image → styled canvas (null when the environment has no real 2D context). */
function styleMask(img, n) {
	if (!img || typeof document === "undefined") return null;
	const cv = document.createElement("canvas");
	cv.width = n; cv.height = n;
	const g = cv.getContext("2d");
	if (!g || typeof g.getImageData !== "function") return null;
	g.drawImage(img, 0, 0, n, n);
	const data = g.getImageData(0, 0, n, n);
	if (!data || !data.data) return null;
	const d = data.data;
	const fills = [];
	for (let c = 0; c < 8; c++) fills.push(hexRgb(maskClassColor(c)));
	for (let i = 0; i < d.length; i += 4) {
		const f = d[i + 3] ? fills[d[i] < fills.length ? d[i] : 0] : null;
		if (!f) { d[i + 3] = 0; continue; }
		d[i] = f[0]; d[i + 1] = f[1]; d[i + 2] = f[2]; d[i + 3] = 255;
	}
	g.putImageData(data, 0, 0);
	return cv;
}

function pumpSatQueue() {
	while (state.satInflight < SAT_MAX_INFLIGHT && state.satQueue.length) {
		const [tx, tz, kind] = state.satQueue.shift();
		const rec = state.satTiles.get(satKey(tx, tz));
		if (!rec) continue;
		const isMask = kind === "mask";
		if (isMask) rec.maskQueued = false; else rec.queued = false;
		state.satInflight++;
		const img = new Image();
		img.onload = () => {
			if (isMask) { rec.mask = img; rec.maskOk = true; rec.styled = null; }
			else { rec.img = img; rec.ok = true; }
			state.satInflight--;
			pumpSatQueue();
			invalidateStatic();
		};
		img.onerror = () => {
			if (isMask) rec.maskFailed = true; else rec.failed = true;   // 404 = never scanned; never retried
			state.satInflight--;
			pumpSatQueue();
		};
		if (!state.live && OFFLINE) {
			// the saved map: tiles come out of the offline copy itself
			const saved = offlineTiles()[satKey(tx, tz)];
			const uri = saved && (isMask ? saved.m : saved.c);
			if (!uri) { img.onerror(); continue; }
			img.src = uri;
			continue;
		}
		// an offline copy that went live reads the server cross-origin; the mask is read
		// back with getImageData, which needs a CORS-clean image (sattile sends ACAO *)
		if (OFFLINE) img.crossOrigin = "anonymous";
		const v = state.satmeta && state.satmeta.versions ? state.satmeta.versions.get(satKey(tx, tz)) : 0;
		img.src = `${API}/sattile?dimension=${state.dim}&tx=${tx}&tz=${tz}` + (isMask ? "&kind=mask" : "")
			+ (v ? `&v=${v}` : "");
	}
}

function maybeSatHint() {
	const el = $("satHint");
	if (!el || !el.classList) return;
	const need = satEnabled() && !(state.satmeta && state.satmeta.available);
	if (!need) { el.classList.add("hidden"); return; }
	if (state.satHintAt) return;               // already shown once this session
	state.satHintAt = now();
	el.textContent = "No basemap scan yet — run /dispatch basemap scan";
	el.classList.remove("hidden");
	setTimeout(() => { if (el.classList) el.classList.add("hidden"); }, SAT_HINT_MS);
}

/* ============================================================================
 * 5. geometry preparation (legs -> ribbons -> glyphs -> labels)
 * ========================================================================== */

function prepareGeometry() {
	ensureParts();
	indexParts();
	buildLegs();
	buildLines();
	state.streetPairs = null;      // recomputed once below, then reused by buildGraph
	buildSegments();
	buildGlyphs();
	buildWalks();
	buildStreetLinks();
	state.plan.graph = null;
	rebuildSearchIndex();
	renderLayerList();
	invalidateStatic();
}

/** partId -> {part, station}, so segment building can reach a part centroid by id. */
function indexParts() {
	state.parts = new Map();
	for (const st of state.stations.values()) {
		for (const p of st.parts) state.parts.set(p.id, { part: p, station: st });
	}
}

function partCentroid(partId) {
	const rec = state.parts.get(partId);
	return rec ? [rec.part.x, rec.part.z] : null;
}
function partOfPlatform(platformId) {
	const pl = state.platforms.get(platformId);
	return pl ? pl.partId : null;
}
/** Canonical (order-independent) key for the pair of station parts a leg connects. */
function pairKeyOf(a, b) { return a < b ? a + ">" + b : b + ">" + a; }

/** Every station needs at least one part; stations without mapdata get one from bounds. */
function ensureParts() {
	for (const st of state.stations.values()) {
		splitStationParts(st);
		// the "main" part carries the station name; the others get a sub-label
		let main = st.parts[0];
		for (const p of st.parts) if (p.platforms.length > main.platforms.length) main = p;
		st.mainPartId = main.id;
		// a rider reads levels, not block offsets: dots above the main one are the
		// "Upper level" (and "Top level" above that), below it "Lower level" / "Bottom
		// level"; a dot on the main level says nothing — its service bullets name it
		const above = st.parts.filter((p) => p.id !== main.id && (p.y || 0) - (main.y || 0) > PART_LEVEL_DY)
			.sort((a, b) => a.y - b.y);
		const below = st.parts.filter((p) => p.id !== main.id && (main.y || 0) - (p.y || 0) > PART_LEVEL_DY)
			.sort((a, b) => b.y - a.y);
		for (const p of st.parts) {
			if (p.id === main.id) { p.sub = null; continue; }
			let level = "";
			const ia = above.indexOf(p), ib = below.indexOf(p);
			if (ia >= 0) level = ia === 0 ? "Upper level" : ia === above.length - 1 ? "Top level" : "Level " + (ia + 2);
			else if (ib >= 0) level = ib === 0 ? "Lower level" : ib === below.length - 1 ? "Bottom level" : "Level -" + (ib + 1);
			p.sub = p.name || level;
		}
		if (main.name) main.sub = null;
	}
}

/**
 * One station, several DOTS (section 4b — Thomas: "show stations like Albany as
 * multiple station dots connected by a white line with a black outline, so the tram,
 * metro and intercity services have space to breathe").
 *
 * The server's parts chained everything within 40 blocks and 12 of height into one
 * dot, which is how Albany's four levels (subway at y51/57, light rail at y66 thirty
 * blocks east, intercity at y70) became a single knot of eleven lines. Here a station's
 * platforms are regrouped: platforms of ONE LINE (colour) or one route always share a
 * dot (a line is one dot at a station), and beyond that only platforms on the same
 * level (within PART_LEVEL_DY) and within PART_LINK blocks of each other merge. Every
 * pair of dots gets a walk (closest platforms, from the published platform distances),
 * trimmed to a minimum spanning tree so the bars chain rather than triangulate.
 */
function splitStationParts(st) {
	const platformOf = (id) => { const pl = state.platforms.get(id); return pl && pl.xz ? pl : null; };
	if (!st.parts.length) {
		const b = st.bounds;
		const pts = st.platformIds.map(platformOf).filter(Boolean).map((p) => p.xz);
		let x, z;
		if (b) { x = (b[0] + b[3]) / 2; z = (b[2] + b[5]) / 2; }
		else if (pts.length) {
			x = pts.reduce((a, p) => a + p[0], 0) / pts.length;
			z = pts.reduce((a, p) => a + p[1], 0) / pts.length;
		} else return;
		st.parts = [{ id: st.id + ":0", index: 0, name: null, platforms: st.platformIds.slice(), x, z, y: b ? b[1] : 0 }];
	}
	const hexesOf = (pl) => {
		const out = new Set();
		for (const rid of pl.routeIds || []) { const rt = state.routes.get(rid); if (rt && rt.hex) out.add(rt.hex); }
		return out;
	};
	// sub-split each published part; a part that holds together keeps its id
	let split = false;
	const parts = [];
	for (const part of st.parts) {
		const pls = part.platforms.map(platformOf).filter(Boolean);
		if (pls.length < 2) { parts.push(part); continue; }
		const n = pls.length;
		const parent = pls.map((_, k) => k);
		const find = (k) => { while (parent[k] !== k) { parent[k] = parent[parent[k]]; k = parent[k]; } return k; };
		const hexes = pls.map(hexesOf);
		for (let a = 0; a < n; a++) {
			for (let b = a + 1; b < n; b++) {
				const pa = pls[a], pb = pls[b];
				let same = (pa.routeIds || []).some((r) => (pb.routeIds || []).includes(r));
				if (!same) for (const h of hexes[a]) if (hexes[b].has(h)) { same = true; break; }
				if (!same && Math.abs((pa.y || 0) - (pb.y || 0)) <= PART_LEVEL_DY
					&& Math.hypot(pa.xz[0] - pb.xz[0], pa.xz[1] - pb.xz[1]) <= PART_LINK) same = true;
				if (same) parent[find(a)] = find(b);
			}
		}
		const groups = new Map();
		for (let k = 0; k < n; k++) {
			const r = find(k);
			if (!groups.has(r)) groups.set(r, []);
			groups.get(r).push(pls[k]);
		}
		if (groups.size < 2) { parts.push(part); continue; }
		split = true;
		const subs = [...groups.values()].map((list) => ({
			platforms: list.map((q) => q.id),
			x: list.reduce((a, q) => a + q.xz[0], 0) / list.length,
			z: list.reduce((a, q) => a + q.xz[1], 0) / list.length,
			y: list.reduce((a, q) => a + (q.y || 0), 0) / list.length,
		}));
		// deterministic: the busiest dot first (it inherits the name), then west to east
		subs.sort((a, b) => b.platforms.length - a.platforms.length || a.x - b.x || a.z - b.z);
		// platforms without a position (unused sidings) ride with the busiest dot
		const orphans = part.platforms.filter((id) => !pls.some((q) => q.id === id));
		subs[0].platforms.push(...orphans);
		subs.forEach((sub, k) => parts.push({ id: part.id + (k ? "." + k : ""), name: k ? null : part.name || null,
			platforms: sub.platforms, x: sub.x, z: sub.z, y: sub.y }));
	}
	parts.forEach((part, k) => { part.index = k; });
	st.parts = parts;
	for (const part of st.parts) for (const pid of part.platforms) {
		const pl = state.platforms.get(pid);
		if (pl) pl.partId = part.id;
	}
	if (!split) return;                  // the server's own walks still name these parts
	// walks: closest platform pair per part pair, trimmed to a minimum spanning tree so
	// the bars chain rather than triangulate
	const known = new Map();
	for (const d of st.platformDistances || []) { known.set(d.a + "|" + d.b, d.dist); known.set(d.b + "|" + d.a, d.dist); }
	const between = (pa, pb) => {
		let best = Infinity;
		for (const ia of pa.platforms) for (const ib of pb.platforms) {
			let d = known.get(ia + "|" + ib);
			if (d === undefined) {
				const a = platformOf(ia), b = platformOf(ib);
				if (!a || !b) continue;
				d = Math.hypot(a.xz[0] - b.xz[0], a.xz[1] - b.xz[1], (a.y || 0) - (b.y || 0));
			}
			best = Math.min(best, d);
		}
		return Number.isFinite(best) ? best : Math.hypot(pa.x - pb.x, pa.z - pb.z);
	};
	const edges = [];
	for (let a = 0; a < st.parts.length; a++) for (let b = a + 1; b < st.parts.length; b++) {
		edges.push({ a, b, dist: between(st.parts[a], st.parts[b]) });
	}
	edges.sort((a, b) => a.dist - b.dist);
	const tree = st.parts.map((_, k) => k);
	const root = (k) => { while (tree[k] !== k) { tree[k] = tree[tree[k]]; k = tree[k]; } return k; };
	st.partWalks = [];
	for (const e of edges) {
		if (root(e.a) === root(e.b)) continue;
		tree[root(e.a)] = root(e.b);
		st.partWalks.push({ a: e.a, b: e.b, dist: Math.round(e.dist * 10) / 10 });
	}
}

/**
 * Orient and concatenate a leg's rails into one polyline.
 *
 * A rail's `points` have their own canonical direction, which need not agree with the
 * direction the route travels. For a multi-rail leg the FIRST rail is oriented so its
 * end sits nearest one of the second rail's endpoints; every following rail is flipped
 * if its far end is the closer one. A single-rail leg is oriented from the boarding
 * platform. Finally the whole chain is reversed if it clearly runs backwards relative
 * to the boarding platform (the global sanity check — it costs one comparison and
 * catches short platform rails whose local test is ambiguous).
 */
function chainRails(railIds, startAnchor) {
	const segs = [];
	for (const id of railIds) {
		const r = state.rails.get(id);
		if (r && r.pts.length >= 2) segs.push(r.pts);
	}
	if (!segs.length) return null;

	let first = segs[0];
	if (segs.length > 1) {
		const nxt = segs[1];
		const endA = first[0], endB = first[first.length - 1];
		const dB = Math.min(dist(endB, nxt[0]), dist(endB, nxt[nxt.length - 1]));
		const dA = Math.min(dist(endA, nxt[0]), dist(endA, nxt[nxt.length - 1]));
		if (dA < dB) first = first.slice().reverse();
	} else if (startAnchor) {
		if (dist(first[first.length - 1], startAnchor) < dist(first[0], startAnchor)) first = first.slice().reverse();
	}

	const out = first.slice();
	for (let i = 1; i < segs.length; i++) {
		let s = segs[i];
		const tail = out[out.length - 1];
		if (dist(tail, s[s.length - 1]) < dist(tail, s[0])) s = s.slice().reverse();
		out.push(...(dist(tail, s[0]) < 0.75 ? s.slice(1) : s));
	}

	if (startAnchor && out.length > 1) {
		const dStart = dist(out[0], startAnchor);
		const dEnd = dist(out[out.length - 1], startAnchor);
		if (dEnd + 8 < dStart) out.reverse();
	}
	return out;
}

/** Seconds for leg `i` of a route, honouring the two documented `durations` layouts. */
function legSeconds(rt, i, meters, speedKmh) {
	const d = rt.durations || [];
	if (rt.durationsValid && d.length > i && d[i] > 0) return d[i] / 1000;
	// MTR attributes an inbound leg to slot 0 for a depot's later routes: when the array
	// is one longer than the leg count, leg i's time lives at i+1.
	if (!rt.durationsValid && d.length === (rt.platforms || []).length && d.length > i + 1 && d[i + 1] > 0) {
		return d[i + 1] / 1000;
	}
	// estimate: 60 % of the line speed, never below half a minute
	const mps = Math.max(1, (speedKmh || 60) * 0.6 / 3.6);
	return Math.max(30, meters / mps);
}

function buildLegs() {
	state.legs.clear();
	for (const rt of state.routes.values()) {
		const plats = rt.platforms || [];
		for (let i = 0; i < plats.length - 1; i++) {
			const from = state.platforms.get(plats[i]);
			const to = state.platforms.get(plats[i + 1]);
			if (!from || !to) continue;
			const railIds = (rt.legs && rt.legs[i] && rt.legs[i].rails) ? rt.legs[i].rails : [];
			let pts = railIds.length ? chainRails(railIds, from.xz) : null;
			let straight = false;
			if (!pts || pts.length < 2) {
				// no baked rails (nothing generated yet, or an unreachable stop): the leg
				// is drawn as the straight line between the two platform midpoints.
				pts = [from.xz.slice(), to.xz.slice()];
				straight = true;
			}
			let speed = 0;
			for (const id of railIds) {
				const r = state.rails.get(id);
				if (r) speed = Math.max(speed, r.speed);
			}
			const meters = polylineLength(pts);
			state.legs.set(rt.id + "|" + i, {
				routeId: rt.id, i, from: from.id, to: to.id,
				pts, rails: straight ? [] : railIds, straight,
				meters, seconds: legSeconds(rt, i, meters, speed),
			});
		}
	}
}

/** Routes we actually paint (hidden ones only when the pref is on, modes the Layers
 *  list has switched off never). */
function visibleRoutes() {
	const out = [];
	for (const rt of state.routes.values()) {
		if (rt.hidden && !state.prefs.showHidden) continue;
		if (!rt.platforms || rt.platforms.length < 2) continue;
		if (!modeVisible(rt.mode || "train")) continue;
		out.push(rt);
	}
	return out;
}

/** Routes that exist for the rider, ignoring the Layers filter (lines, mode list). */
function candidateRoutes() {
	const out = [];
	for (const rt of state.routes.values()) {
		if (rt.hidden && !state.prefs.showHidden) continue;
		if (!rt.platforms || rt.platforms.length < 2) continue;
		out.push(rt);
	}
	return out;
}

function modeVisible(mode) { return !(state.prefs.hiddenModes || []).includes(mode || "train"); }

/** Every transport mode the loaded network actually contains (drives the Layers list). */
function modesPresent() {
	const s = new Set();
	for (const rt of candidateRoutes()) s.add(rt.mode || "train");
	return [...s].sort();
}

/* ----------------------------------------------------------------------------
 * 5a. THE LINE MODEL — colour alone defines a line
 * --------------------------------------------------------------------------
 * Every MTR route is DIRECTIONAL, so one real line is two routes (often four, with
 * express services) on two or more parallel tracks. Drawing per route produced the
 * braided ribbons and the "IN"/"OU" bullets Thomas saw. So: all routes sharing a
 * colour ARE one line, and a line's bullets are the distinct NORMALISED service
 * labels of its routes — "4 IN" and "4 OU" both read "4".
 * ------------------------------------------------------------------------- */

/** Standalone words that only ever say which way a service runs. */
const DIRECTION_TOKENS = new Set([
	"IN", "OUT", "OU", "IB", "OB", "NB", "SB", "EB", "WB", "UP", "DN", "DOWN",
	"INBOUND", "OUTBOUND", "NORTHBOUND", "SOUTHBOUND", "EASTBOUND", "WESTBOUND",
	"CW", "CCW",
]);
/** Arrow glyphs (and the fullwidth variants) MTR operators use as direction marks. */
const DIRECTION_ARROWS = /[←-⇿⬀-⬑⟵-⟺]/g;
const LABEL_SEPARATORS = /[\s\-‐-―_/\\|·,.:;()\[\]{}]+/;

/**
 * Strip direction tokens from a label, STRICTLY: "" when nothing survives.
 *
 * Only WHOLE words go, case-insensitively ("2 IN" -> "2", "A Inbound" -> "A"), never
 * substrings ("Ba" stays "Ba").
 */
function stripDirectionTokens(raw) {
	const src = String(raw == null ? "" : raw).trim();
	if (!src) return "";
	const words = src.replace(DIRECTION_ARROWS, " ").split(LABEL_SEPARATORS).filter(Boolean);
	const kept = words.filter((w) => !DIRECTION_TOKENS.has(w.toUpperCase()));
	return kept.join(" ").replace(/^[\s\-‐-―_/\\|·,.:;]+|[\s\-‐-―_/\\|·,.:;]+$/g, "").trim();
}

/** Strip direction tokens, keeping the original when that would leave nothing. */
function normalizeServiceLabel(raw) {
	const src = String(raw == null ? "" : raw).trim();
	return stripDirectionTokens(src) || src;
}

/** Characters of a route NAME used as a bullet when buildLines has not assigned one. */
const NAME_BULLET_CHARS = 3;

/** Words of a route name that say what it is rather than which one it is. */
const GENERIC_NAME_WORDS = new Set(["LINE", "ROUTE", "RAIL", "RAILWAY", "LIGHT", "LRT", "FERRY",
	"SHUTTLE", "EXPRESS", "LOCAL", "SERVICE", "BUS", "TRAM", "CABLE", "CAR", "LOOP", "METRO",
	"SUBWAY", "TRAIN", "THE", "LIMITED"]);

/** The word of a route name a bullet should be built from ("Village Light Rail" -> "Village"). */
function labelSourceWord(name) {
	const words = stripDirectionTokens(name).split(/\s+/).filter(Boolean);
	if (!words.length) return "";
	const specific = words.find((w) => !GENERIC_NAME_WORDS.has(w.toUpperCase()) && !/^\d+$/.test(w));
	return specific || words[0];
}

/**
 * The bullet text for one route, and whether it is a REAL service letter.
 *
 * number -> short destination -> name word. The number wins when it is not merely a
 * direction ("IN"/"OU" are how some operators name their two directions). A one- or
 * two-character destination ("BakerLink||D") is the letter the operator typed in the
 * wrong box and counts as real too. Otherwise the route's NAME supplies a word, and
 * buildLines turns each such word into the SHORTEST prefix no other line uses ("Village"
 * -> "V", "Bridge" -> "Br" when B is taken) so unnumbered lines get a bullet that is
 * unique across the map instead of a three-letter stub. Both directions share the word,
 * so they collapse to ONE bullet.
 */
/**
 * The line's bullet shape from the Line style editor (server field bulletShape)
 * rides the label as a suffix, the way express already did: "4*" = diamond,
 * "4#" = square, "4~" = hexagon. Applied after every naming rule below. A forced
 * white/black lettering (bulletText) is remembered per label for drawBullet.
 */
function routeLabelInfo(rt) {
	const info = routeLabelInfoBase(rt);
	const shape = rt && rt.bulletShape;
	const suffix = shape === "diamond" ? "*" : shape === "square" ? "#" : shape === "hexagon" ? "~" : "";
	if (suffix) info.label = bulletText(info.label) + suffix;
	if (rt && (rt.bulletText === "white" || rt.bulletText === "black")) bulletInks.set(info.label, rt.bulletText);
	return info;
}

/** Bullet label -> "white" | "black" for lines whose lettering is forced (else by brightness). */
const bulletInks = new Map();

function routeLabelInfoBase(rt) {
	// The Line style editor's own text wins over every naming rule.
	const custom = rt && rt.bulletLabel != null ? String(rt.bulletLabel).trim() : "";
	const num = rt && rt.number != null ? String(rt.number).trim() : "";
	if (custom) {
		// a route numbered "2*" under a line styled "2" is still the express diamond
		const mark = !rt.bulletShape && num.length === custom.length + 1 && num.startsWith(custom) ? num.slice(-1) : "";
		return { label: custom + (/[*#~]/.test(mark) ? mark : ""), strong: true, word: "" };
	}
	const fromNum = stripDirectionTokens(num);
	if (fromNum) return { label: fromNum, strong: true, word: "" };
	const dest = stripDirectionTokens(routeDest(rt && rt.name));
	if (dest && dest.length <= 2 && /^[A-Za-z0-9]+$/.test(dest)) return { label: dest, strong: true, word: "" };
	const name = (rt && (rt.display || rt.name)) || "";
	const word = labelSourceWord(routeBase(name) || name);
	if (word) {
		const assigned = state.weakLabels.get(word.toLowerCase());
		return { label: assigned || word.slice(0, NAME_BULLET_CHARS), strong: false, word };
	}
	return { label: num || name || "", strong: false, word: "" };
}

/** The bullet text for one route (see routeLabelInfo). */
function routeServiceLabel(rt) {
	return routeLabelInfo(rt).label;
}

/** Express services are written "4*" (a diamond on the map), square bullets "4#", hexagons "4~"; this is the text inside. */
const bulletText = (label) => String(label || "").replace(/[*#~]$/, "");
const bulletIsExpress = (label) => /\*$/.test(String(label || ""));
const bulletIsSquare = (label) => /#$/.test(String(label || ""));
const bulletIsHex = (label) => /~$/.test(String(label || ""));

/**
 * The lettering on a bullet: the line's forced ink, else black on a light line colour
 * (the N/Q/R/W yellow) and white on the rest — the same brightness rule as in game.
 */
function bulletInk(label, hex) {
	const forced = bulletInks.get(label);
	if (forced) return forced === "black" ? "#111" : "#fff";
	const n = parseInt(String(hex || "").replace("#", ""), 16);
	if (!Number.isFinite(n)) return "#fff";
	const r = (n >> 16) & 255, g = (n >> 8) & 255, b = n & 255;
	return (r * 299 + g * 587 + b * 114) / 1000 > 140 ? "#111" : "#fff";
}

/** One service bullet as HTML, in its shape and ink (map.css .bullet.b-diamond / b-square / b-hex). */
function bulletHtml(label, hex, extraClass, attrs) {
	const shape = bulletIsExpress(label) ? " b-diamond" : bulletIsSquare(label) ? " b-square"
		: bulletIsHex(label) ? " b-hex" : "";
	const text = bulletText(label);
	const long = text.length > 2 ? " b-long" : "";
	return `<span class="bullet${extraClass ? " " + extraClass : ""}${shape}${long}"${attrs ? " " + attrs : ""}`
		+ ` style="background:${hex};color:${bulletInk(label, hex)}">${esc(text)}</span>`;
}

/** "4" before "4*" before "4S": the base service first, its express diamond next, then variants. */
function compareServiceLabels(a, b) {
	const ba = bulletText(a), bb = bulletText(b);
	if (ba !== bb) return ba.localeCompare(bb, undefined, { numeric: true, sensitivity: "base" });
	const rank = (l) => (bulletIsExpress(l) ? 1 : bulletIsSquare(l) ? 2 : bulletIsHex(l) ? 3 : 0);
	return rank(a) - rank(b);
}

/* ---- near-identical colours are ONE line (feature: shade drift) ------------
 * A user who makes an inbound and an outbound route by hand often ends up with two
 * colours a few RGB points apart. Colour IS the line, so two shades that close have to
 * resolve to one, or the pair braids down the corridor as two "lines". Union-find over
 * the (tiny) set of route colours, joined when every channel is within
 * COLOR_MERGE_DELTA; the representative is the LOWEST colour int in the cluster, which
 * makes the choice deterministic. Merging is applied to the ROUTES themselves at
 * buildLines time, so segments, bullets, chips, the line view, planner leg colours and
 * vehicle pucks all agree without a single call site having to remember. */
const COLOR_MERGE_DELTA = 16;

function canonicaliseRouteColors(routes) {
	const ints = [...new Set(routes.map((rt) => (rt.color || 0) & 0xFFFFFF))].sort((a, b) => a - b);
	const parent = new Map(ints.map((v) => [v, v]));
	const find = (v) => {
		while (parent.get(v) !== v) { parent.set(v, parent.get(parent.get(v))); v = parent.get(v); }
		return v;
	};
	const near = (a, b) => Math.max(
		Math.abs(((a >> 16) & 255) - ((b >> 16) & 255)),
		Math.abs(((a >> 8) & 255) - ((b >> 8) & 255)),
		Math.abs((a & 255) - (b & 255))) <= COLOR_MERGE_DELTA;
	for (let i = 0; i < ints.length; i++) {
		for (let j = i + 1; j < ints.length; j++) {
			if (!near(ints[i], ints[j])) continue;
			const ra = find(ints[i]), rb = find(ints[j]);
			if (ra !== rb) parent.set(Math.max(ra, rb), Math.min(ra, rb));
		}
	}
	const canon = new Map();
	for (const v of ints) canon.set(v, find(v));
	return canon;
}

function buildLines() {
	state.lines = new Map();
	// resolve shade drift FIRST, over every route the payload knows (not just the
	// visible ones), so toggling a layer can never re-cluster the network's colours
	const canon = canonicaliseRouteColors([...state.routes.values()]);
	state.colorCanon = canon;
	for (const rt of state.routes.values()) {
		const rep = canon.get((rt.color || 0) & 0xFFFFFF);
		if (rep === undefined) continue;
		rt.color = rep;
		rt.hex = colorHex(rep);
	}
	state.weakLabels = new Map();
	bulletInks.clear();
	for (const rt of candidateRoutes()) {
		let line = state.lines.get(rt.hex);
		if (!line) {
			line = { hex: rt.hex, colorInt: (rt.color || 0) & 0xFFFFFF, routeIds: [], serviceLabels: [],
				modes: new Set(), nameWords: new Set() };
			state.lines.set(rt.hex, line);
		}
		line.routeIds.push(rt.id);
		line.modes.add(rt.mode || "train");
		const info = routeLabelInfo(rt);
		if (info.strong) {
			if (!line.serviceLabels.some((l) => l.toLowerCase() === info.label.toLowerCase())) {
				line.serviceLabels.push(info.label);
			}
		} else if (info.word) {
			line.nameWords.add(info.word);
			// keep the Line style shape on a name-derived bullet ("V~" = hexagon)
			const sfx = /[*#~]$/.exec(info.label);
			if (sfx) line.wordSuffix = sfx[0];
		}
	}
	// Name-derived bullets: only for lines with NO real service letter (a line whose
	// other route is lettered never grows a name stub beside it), each the shortest
	// prefix of its word that no bullet on the map already uses. Deterministic order so
	// the same network always yields the same letters.
	const taken = new Set();
	for (const line of state.lines.values()) for (const l of line.serviceLabels) taken.add(bulletText(l).toLowerCase());
	const ordered = [...state.lines.values()].sort((a, b) => a.colorInt - b.colorInt || (a.hex < b.hex ? -1 : 1));
	for (const line of ordered) {
		if (line.serviceLabels.length) continue;
		for (const word of [...line.nameWords].sort()) {
			let label = word;
			for (let n = 1; n <= word.length; n++) {
				if (!taken.has(word.slice(0, n).toLowerCase())) { label = word.slice(0, n); break; }
			}
			taken.add(label.toLowerCase());
			state.weakLabels.set(word.toLowerCase(), label);
			line.serviceLabels.push(label + (line.wordSuffix || ""));
		}
	}
	for (const line of state.lines.values()) line.serviceLabels.sort(compareServiceLabels);
	// re-key the forced lettering now that name-derived letters are final
	for (const rt of candidateRoutes()) routeLabelInfo(rt);
	return state.lines;
}

/** The bullets one colour shows ("4", "4*", "4S" …). */
function lineLabels(hex) {
	const line = state.lines.get(hex);
	return line ? line.serviceLabels.slice(0, MAX_LABEL_BULLETS) : [];
}

/* ----------------------------------------------------------------------------
 * 5b. polyline maths used by the schematic build
 * ------------------------------------------------------------------------- */

/** Even-arc-length resample to exactly n points (endpoints preserved). */
function resamplePolyline(pts, n) {
	const clean = [];
	for (const p of pts) {
		if (!clean.length || dist(clean[clean.length - 1], p) > 1e-9) clean.push([p[0], p[1]]);
	}
	if (!clean.length) return [];
	if (clean.length === 1) clean.push(clean[0].slice());
	const cum = [0];
	for (let i = 1; i < clean.length; i++) cum.push(cum[i - 1] + dist(clean[i - 1], clean[i]));
	const total = cum[cum.length - 1];
	const out = [];
	if (total <= 1e-9) {
		for (let i = 0; i < n; i++) out.push(clean[0].slice());
		return out;
	}
	let j = 1;
	for (let i = 0; i < n; i++) {
		const target = total * i / (n - 1);
		while (j < cum.length - 1 && cum[j] < target) j++;
		const span = cum[j] - cum[j - 1] || 1;
		const f = clamp((target - cum[j - 1]) / span, 0, 1);
		out.push([
			clean[j - 1][0] + (clean[j][0] - clean[j - 1][0]) * f,
			clean[j - 1][1] + (clean[j][1] - clean[j - 1][1]) * f,
		]);
	}
	return out;
}

/** Samples every ~`step` blocks along a polyline (coverage + companion tests). */
function sampleAlong(pts, step) {
	const len = polylineLength(pts);
	return resamplePolyline(pts, Math.max(2, Math.round(len / step) + 1));
}

function pointSegmentDist(p, a, b) {
	const vx = b[0] - a[0], vz = b[1] - a[1];
	const l2 = vx * vx + vz * vz;
	if (l2 <= 1e-12) return Math.hypot(p[0] - a[0], p[1] - a[1]);
	const t = clamp(((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2, 0, 1);
	return Math.hypot(p[0] - (a[0] + vx * t), p[1] - (a[1] + vz * t));
}

/** Nearest point on a polyline, with its distance. */
function nearestOnPolyline(p, pts) {
	let best = null, bestD = Infinity;
	for (let i = 1; i < pts.length; i++) {
		const a = pts[i - 1], b = pts[i];
		const vx = b[0] - a[0], vz = b[1] - a[1];
		const l2 = vx * vx + vz * vz;
		const t = l2 <= 1e-12 ? 0 : clamp(((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2, 0, 1);
		const q = [a[0] + vx * t, a[1] + vz * t];
		const d = Math.hypot(p[0] - q[0], p[1] - q[1]);
		if (d < bestD) { bestD = d; best = q; }
	}
	return { point: best, dist: bestD };
}

function pointPolylineDist(p, pts) {
	let best = Infinity;
	for (let i = 1; i < pts.length; i++) {
		const d = pointSegmentDist(p, pts[i - 1], pts[i]);
		if (d < best) best = d;
		if (best === 0) break;
	}
	return best;
}

function bboxOf(pts) {
	let a = Infinity, b = Infinity, c = -Infinity, d = -Infinity;
	for (const p of pts) {
		a = Math.min(a, p[0]); c = Math.max(c, p[0]);
		b = Math.min(b, p[1]); d = Math.max(d, p[1]);
	}
	return [a, b, c, d];
}

/**
 * Average N equally-sampled polylines pointwise. Each is first oriented to agree with
 * the first one — the in/out tracks of a line are usually stored in opposite
 * directions, and averaging them unflipped would fold the pair into a bowtie.
 */
function averagePolylines(list) {
	const ref = list[0];
	const n = ref.length;
	const acc = ref.map((p) => [p[0], p[1]]);
	for (let k = 1; k < list.length; k++) {
		let o = list[k];
		if (dist(ref[0], o[0]) + dist(ref[n - 1], o[n - 1]) > dist(ref[0], o[n - 1]) + dist(ref[n - 1], o[0])) {
			o = o.slice().reverse();
		}
		for (let i = 0; i < n; i++) { acc[i][0] += o[i][0]; acc[i][1] += o[i][1]; }
	}
	for (const p of acc) { p[0] /= list.length; p[1] /= list.length; }
	return acc;
}

/** Light 1-2-1 smoothing; endpoints are never moved. */
function smoothLightly(pts, passes = 1) {
	let cur = pts;
	for (let k = 0; k < passes; k++) {
		if (cur.length < 3) break;
		const out = [cur[0].slice()];
		for (let i = 1; i < cur.length - 1; i++) {
			out.push([
				(cur[i - 1][0] + 2 * cur[i][0] + cur[i + 1][0]) / 4,
				(cur[i - 1][1] + 2 * cur[i][1] + cur[i + 1][1]) / 4,
			]);
		}
		out.push(cur[cur.length - 1].slice());
		cur = out;
	}
	return cur;
}

/**
 * Pull the two ends of a segment onto the station-part centroids they connect. The
 * terminal samples are BLENDED rather than moved wholesale, so the segment bends into
 * the station instead of kinking; this is what turns a big throat (many same-colour
 * tracks fanning out across a station) into lines that meet at one point.
 */
/**
 * Blend a segment's ends onto the part centroids WITHOUT hooks: each end's full
 * correction delta is applied at the endpoint and decays smoothly (cosine) over
 * up to 45% of the segment's arc length. Translating by a decaying DELTA keeps
 * the polyline's direction monotone — the old approach lerped samples toward the
 * centroid POINT, which bunched them there and made the line double back on
 * itself at every station whose platforms sit laterally off the through track
 * (the "line goes back on itself" play-test report).
 */
/**
 * Export only: a main line is ~30 blocks wide on the sheet, so light rail running close
 * beside one in the world lands ON it (Albany's light rail stops and tracks sat under the
 * 1/2 and the A/D). `push(p)` moves a point out of every main corridor to the side it is
 * on (a clear spot whose links cross the fewest main lines); `crossings` /
 * `pathCrossings` count the main lines a link goes over. Points near a main station's glyph are left alone: lines run into the glyph there.
 */
function bgClearance(drawn, R, isBgPart) {
	const k = 1 / SCHEM_SHEET.scale;                 // blocks per px
	const unit = SCHEM_SHEET.lane * k, margin = (SCHEM_SHEET.width * 0.5 + 5) * k;
	const mains = [];
	for (const s of drawn) {
		if (s.secondary) continue;
		const q = R.segPaths.get(s.id);
		if (q && q.length >= 2) mains.push({ q, bb: bboxOf(q) });
	}
	const hubs = [];
	for (const [id] of state.parts) if (!isBgPart(id)) { const p = drawnPartPos(id); if (p) hubs.push(p); }
	const reach = unit * 4;
	const near = (p) => {
		const out = [];
		for (const m of mains) {
			if (p[0] < m.bb[0] - reach || p[0] > m.bb[2] + reach || p[1] < m.bb[1] - reach || p[1] > m.bb[3] + reach) continue;
			const r = nearestOnPolylineAt(p, m.q);
			if (r.dist < reach) out.push(Object.assign(r, { m }));
		}
		return out;
	};
	const atHub = (p, r = 2.2) => hubs.some((h) => Math.hypot(h[0] - p[0], h[1] - p[1]) < unit * r);
	// how far p is inside the main corridors (0 = clear), lanes counted where p is
	const inside = (p) => {
		const hits = near(p);
		let worst = 0;
		for (const h of hits) {
			const lanes = hits.filter((o) => Math.abs(o.dist - h.dist) < unit * 0.6).length;
			worst = Math.max(worst, lanes * unit * 0.5 + margin - h.dist);
		}
		return worst;
	};
	// main corridors a straight line a-b goes into (ends and glyphs excepted)
	const crossings = (a, b) => {
		const L = Math.hypot(b[0] - a[0], b[1] - a[1]), n = Math.max(4, Math.ceil(L / (unit * 0.25)));
		let c = 0, was = false;
		for (let i = 1; i < n; i++) {
			const q = [a[0] + (b[0] - a[0]) * i / n, a[1] + (b[1] - a[1]) * i / n];
			const now = !atHub(q, 1.1) && inside(q) > 0;
			if (now && !was) c++;
			was = now;
		}
		return c;
	};
	// a stop inside a corridor goes to a clear spot round it (a stop wedged between two
	// lines pushed out of one landed on the other): the nearest one whose links to the
	// stops it is joined to cross the fewest main lines
	const push = (p, nbrs, others) => {
		const crowded = (q) => (others || []).some((o) => Math.hypot(o[0] - q[0], o[1] - q[1]) < unit * 1.3);
		if (atHub(p) || (inside(p) <= 0 && !crowded(p))) return null;
		const step = unit * 0.25;
		let best = null, firstR = Infinity;
		for (let r = step; r <= unit * 6 && r <= firstR + unit * 2.5; r += step) {
			for (let a = 0; a < 24; a++) {
				const th = a / 24 * Math.PI * 2, q = [p[0] + Math.cos(th) * r, p[1] + Math.sin(th) * r];
				if (inside(q) > 0 || atHub(q) || crowded(q)) continue;
				firstR = Math.min(firstR, r);
				let cost = r / unit;
				for (const nb of nbrs || []) cost += 3 * crossings(q, nb);
				if (!best || cost < best.cost) best = { q, cost };
			}
		}
		return best ? best.q : null;
	};
	// main corridors a drawn path goes into
	const pathCrossings = (pts) => {
		let c = 0, was = false;
		for (let i = 1; i < pts.length - 1; i++) {
			const now = !atHub(pts[i], 1.1) && inside(pts[i]) > 0;
			if (now && !was) c++;
			was = now;
		}
		return c;
	};
	// true when every direction in dirs runs along the nearest main line at p
	const along = (p, dirs) => {
		if (!dirs.length) return false;
		const hits = near(p);
		if (!hits.length) return false;
		hits.sort((x, y) => x.dist - y.dist);
		const q = hits[0].m.q, i = clamp(Math.floor(hits[0].index), 0, q.length - 2);
		const tx = q[i + 1][0] - q[i][0], tz = q[i + 1][1] - q[i][1], tl = Math.hypot(tx, tz) || 1;
		return dirs.every((d) => Math.abs(d[0] * tx + d[1] * tz) / tl > 0.85);
	};
	return { push, crossings, pathCrossings, along, unit };
}


function snapEnds(pts, a, b) {
	const n = pts.length;
	if (n < 2) return pts;
	const cum = [0];
	for (let i = 1; i < n; i++) {
		cum.push(cum[i - 1] + Math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]));
	}
	const total = cum[n - 1] || 1;
	// 35% keeps the two end windows disjoint AND leaves the middle third of the
	// segment unwarped (each endpoint still lands EXACTLY on its centroid);
	// 48 blocks caps how far a long segment feels the station pull.
	const reach = Math.max(1e-6, Math.min(total * 0.35, 48));
	const ease = (t) => t >= 1 ? 0 : (Math.cos(Math.PI * Math.max(0, t)) + 1) / 2;
	if (a) {
		const dx = a[0] - pts[0][0], dz = a[1] - pts[0][1];
		for (let i = 0; i < n; i++) {
			const w = ease(cum[i] / reach);
			if (w <= 0) break;
			pts[i][0] += dx * w;
			pts[i][1] += dz * w;
		}
	}
	if (b) {
		const dx = b[0] - pts[n - 1][0], dz = b[1] - pts[n - 1][1];
		for (let i = n - 1; i >= 0; i--) {
			const w = ease((total - cum[i]) / reach);
			if (w <= 0) break;
			pts[i][0] += dx * w;
			pts[i][1] += dz * w;
		}
	}
	return pts;
}

/* ----------------------------------------------------------------------------
 * 5b-i. HAIRPIN / TURNING-LOOP TRUNCATION
 * --------------------------------------------------------------------------
 * Real track at a terminus turns the train round: a balloon loop, or a hairpin into a
 * relief siding. Drawn literally, the line runs past the station, loops the loop over
 * the glyph and comes back — the tangle in the mega-hub screenshot.
 *
 * A schematic line approaches its stop ONCE, straight in. So per end: walk in from the
 * OTHER end and find the first sample that comes within APPROACH_R of this end's
 * centroid — the moment the line first arrives. If the geometry after that point wanders
 * far further than the straight run in (arc length > APPROACH_OVERSHOOT x that straight
 * distance) it is a loop, not an approach, and it is cut off. The remaining end is then
 * snapped to the centroid by the usual blend.
 * ------------------------------------------------------------------------- */

/** Blocks: "the line has arrived at this station". */
const APPROACH_R = 28;
/** Arc length past the arrival point, as a multiple of the straight distance from it to
 *  the centroid, above which the tail is a loop rather than an approach. */
const APPROACH_OVERSHOOT = 1.6;

/**
 * Cut any turning loop off each end of a raw leg polyline. `ca`/`cb` are the centroids
 * of the parts at pts[0] and pts[n-1]. Returns a polyline (possibly the straight chord
 * when the whole thing sits inside one station's area).
 */
function truncateApproaches(pts, ca, cb) {
	let cur = pts.map((p) => [p[0], p[1]]);
	if (cur.length < 3) return cur;

	// the tail at the FAR end (pts[n-1] / cb)
	const cutTail = (line, c) => {
		if (!c) return line;
		const n = line.length;
		let k = -1;
		for (let i = 0; i < n; i++) if (dist(line[i], c) < APPROACH_R) { k = i; break; }
		if (k < 0 || k >= n - 1) return line;              // never gets near, or arrives last
		if (k < 2) return null;                            // the whole line is in the station
		let arc = 0;
		for (let i = k; i < n - 1; i++) arc += dist(line[i], line[i + 1]);
		const straight = dist(line[k], c);
		if (arc <= Math.max(4, straight * APPROACH_OVERSHOOT)) return line;
		return line.slice(0, k + 1);
	};

	let out = cutTail(cur, cb);
	if (out === null) return ca && cb ? [[ca[0], ca[1]], [cb[0], cb[1]]] : cur;
	// the head is the same problem seen from the other side
	out = cutTail(out.slice().reverse(), ca);
	if (out === null) return ca && cb ? [[ca[0], ca[1]], [cb[0], cb[1]]] : cur;
	out = out.slice().reverse();
	if (out.length < 2 || polylineLength(out) < 1) {
		return ca && cb ? [[ca[0], ca[1]], [cb[0], cb[1]]] : cur;
	}
	return out;
}

/* ----------------------------------------------------------------------------
 * 5b-ii. TANGENT-CONTINUOUS ARRIVALS — the station "folding" fix
 * --------------------------------------------------------------------------
 * snapEnds pulls each segment's end onto its station-part centroid independently, so
 * the two segments of a through station arrive from whatever direction their own track
 * happened to have. Where the centroid sits a few blocks off the through line that
 * leaves a small lens — the dark strand doubling back beside the glyph, and the hump on
 * an otherwise straight line, in the play-test shots.
 *
 * Fix: per (part, colour) the arrivals share ONE axis (double-angle mean of their
 * approach chords) and each terminal stretch is ROTATED about its endpoint until its
 * chord lies on that axis. Rotation is an isometry, so nothing bunches; the endpoint
 * itself never moves; and consecutive segments therefore leave the station collinear.
 * ------------------------------------------------------------------------- */

/**
 * Unit vector from one end of a polyline out along EXACTLY `reach` blocks of it
 * (interpolated within the sample it lands in — walking to the next sample instead
 * would overshoot the rigid part of the rotation window and leave the alignment short).
 */
function endApproachChord(pts, end, reach) {
	const n = pts.length;
	if (n < 2) return null;
	const start = end === 0 ? 0 : n - 1;
	const step = end === 0 ? 1 : -1;
	let acc = 0, i = start;
	let tip = pts[start];
	while (i + step >= 0 && i + step < n) {
		const j = i + step;
		const d = dist(pts[i], pts[j]);
		if (acc + d >= reach && d > 1e-9) {
			const f = (reach - acc) / d;
			tip = [pts[i][0] + (pts[j][0] - pts[i][0]) * f, pts[i][1] + (pts[j][1] - pts[i][1]) * f];
			break;
		}
		acc += d; i = j; tip = pts[j];
	}
	const vx = tip[0] - pts[start][0], vz = tip[1] - pts[start][1];
	const l = Math.hypot(vx, vz);
	return l < 1e-6 ? null : [vx / l, vz / l];
}

/**
 * Rotate a segment's terminal window about its endpoint: rigidly over the first `hold`
 * blocks (so the approach chord lands exactly on target) then easing to zero by `reach`.
 * Arc lengths are measured BEFORE anything moves, or the window would walk.
 */
function rotateEndWindow(pts, end, delta, hold, reach) {
	if (!delta || Math.abs(delta) < 1e-9 || reach <= hold) return;
	const n = pts.length;
	const order = [], acc = [];
	let a = 0;
	if (end === 0) {
		for (let i = 0; i < n; i++) { if (i) a += dist(pts[i - 1], pts[i]); order.push(i); acc.push(a); }
	} else {
		for (let i = n - 1; i >= 0; i--) { if (i < n - 1) a += dist(pts[i + 1], pts[i]); order.push(i); acc.push(a); }
	}
	const ox = pts[order[0]][0], oz = pts[order[0]][1];
	for (let k = 0; k < order.length; k++) {
		const d = acc[k];
		if (d >= reach) break;
		const w = d <= hold ? 1 : (Math.cos(Math.PI * (d - hold) / (reach - hold)) + 1) / 2;
		const ang = delta * w, c = Math.cos(ang), sn = Math.sin(ang);
		const p = pts[order[k]];
		const dx = p[0] - ox, dz = p[1] - oz;
		p[0] = ox + dx * c - dz * sn;
		p[1] = oz + dx * sn + dz * c;
	}
}

function alignEndTangents(drawn) {
	const groups = new Map();          // partId|hex -> [{seg, end}]
	for (const s of drawn) {
		for (const end of [0, 1]) {
			const k = (end === 0 ? s.partA : s.partB) + "|" + s.hex;
			let list = groups.get(k);
			if (!list) { list = []; groups.set(k, list); }
			list.push({ seg: s, end });
		}
	}
	for (const list of groups.values()) {
		if (list.length < 2) continue;                 // a terminus keeps its own approach
		const items = [];
		let sx = 0, sz = 0;
		for (const it of list) {
			const total = polylineLength(it.seg.pts);
			const hold = Math.min(total * ALIGN_HOLD_FRACTION, ALIGN_HOLD_MAX);
			const t = endApproachChord(it.seg.pts, it.end, hold);
			if (!t) continue;
			items.push({ seg: it.seg, end: it.end, total, hold, t });
			sx += t[0] * t[0] - t[1] * t[1];           // cos 2a
			sz += 2 * t[0] * t[1];                     // sin 2a
		}
		if (items.length < 2) continue;
		// how much the arrivals already agree on ONE axis: ~1 for a through station,
		// ~0 where the line genuinely turns a corner (which must stay a corner)
		if (Math.hypot(sx, sz) / items.length < ALIGN_COHERENCE) continue;
		const axis = Math.atan2(sz, sx) / 2;
		const ux = Math.cos(axis), uz = Math.sin(axis);
		for (const it of items) {
			const sgn = (it.t[0] * ux + it.t[1] * uz) >= 0 ? 1 : -1;
			let d = Math.atan2(uz * sgn, ux * sgn) - Math.atan2(it.t[1], it.t[0]);
			while (d > Math.PI) d -= 2 * Math.PI;
			while (d < -Math.PI) d += 2 * Math.PI;
			if (Math.abs(d) > ALIGN_MAX_TURN) continue;
			// rotate rigidly one sample PAST the chord, so the chord itself — which ends
			// mid-sample — is turned by the full angle and lands exactly on the axis
			const spacing = it.total / Math.max(1, it.seg.pts.length - 1);
			const rigid = it.hold + spacing;
			rotateEndWindow(it.seg.pts, it.end, d, rigid,
				Math.max(rigid * 1.15, Math.min(it.total * ALIGN_REACH_FRACTION, ALIGN_REACH_MAX)));
		}
	}
}

/* ----------------------------------------------------------------------------
 * 5b-iii. REFERENCE-CENTRELINE BUNDLING — a constant gap through corners
 * --------------------------------------------------------------------------
 * Each colour used to offset its OWN pair-averaged centreline. On a curve the two
 * centrelines disagree slightly (different tracks, different corner radii), so the
 * offsets fought and the bundle kinked and wobbled at the apex.
 *
 * Now, within a companion group, ONE geometry is the reference — the longest segment of
 * the lowest colour int, which is deterministic — and every companion it CONTAINS is
 * redrawn as a PARALLEL of that reference (see projectOntoReference): same shape, its
 * own lateral distance, its own endpoints. Two members of a bundle then share a shape,
 * so the gap between them can only change as slowly as their lateral offsets do —
 * corners included — while each still meets its own stations.
 *
 * References resolve in ascending colour int, so a chain (orange follows green follows
 * blue) lands everyone on the same geometry without any cycle risk.
 * ------------------------------------------------------------------------- */

function arcTable(pts) {
	const cum = [0];
	for (let i = 1; i < pts.length; i++) cum.push(cum[i - 1] + dist(pts[i - 1], pts[i]));
	return cum;
}

/** Arc-length parameter of the point on `pts` nearest `p`, with that distance. */
function paramOfNearest(p, pts, cum) {
	let best = Infinity, at = 0;
	for (let i = 1; i < pts.length; i++) {
		const a = pts[i - 1], b = pts[i];
		const vx = b[0] - a[0], vz = b[1] - a[1];
		const l2 = vx * vx + vz * vz;
		const t = l2 <= 1e-12 ? 0 : clamp(((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2, 0, 1);
		const d = Math.hypot(p[0] - (a[0] + vx * t), p[1] - (a[1] + vz * t));
		if (d < best) { best = d; at = cum[i - 1] + t * Math.sqrt(l2); }
	}
	return { dist: best, at };
}

function pointAtArc(pts, cum, target) {
	const total = cum[cum.length - 1];
	const t = clamp(target, 0, total);
	let i = 1;
	while (i < cum.length - 1 && cum[i] < t) i++;
	const span = cum[i] - cum[i - 1] || 1;
	const f = clamp((t - cum[i - 1]) / span, 0, 1);
	return [pts[i - 1][0] + (pts[i][0] - pts[i - 1][0]) * f, pts[i - 1][1] + (pts[i][1] - pts[i - 1][1]) * f];
}

/** Unit tangent of a polyline at an arc-length position. */
function tangentAtArc(pts, cum, target) {
	const total = cum[cum.length - 1];
	const h = Math.max(1e-3, Math.min(2, total / 64));
	const a = pointAtArc(pts, cum, clamp(target - h, 0, total));
	const b = pointAtArc(pts, cum, clamp(target + h, 0, total));
	const vx = b[0] - a[0], vz = b[1] - a[1];
	const l = Math.hypot(vx, vz);
	return l < 1e-9 ? [1, 0] : [vx / l, vz / l];
}

/**
 * Re-express `pts` as a PARALLEL of `refPts`.
 *
 * The segment's two ends are projected onto the reference (a nearest point is always a
 * perpendicular foot, so the vector from it to the end is a pure lateral offset). The
 * drawn geometry is then the reference walked at matching arc length, pushed out along
 * the reference's own normal by that offset, ramped linearly between the two ends.
 *
 * What that buys, in order of how much it mattered:
 *   - the drawn line has the REFERENCE's shape, so a bundle's members can never disagree
 *     around a corner: the gap is whatever the offsets say and it changes only slowly;
 *   - both endpoints land EXACTLY on the segment's own ends, so a line still meets its
 *     own station glyphs and consecutive segments still join;
 *   - a line that stops where the reference does not keeps its lateral distance instead
 *     of doglegging in to touch the reference and back out again.
 *
 * Returns null when the match is not like-for-like — the stretch found on the reference
 * is far shorter or longer than the segment itself — so nothing is ever stretched over a
 * corridor it does not actually run along.
 */
function projectOntoReference(pts, refPts) {
	const n = pts.length;
	if (n < 3 || !refPts || refPts.length < 2) return null;
	const cum = arcTable(refPts);
	if (cum[cum.length - 1] < 1e-6) return null;
	const p0 = paramOfNearest(pts[0], refPts, cum);
	const p1 = paramOfNearest(pts[n - 1], refPts, cum);
	const span = Math.abs(p1.at - p0.at);
	const own = polylineLength(pts);
	if (own < 1e-6 || span < own * 0.55 || span > own * 1.8) return null;
	const lateral = (p, at) => {
		const q = pointAtArc(refPts, cum, at);
		const t = tangentAtArc(refPts, cum, at);
		return (p[0] - q[0]) * -t[1] + (p[1] - q[1]) * t[0];       // signed, on the normal
	};
	const d0 = lateral(pts[0], p0.at), d1 = lateral(pts[n - 1], p1.at);
	if (Math.abs(d0) > CORRIDOR_TOL * 2 || Math.abs(d1) > CORRIDOR_TOL * 2) return null;
	const out = [];
	for (let i = 0; i < n; i++) {
		const u = i / (n - 1);
		const at = p0.at + (p1.at - p0.at) * u;
		const q = pointAtArc(refPts, cum, at);
		const t = tangentAtArc(refPts, cum, at);
		const d = d0 + (d1 - d0) * u;
		out.push([q[0] - t[1] * d, q[1] + t[0] * d]);
	}
	// the ends are perpendicular feet, so this is exact — but pin them anyway, because
	// "the line meets its own station" is the one property that must never drift
	out[0] = [pts[0][0], pts[0][1]];
	out[n - 1] = [pts[n - 1][0], pts[n - 1][1]];
	return out;
}

/** Resolve every drawn segment's DRAWN geometry (`drawPts`); `pts` stays the segment's
 *  own pair-averaged centreline, which is what coverage and hit tests reason about. */
function buildDrawGeometry(all) {
	// Canonical form: uniform arc-length sampling. A borrower reads its reference at
	// uniform positions, so the two coincide EXACTLY only if the reference is uniform
	// too — and after the end-tangent rotation `pts` no longer is.
	for (const s of all) {
		s.drawPts = resamplePolyline(s.pts, SEG_SAMPLES);
		s.drawBbox = bboxOf(s.drawPts);
		s.refId = null;
	}
	const order = all.filter((s) => !s.suppressed)
		.sort((a, b) => a.colorInt - b.colorInt || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
	for (const s of order) {
		if (s.count < 2) continue;
		let ref = null;
		for (const o of s.companionSegs) {
			if (o.suppressed || o.colorInt >= s.colorInt) continue;
			if (((s.nearFrac && s.nearFrac.get(o)) || 0) < REF_CONTAIN_FRACTION) continue;
			if (!ref || o.colorInt < ref.colorInt || (o.colorInt === ref.colorInt && o.len > ref.len)) ref = o;
		}
		if (!ref) continue;
		const pts = projectOntoReference(s.drawPts, ref.drawPts);
		if (!pts) continue;
		s.drawPts = pts;
		s.drawBbox = bboxOf(pts);
		s.refId = ref.id;
	}
	// "Schematic layout": stations move a little and every line is redrawn as a
	// Hertz-style flowing stroke (schematic.js); otherwise "Straighten lines" (default
	// on) redraws the same segments at 45-degree angles between fixed stations
	state.schem = null;
	// light rail, monorail, cable car and ferry are BACKGROUND lines on every look (the
	// Hertz way: thin, square stops, quiet names), not only on the schematic sheet
	markSecondaryLines(all);
	// the 2026 MTA look lays the lines out dead straight (mtamap.js) while its export runs
	if (typeof window !== "undefined" && window.MtaMap && window.MtaMap.active) window.MtaMap.layout(all);
	else if (schemWanted()) applySchematic(all);
	else if (!state.prefs.rawLines) straightenSegments(all);
}

/* ----------------------------------------------------------------------------
 * 5b-iv. STRAIGHTEN LINES — octilinear ribbons (prefs.rawLines switches it off)
 * --------------------------------------------------------------------------
 * A printed transit map runs its lines at 0 / 45 / 90 / 135 degrees. The stations do NOT
 * move (the basemap has to keep lining up with them), so what is straightened is the PATH
 * between two fixed station parts:
 *
 *   1. STATION AXES. At each part the arrivals are clustered by direction (any colour: a
 *      trunk shares one axis) and each cluster's mean axis is snapped to a 45-degree
 *      multiple. A segment prefers to leave its station along that axis, so a line runs
 *      THROUGH a dot and bends between stations, not at them.
 *   2. ROUTE. Per segment, the best of: the straight chord (when it is within
 *      OCT_STRAIGHT_DEG of a 45 multiple anyway), two legs, or three legs, scored by how
 *      far the real centreline strays from it plus penalties for bends, right angles and
 *      leaving a station off its axis. If the best still strays more than octDevMax(), the
 *      centreline is cut at its worst point and both halves are routed (twice at most), so
 *      a line that really bows round a lake still bows.
 *   3. BUNDLES. Longest first; a segment that runs inside an already straightened
 *      companion's corridor is drawn as an exact PARALLEL of that companion's legs (its own
 *      ends, a 45-degree jog where the two lateral distances differ), so a bundle turns
 *      together and the per-sample lanes (assignLocalSlots) still sit side by side.
 *   4. The corners stay sharp in world space; ribbonScreenPath rounds them in screen
 *      space, each lane with its own radius about ONE centre, so lanes stay concentric.
 *
 * `rawDraw` keeps the unstraightened geometry and `octMap` maps positions along it onto
 * the straightened path: that is how a train (interpolated on real rails) rides its line.
 * ------------------------------------------------------------------------- */

/** A chord this close to a 45-degree multiple (and this little off sideways, blocks) is
 *  drawn as the plain straight line — a two-block jog would only read as a kink. */
const OCT_STRAIGHT_DEG = 4;
const OCT_STRAIGHT_LATERAL = 12;
/** Segments shorter than this (blocks) are always the straight chord. */
const OCT_MIN_LEN = 14;
/** Arrivals at a part within this of each other (undirected) share one axis. */
const OCT_AXIS_CLUSTER = 25 * Math.PI / 180;
/** A companion's end may sit this far past the end of the reference it borrows. */
const OCT_PARALLEL_EXTEND = 40;
/** A companion's sideways step smaller than this (blocks) is taken at its far station. */
const OCT_END_JOG = 3;
const OCT_VEC = [];
for (let k = 0; k < 8; k++) {
	const a = k * Math.PI / 4;
	OCT_VEC.push([Math.round(Math.cos(a) * 1e9) / 1e9 || 0, Math.round(Math.sin(a) * 1e9) / 1e9 || 0]);
}
for (const v of OCT_VEC) { const l = Math.hypot(v[0], v[1]); v[0] /= l; v[1] /= l; }

/** How far (blocks) the real centreline may stray from a straightened segment before it
 *  is cut in two and each half routed. */
function octDevMax(len) { return clamp(len * 0.12, 14, 36); }
/** ...and past this the segment is left as it was (never seen on real data; a guard). */
function octDevHard(len) { return clamp(len * 0.3, 40, 90); }

function octNearestDir(vx, vz) {
	let a = Math.atan2(vz, vx) / (Math.PI / 4);
	return ((Math.round(a) % 8) + 8) % 8;
}
/** Steps of 45 degrees between two direction indices, 0..4. */
function octTurn(i, j) { const d = Math.abs(i - j) % 8; return d > 4 ? 8 - d : d; }

/** Largest and mean distance from the points raw[i0..i1] to a polyline. */
function octDeviation(raw, i0, i1, path) {
	let mx = 0, sum = 0, at = i0;
	for (let i = i0; i <= i1; i++) {
		const d = pointPolylineDist(raw[i], path);
		sum += d;
		if (d > mx) { mx = d; at = i; }
	}
	return { max: mx, mean: sum / Math.max(1, i1 - i0 + 1), at };
}

/**
 * Best octilinear path with at most three legs from raw[i0] to raw[i1].
 * optsA / optsB: [{dir, pen}] — the directions the path may LEAVE each end in (pointing
 * into the piece) with their penalty. `soft` drops the minimum stub length.
 */
function octDirect(raw, i0, i1, optsA, optsB, unit, soft) {
	const A = raw[i0], B = raw[i1];
	const Dx = B[0] - A[0], Dz = B[1] - A[1];
	const L = Math.hypot(Dx, Dz);
	if (L < 1e-6) return null;
	const stub = soft ? 0.5 : clamp(L * 0.12, 3, 10);
	let best = null;
	const consider = (pts, dirs, pen) => {
		// dirs: travel direction index of each leg
		let bends = 0;
		for (let i = 1; i < dirs.length; i++) {
			const t = octTurn(dirs[i - 1], dirs[i]);
			if (t > 2) return;
			pen += unit * (t === 2 ? 1.3 : 0.5);
			bends++;
		}
		for (let i = 1; i < pts.length - 1; i++) {
			// a middle leg too short to read as a leg
			if (i + 1 < pts.length - 1 && dist(pts[i], pts[i + 1]) < stub * 1.5) pen += unit * 0.6;
		}
		if (best && pen >= best.cost) return;
		const dv = octDeviation(raw, i0, i1, pts);
		const cost = pen + dv.max + dv.mean;
		if (!best || cost < best.cost) best = { pts, dirs, cost, dev: dv.max, devAt: dv.at };
	};
	for (const oa of optsA) {
		const ua = OCT_VEC[oa.dir];
		for (const ob of optsB) {
			const ub = OCT_VEC[ob.dir];
			const pen = oa.pen + ob.pen;
			const back = (ob.dir + 4) % 8;                 // travel direction of the last leg
			const cr = ua[0] * ub[1] - ua[1] * ub[0];
			if (Math.abs(cr) < 1e-9) {
				if (oa.dir !== back) continue;             // both ends leave the same way: a U
				const along = Dx * ua[0] + Dz * ua[1];
				const lat = Dx * -ua[1] + Dz * ua[0];
				if (Math.abs(lat) < 0.02 && along > 0) { consider([A, B], [oa.dir], pen); continue; }
				for (const step of [1, -1, 2, -2]) {
					const vd = (oa.dir + step + 8) % 8, v = OCT_VEC[vd];
					const vn = v[0] * -ua[1] + v[1] * ua[0];
					if (Math.abs(vn) < 1e-9 || lat / vn <= 0) continue;
					const m = lat / vn;
					const free = along - m * (v[0] * ua[0] + v[1] * ua[1]);      // a + b
					if (free < stub * 2) continue;
					for (let k = 0; k <= 6; k++) {
						const a = stub + (free - 2 * stub) * k / 6;
						const C1 = [A[0] + ua[0] * a, A[1] + ua[1] * a];
						const C2 = [C1[0] + v[0] * m, C1[1] + v[1] * m];
						consider([A, C1, C2, B], [oa.dir, vd, back], pen);
					}
				}
				continue;
			}
			// two legs: A + a*ua = B + b*ub
			{
				const a = (Dx * ub[1] - Dz * ub[0]) / cr;
				const b = (Dx * ua[1] - Dz * ua[0]) / cr;
				if (a >= stub && b >= stub) consider([A, [A[0] + ua[0] * a, A[1] + ua[1] * a], B], [oa.dir, back], pen);
			}
			// three legs: A + a*ua + m*v = B + b*ub, a sampled
			for (let vd = 0; vd < 8; vd++) {
				if (vd % 4 === oa.dir % 4 || vd % 4 === ob.dir % 4) continue;
				if (octTurn(oa.dir, vd) > 2 || octTurn(vd, back) > 2) continue;
				const v = OCT_VEC[vd];
				const c2 = v[0] * ub[1] - v[1] * ub[0];
				if (Math.abs(c2) < 1e-9) continue;
				for (let k = 0; k <= 7; k++) {
					const a = stub + (L * 1.15 - stub) * k / 7;
					const ex = Dx - ua[0] * a, ez = Dz - ua[1] * a;        // m*v - b*ub = e
					const m = (ex * ub[1] - ez * ub[0]) / c2;
					const b = (ex * v[1] - ez * v[0]) / c2;
					if (m < stub || b < stub) continue;
					const C1 = [A[0] + ua[0] * a, A[1] + ua[1] * a];
					consider([A, C1, [C1[0] + v[0] * m, C1[1] + v[1] * m], B], [oa.dir, vd, back], pen);
				}
			}
		}
	}
	return best;
}

/** The directions an end may leave in: its preferred one and the two beside it. */
function octEndOpts(pref, unit) {
	return [
		{ dir: pref, pen: 0 },
		{ dir: (pref + 1) % 8, pen: unit * 1.4 },
		{ dir: (pref + 7) % 8, pen: unit * 1.4 },
	];
}

/** Route raw[i0..i1], cutting it at its worst point while it strays too far. */
function octSolve(raw, i0, i1, optsA, optsB, unit, devMax, depth) {
	let best = octDirect(raw, i0, i1, optsA, optsB, unit, false);
	if (best && (best.dev <= devMax || depth <= 0 || i1 - i0 < 4)) return best;
	if (depth > 0 && i1 - i0 >= 4) {
		// cut where the best single path strays most (or at the middle), away from the ends
		let cut = best ? best.devAt : (i0 + i1) >> 1;
		cut = clamp(cut, i0 + 2, i1 - 2);
		const a = raw[Math.max(i0, cut - 2)], b = raw[Math.min(i1, cut + 2)];
		const t0 = octNearestDir(b[0] - a[0], b[1] - a[1]);
		let split = null;
		for (const t of [t0, (t0 + 1) % 8, (t0 + 7) % 8]) {
			const pen = t === t0 ? 0 : unit * 0.4;
			const left = octSolve(raw, i0, cut, optsA, [{ dir: (t + 4) % 8, pen: 0 }], unit, devMax, depth - 1);
			if (!left) continue;
			const right = octSolve(raw, cut, i1, [{ dir: t, pen: 0 }], optsB, unit, devMax, depth - 1);
			if (!right) continue;
			const cost = left.cost + right.cost + pen;
			if (!split || cost < split.cost) {
				split = {
					pts: left.pts.concat(right.pts.slice(1)), dirs: left.dirs.concat(right.dirs),
					cost, dev: Math.max(left.dev, right.dev), devAt: left.dev >= right.dev ? left.devAt : right.devAt,
				};
			}
		}
		if (split && (!best || split.dev < best.dev * 0.75)) best = split;
	}
	return best;
}

/** Drop zero-length legs and merge collinear ones. */
function octClean(pts) {
	const out = [pts[0]];
	for (let i = 1; i < pts.length; i++) {
		if (dist(out[out.length - 1], pts[i]) < 1e-6 && i < pts.length - 1) continue;
		out.push(pts[i]);
	}
	for (let i = out.length - 2; i >= 1; i--) {
		const a = out[i - 1], b = out[i], c = out[i + 1];
		const cr = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0]);
		const dt = (b[0] - a[0]) * (c[0] - b[0]) + (b[1] - a[1]) * (c[1] - b[1]);
		if (Math.abs(cr) <= 1e-6 * Math.max(1, Math.abs(dt)) && dt > 0) out.splice(i, 1);
	}
	return out.map((p) => [p[0], p[1]]);
}

/**
 * The straightened corner list for one centreline `raw` (uniform samples), or null to
 * leave it alone. prefA / prefB: preferred leaving direction at each end (index into
 * OCT_VEC, pointing into the segment).
 */
function octilinearPath(raw, prefA, prefB) {
	const n = raw.length;
	const A = raw[0], B = raw[n - 1];
	const Dx = B[0] - A[0], Dz = B[1] - A[1];
	const chord = Math.hypot(Dx, Dz);
	if (chord < 1e-6) return null;
	const len = polylineLength(raw);
	const devMax = octDevMax(len);
	const straightDev = octDeviation(raw, 0, n - 1, [A, B]).max;
	if (len < OCT_MIN_LEN && straightDev <= devMax) return [A.slice(), B.slice()];
	const near = OCT_VEC[octNearestDir(Dx, Dz)];
	const off = Math.abs(Math.asin(clamp((near[0] * Dz - near[1] * Dx) / chord, -1, 1)));
	if (off <= OCT_STRAIGHT_DEG * Math.PI / 180 && Math.sin(off) * chord <= OCT_STRAIGHT_LATERAL
		&& straightDev <= devMax) return [A.slice(), B.slice()];
	const unit = clamp(len / 10, 6, 20);
	let best = octSolve(raw, 0, n - 1, octEndOpts(prefA, unit), octEndOpts(prefB, unit), unit, devMax, 2);
	if (!best || best.dev > devMax * 1.5) {
		// the station axes do not suit this segment: any direction, at a price
		const free = (pref) => OCT_VEC.map((_, d) => ({ dir: d, pen: unit * 1.4 * octTurn(d, pref) }));
		const alt = octSolve(raw, 0, n - 1, free(prefA), free(prefB), unit, devMax, 2)
			|| octDirect(raw, 0, n - 1, free(prefA), free(prefB), unit, true);
		if (alt && (!best || alt.dev < best.dev * 0.75)) best = alt;
	}
	if (!best || best.dev > octDevHard(len)) return null;
	return octClean(best.pts);
}

/**
 * `ref` (a corner list) redrawn as an exact parallel through A and B: every leg keeps the
 * reference's direction at the end's own lateral distance; where the two distances
 * differ the path steps across with one 45-degree jog in the middle of its longest leg.
 * Null when the ends are not beside the reference like for like.
 */
function octParallel(ref, A, B, flipped) {
	const n = ref.length;
	if (n < 2) return null;
	const legs = [];
	for (let i = 0; i < n - 1; i++) {
		const vx = ref[i + 1][0] - ref[i][0], vz = ref[i + 1][1] - ref[i][1];
		const l = Math.hypot(vx, vz);
		if (l < 1e-6) return null;
		legs.push({ o: ref[i], u: [vx / l, vz / l], l });
	}
	const foot = (p) => {
		let best = null;
		for (let i = 0; i < legs.length; i++) {
			const g = legs[i];
			const rx = p[0] - g.o[0], rz = p[1] - g.o[1];
			const lo = i === 0 ? -OCT_PARALLEL_EXTEND : 0, hi = i === legs.length - 1 ? g.l + OCT_PARALLEL_EXTEND : g.l;
			const t = clamp(rx * g.u[0] + rz * g.u[1], lo, hi);
			const d = Math.hypot(rx - g.u[0] * t, rz - g.u[1] * t);
			if (!best || d < best.d) best = { leg: i, t, d, lat: rx * -g.u[1] + rz * g.u[0] };
		}
		return best;
	};
	const fa = foot(A), fb = foot(B);
	if (fb.leg < fa.leg || (fb.leg === fa.leg && fb.t < fa.t)) {
		if (flipped) return null;
		return octParallel(ref.slice().reverse(), A, B, true);
	}
	if (Math.abs(fa.lat) > CORRIDOR_TOL * 2 || Math.abs(fb.lat) > CORRIDOR_TOL * 2) return null;
	const d0 = fa.lat, d1 = fb.lat, step = d1 - d0;
	// the leg that carries the jog: the longest stretch actually used
	// ...except a step of a few blocks, which is taken right at the far end, under the dot
	let jog = -1;
	const endJog = Math.abs(step) > 0.02 && Math.abs(step) < OCT_END_JOG;
	if (endJog) {
		jog = fb.leg;
		if (fb.t - (fb.leg === fa.leg ? fa.t : 0) < Math.abs(step) + 4) return null;
	} else if (Math.abs(step) > 0.02) {
		let room = 0;
		for (let i = fa.leg; i <= fb.leg; i++) {
			const lo = i === fa.leg ? fa.t : 0, hi = i === fb.leg ? fb.t : legs[i].l;
			if (hi - lo > room) { room = hi - lo; jog = i; }
		}
		if (jog < 0 || room < Math.abs(step) + 4) return null;
	}
	const dOf = (i, afterJog) => (jog < 0 || i < jog || (i === jog && !afterJog)) ? d0 : d1;
	const out = [[A[0], A[1]]], kind = [];       // kind[i]: the piece ENDING at out[i+1]
	for (let i = fa.leg; i <= fb.leg; i++) {
		const g = legs[i];
		if (i === jog) {
			const lo = i === fa.leg ? fa.t : 0, hi = i === fb.leg ? fb.t : g.l;
			const h = Math.abs(step) / 2, mid = endJog ? hi - h : (lo + hi) / 2;
			out.push([g.o[0] + g.u[0] * (mid - h) - g.u[1] * d0, g.o[1] + g.u[1] * (mid - h) + g.u[0] * d0]);
			kind.push({ leg: i, jog: false });
			if (endJog) { out.push([B[0], B[1]]); kind.push({ leg: i, jog: true }); break; }
			out.push([g.o[0] + g.u[0] * (mid + h) - g.u[1] * d1, g.o[1] + g.u[1] * (mid + h) + g.u[0] * d1]);
			kind.push({ leg: i, jog: true });
		}
		if (i < fb.leg) {
			// the corner between leg i and i+1, both pushed out by their own distance
			const h = legs[i + 1], c = ref[i + 1];
			const da = dOf(i, true), db = dOf(i + 1, false);
			const cr = g.u[0] * h.u[1] - g.u[1] * h.u[0];
			if (Math.abs(cr) < 1e-9) return null;
			const ex = -h.u[1] * db + g.u[1] * da, ez = h.u[0] * db - g.u[0] * da;
			const s = (ex * h.u[1] - ez * h.u[0]) / cr;
			out.push([c[0] - g.u[1] * da + g.u[0] * s, c[1] + g.u[0] * da + g.u[1] * s]);
			kind.push({ leg: i, jog: false });
		}
	}
	if (!endJog) { out.push([B[0], B[1]]); kind.push({ leg: fb.leg, jog: false }); }
	// every piece must still run the reference's way and be long enough to read
	for (let i = 0; i < out.length - 1; i++) {
		const vx = out[i + 1][0] - out[i][0], vz = out[i + 1][1] - out[i][1];
		const l = Math.hypot(vx, vz);
		const g = legs[kind[i].leg];
		if (kind[i].jog) { if (l < 1e-6 || (vx * g.u[0] + vz * g.u[1]) / l < 0.7) return null; continue; }
		if (l < 1.5) return null;
		if ((vx * g.u[0] + vz * g.u[1]) / l < 0.9999 || Math.abs(vx * g.u[1] - vz * g.u[0]) > 0.2) return null;
	}
	return out;
}

/** Corner list -> draw points: corners exact, legs subdivided about as finely as before. */
function octDensify(corners) {
	const total = polylineLength(corners);
	const step = Math.max(total / (SEG_SAMPLES - 1), 1e-3);
	const pts = [corners[0].slice()], isCorner = [false];
	for (let i = 1; i < corners.length; i++) {
		const a = corners[i - 1], b = corners[i];
		const k = Math.max(1, Math.ceil(dist(a, b) / step - 1e-9));
		for (let j = 1; j <= k; j++) {
			pts.push(j === k ? b.slice() : [a[0] + (b[0] - a[0]) * j / k, a[1] + (b[1] - a[1]) * j / k]);
			isCorner.push(j === k && i < corners.length - 1);
		}
	}
	return { pts, isCorner };
}

/** For each vertex of `raw`, the arc position on `path` that stands for it (monotone). */
function octProgressMap(raw, path) {
	const cum = arcTable(path), total = cum[cum.length - 1];
	const n = raw.length, map = new Array(n);
	const win = total * 4 / Math.max(1, n - 1);
	map[0] = 0;
	for (let i = 1; i < n - 1; i++) {
		let bestAt = map[i - 1], bestD = Infinity;
		for (let k = 0; k <= 16; k++) {
			const at = Math.min(total, map[i - 1] + win * k / 16);
			const q = pointAtArc(path, cum, at);
			// lean toward even progress, so a point equidistant from two legs does not jump
			const d = Math.hypot(q[0] - raw[i][0], q[1] - raw[i][1]) + Math.abs(at - total * i / (n - 1)) * 0.05;
			if (d < bestD) { bestD = d; bestAt = at; }
		}
		map[i] = bestAt;
	}
	map[n - 1] = total;
	return { map, cum };
}

/** The preferred leaving direction of every segment end (see 1. above). */
function octStationAxes(segs) {
	const atPart = new Map();
	for (const s of segs) {
		const raw = s.drawPts;
		const reach = Math.min(polylineLength(raw) * 0.4, 60);
		s.octPref = [0, 0];
		for (const end of [0, 1]) {
			const t = endApproachChord(raw, end, reach)
				|| (end === 0 ? [raw[raw.length - 1][0] - raw[0][0], raw[raw.length - 1][1] - raw[0][1]]
					: [raw[0][0] - raw[raw.length - 1][0], raw[0][1] - raw[raw.length - 1][1]]);
			const ang = Math.atan2(t[1], t[0]);
			s.octPref[end] = octNearestDir(t[0], t[1]);
			const pid = end === 0 ? s.partA : s.partB;
			let list = atPart.get(pid);
			if (!list) { list = []; atPart.set(pid, list); }
			list.push({ seg: s, end, ang, w: Math.min(s.len || 1, 200) });
		}
	}
	const axisDiff = (a, b) => { let d = Math.abs(a - b) % Math.PI; return d > Math.PI / 2 ? Math.PI - d : d; };
	for (const list of atPart.values()) {
		if (list.length < 2) continue;
		list.sort((x, y) => y.w - x.w || (x.seg.id < y.seg.id ? -1 : 1));
		const clusters = [];
		for (const it of list) {
			let home = null;
			for (const c of clusters) if (axisDiff(c.axis, it.ang) <= OCT_AXIS_CLUSTER) { home = c; break; }
			if (!home) { home = { sx: 0, sz: 0, axis: it.ang, items: [] }; clusters.push(home); }
			home.sx += Math.cos(2 * it.ang) * it.w;
			home.sz += Math.sin(2 * it.ang) * it.w;
			home.axis = Math.atan2(home.sz, home.sx) / 2;
			home.items.push(it);
		}
		for (const c of clusters) {
			if (c.items.length < 2) continue;
			const k = octNearestDir(Math.cos(c.axis), Math.sin(c.axis));
			for (const it of c.items) {
				const fwd = Math.cos(it.ang) * OCT_VEC[k][0] + Math.sin(it.ang) * OCT_VEC[k][1] >= 0;
				it.seg.octPref[it.end] = fwd ? k : (k + 4) % 8;
			}
		}
	}
}

/** Replace every drawn segment's geometry by its straightened one. */
function straightenSegments(all) {
	const segs = all.filter((s) => !s.suppressed && s.drawPts && s.drawPts.length >= 2);
	octStationAxes(segs);
	const order = segs.slice().sort((a, b) => b.len - a.len || a.colorInt - b.colorInt || (a.id < b.id ? -1 : 1));
	const done = new Set();
	for (const s of order) {
		const raw = s.drawPts;
		const len = polylineLength(raw);
		let corners = null, from = null;
		const refs = (s.companionSegs || []).filter((o) => done.has(o) && o.octi
			&& ((s.nearFrac && s.nearFrac.get(o)) || 0) >= REF_CONTAIN_FRACTION)
			.sort((a, b) => a.colorInt - b.colorInt || b.len - a.len);
		for (const o of refs) {
			const par = octParallel(o.octi, raw[0], raw[raw.length - 1], false);
			if (!par) continue;
			if (octDeviation(raw, 0, raw.length - 1, par).max > octDevMax(len) * 1.5) continue;
			corners = par; from = o;
			break;
		}
		if (!corners) corners = octilinearPath(raw, s.octPref[0], s.octPref[1]);
		done.add(s);
		if (!corners) { s.octi = null; continue; }
		const dense = octDensify(corners);
		s.rawDraw = raw;
		s.rawBbox = bboxOf(raw);
		s.octi = corners;
		s.octCorner = dense.isCorner;
		s.drawPts = dense.pts;
		s.drawBbox = bboxOf(dense.pts);
		s.octMap = octProgressMap(raw, dense.pts);
		if (from) s.refId = from.id;
	}
}

/* ----------------------------------------------------------------------------
 * 5b-v. SCHEMATIC LAYOUT — the Hertz look (schematic.js)
 * --------------------------------------------------------------------------
 * Thomas's hand-drawn Baker Metro sheet is the reference: lines are single flowing
 * strokes (long straight runs, big round bends, straight through their stations, a
 * staircase of real track drawn as one diagonal), stations move a little to allow it,
 * and light rail / monorail / cable cars / ferries are thin lines in the background.
 * schematic.js does the maths; here its answer replaces each drawn segment's geometry
 * (`rawDraw` + `octMap` keep the real one, so trains still ride their line) and
 * `state.schem` moves everything else on the sheet: station dots (drawnPartPos), walk
 * bars, places, exits, districts, players and the terrain of an export (schemPt).
 * On for the printed looks that ask for it (AiExport.LOOKS[…].schematic) and on screen
 * with the "Schematic layout" setting (the satellite / basemap tiles cannot follow the
 * warp, so the screen shows the paper there).
 * ------------------------------------------------------------------------- */

/** True while an export of a schematic look rebuilds the geometry. */
let SCHEM_FORCE = false;
/** While an export lays the map out: its scale (px per block) and a main line's lane step in px. */
let SCHEM_SHEET = null;
const SECONDARY_NAME = /light\s*rail|\blrt\b|monorail|tram|streetcar|people\s*mover/i;

function schemWanted() {
	return typeof window !== "undefined" && !!window.Schematic && (SCHEM_FORCE || !!state.prefs.schematicLayout);
}

/** A background line on a printed map: light rail, monorail, cable car, ferry. */
function routeIsSecondary(rt) {
	if (rt.mode && rt.mode !== "train") return true;
	// apm / bus: route kinds set on the route screen (RouteKinds)
	if (rt.routeType === "light_rail" || rt.routeType === "apm" || rt.routeType === "bus") return true;
	// every route the server sends carries MTR's type, "normal" by default: on the printed
	// sheet a route NAMED like a monorail / tram is still a background line ("Monorail"
	// was a main line with terminal squares in the water); the live map keeps the type
	if (rt.routeType && (rt.routeType !== "normal" || !SCHEM_FORCE)) return false;
	return SECONDARY_NAME.test(firstLang(String(rt.name || "")));
}

/** Flags background segments and the colours that are only background lines. */
function markSecondaryLines(all) {
	const bg = new Set();
	for (const s of all) {
		s.secondary = !!(s.routes && s.routes.length > 0 && s.routes.every(routeIsSecondary));
		// a bus is drawn dotted, a people mover like light rail
		s.bus = !!(s.secondary && s.routes.every((rt) => rt.routeType === "bus"));
		if (s.secondary && !s.suppressed) bg.add(s.hex);
	}
	for (const s of all) if (!s.secondary && !s.suppressed) bg.delete(s.hex);
	state.bgHex = bg;
}

/** The colours drawn as background lines now (the MTA sheet keeps its own rule). */
function bgHexSet() {
	return state.schem && state.schem.mta ? state.schem.bgHex : (state.bgHex || new Set());
}

/** A world point moved with the schematic layout (unchanged when it is off). */
function schemPt(x, z) {
	return state.schem ? state.schem.warp(x, z) : [x, z];
}

/** Where a station part is DRAWN: its schematic place, else its real centroid. */
function drawnPartPos(partId) {
	const rec = state.parts.get(partId);
	if (!rec) return null;
	const p = state.schem && state.schem.pos.get(partId);
	return p ? p.slice() : schemPt(rec.part.x, rec.part.z);
}

function applySchematic(all) {
	const drawn = all.filter((s) => !s.suppressed && s.drawPts && s.drawPts.length >= 2);
	const parts = [];
	for (const [id, rec] of state.parts) parts.push({ id, x: rec.part.x, z: rec.part.z, station: rec.station.id });
	const segs = drawn.map((s) => {
		s.secondary = s.routes.length > 0 && s.routes.every(routeIsSecondary);
		return { id: s.id, hex: s.hex, a: s.partA, b: s.partB, pts: s.drawPts, main: !s.secondary };
	});
	let R;
	const colorRank = (h) => { const l = state.lines.get(h); return l ? l.colorInt : 0; };
	// the export merges overlapping parts of one station into one circle (aiMergeHubs), so
	// platforms within 25 blocks may stay together there instead of being pushed apart
	try { R = window.Schematic.layout(parts, segs, { colorRank, mergeClose: SCHEM_FORCE ? 25 : 0 }); } catch (e) { console.warn("schematic layout failed", e); return; }
	// colours that are ONLY background lines (their stops get the quiet Hertz treatment)
	state.schem = { pos: R.pos, warp: R.warp, bgHex: bgHexSet() };
	// a light rail / ferry stop right beside its own subway station is drawn AT the subway
	// glyph: the background line runs in under it (a short interchange bar to a hidden
	// square read as a stray black stub at LavaLand and Shady Savanna)
	const bg = state.schem.bgHex, partHexes = new Map();
	for (const s of drawn) for (const id of [s.partA, s.partB]) {
		if (!partHexes.has(id)) partHexes.set(id, new Set());
		partHexes.get(id).add(s.hex);
	}
	const isBgPart = (id) => partHexes.has(id) && [...partHexes.get(id)].every((h) => bg.has(h));
	const atGlyph = new Set();                // background parts drawn at their subway glyph
	for (const [id, rec] of state.parts) {
		if (!isBgPart(id)) continue;
		let best = null, bd = 160;
		for (const [oid, orec] of state.parts) {
			if (oid === id || orec.station.id !== rec.station.id || !partHexes.has(oid) || isBgPart(oid)) continue;
			const d = Math.hypot(orec.part.x - rec.part.x, orec.part.z - rec.part.z);
			if (d < bd) { bd = d; best = oid; }
		}
		const to = best && drawnPartPos(best);
		if (to) { state.schem.pos.set(id, to); atGlyph.add(id); }
	}
	// on the printed sheet a light rail / cable car stop that is ANOTHER station named as the
	// start of a subway station's name close by, or the other way round ("Harold" beside
	// "Harold Washington Library", "Snowy Peaks Subway Interchange") is that
	// station's stop: it keeps its own square where its line runs (moving it onto the subway
	// dot bent the line into a spike) but prints no second name. Only light rail: a ferry
	// pier ("Canarsie Island", "Dyckman Pools") is a place of its own.
	const nameKey = (st) => firstLang(String((st && st.name) || "")).toLowerCase().replace(/[^a-z0-9 ]+/g, "").trim();
	const startsName = (bgSt, mainSt) => {
		const x = nameKey(bgSt), y = nameKey(mainSt);
		return !!x && !!y && (x === y || y.startsWith(x + " ") || x.startsWith(y + " "));
	};
	const boatPart = new Set();
	for (const s of drawn) if (s.mode === "boat") { boatPart.add(s.partA); boatPart.add(s.partB); }
	state.schem.alias = new Map();            // bg station id -> station whose name it starts
	if (SCHEM_FORCE) for (const [id, rec] of state.parts) {
		if (!isBgPart(id) || boatPart.has(id)) continue;
		for (const [oid, orec] of state.parts) {
			if (orec.station.id === rec.station.id || !partHexes.has(oid) || isBgPart(oid) || !startsName(rec.station, orec.station)) continue;
			if (Math.hypot(orec.part.x - rec.part.x, orec.part.z - rec.part.z) < 160) { state.schem.alias.set(rec.station.id, orec.station.id); break; }
		}
	}
	const clear = SCHEM_FORCE && SCHEM_SHEET ? bgClearance(drawn, R, isBgPart) : null;
	const alongside = new Set();              // stops left on a line that rides beside a main line
	const nbrOf = new Map();
	for (const s of drawn) {
		if (!s.secondary || s.mode === "boat") continue;
		for (const [x, y] of [[s.partA, s.partB], [s.partB, s.partA]]) {
			if (!nbrOf.has(x)) nbrOf.set(x, new Set());
			nbrOf.get(x).add(y);
		}
	}
	if (clear) {
		// a stop of a station that also has a subway part keeps its place beside it (moving it
		// drew a stray transfer stub at Kamiezoo)
		const mainStation = new Set();
		for (const [id, rec] of state.parts) if (partHexes.has(id) && !isBgPart(id)) mainStation.add(rec.station.id);
		const free = [...state.parts.keys()].filter((id) => isBgPart(id) && !atGlyph.has(id) && !boatPart.has(id) && !mainStation.has(state.parts.get(id).station.id));
		// directions a part's background lines leave it in, on the sheet
		const leaving = new Map();
		for (const s of drawn) {
			if (!s.secondary || s.mode === "boat") continue;
			const w = resamplePolyline(s.drawPts, 24).map((p) => R.warp(p[0], p[1]));
			for (const [id, i0, i1] of [[s.partA, 0, 2], [s.partB, w.length - 1, w.length - 3]]) {
				const dx = w[i1][0] - w[i0][0], dz = w[i1][1] - w[i0][1], l = Math.hypot(dx, dz);
				if (l < 1e-6) continue;
				if (!leaving.has(id)) leaving.set(id, []);
				leaving.get(id).push([dx / l, dz / l]);
			}
		}
		for (const id of free) {
			// a stop of ONE line that runs ALONG the main line it sits on stays on its own line
			// beside it (Route 19's stops beside the D); where two light rail lines meet the
			// stop is moved (Daisy Lane sat on the 1)
			const p0 = drawnPartPos(id);
			if (p0 && (partHexes.get(id) || new Set()).size <= 1 && clear.along(p0, leaving.get(id) || [])) { alongside.add(id); continue; }
			const nbrs = [...(nbrOf.get(id) || [])].map((o) => drawnPartPos(o)).filter(Boolean);
			const others = free.filter((o) => o !== id && state.parts.get(o).station.id !== state.parts.get(id).station.id).map((o) => drawnPartPos(o)).filter(Boolean);
			const p = drawnPartPos(id), q = p && clear.push(p, nbrs, others);
			if (q) state.schem.pos.set(id, q);
		}
	}
	for (const s of drawn) {
		const raw = s.drawPts;
		let pts = R.segPaths.get(s.id);
		if (!pts || pts.length < 2) {
			// a background line follows the land it sits on, onto its stations' dots
			pts = resamplePolyline(raw, Math.max(SEG_SAMPLES, raw.length)).map((p) => R.warp(p[0], p[1]));
			// a background line is drawn as a calm curve, not every wiggle of its track: a
			// ferry hardest (its route tacks between islands), light rail and cable gently
			// a ferry is a straight dashed run from pier to pier (its route tacks
			// between islands; a printed map does not draw the tacks)
			const pa = drawnPartPos(s.partA), pb = drawnPartPos(s.partB);
			if (s.mode === "boat" && pa && pb) pts = resamplePolyline([pa, pb], 60);
			else if (pts.length > 4) {
				const boat = s.mode === "boat";
				const L = polylineLength(pts);
				const keep = window.Schematic.douglasPeucker(pts, boat ? Math.max(30, L * 0.15) : 16);
				pts = resamplePolyline(smoothLightly(resamplePolyline(keep.map((i) => pts[i]), 40), boat ? 6 : 5), 60);
			}
			const a = drawnPartPos(s.partA), b = drawnPartPos(s.partB);
			const moved = a && b ? Math.max(Math.hypot(pts[0][0] - a[0], pts[0][1] - a[1]), Math.hypot(pts[pts.length - 1][0] - b[0], pts[pts.length - 1][1] - b[1])) : 0;
			if (a && b) snapEnds(pts, a, b);
			// a short light rail link whose stop is drawn far from where its track ends (at a
			// subway glyph, or moved off a main line) is a straight line on the sheet when that
			// crosses no more main lines: snapping a tiny wiggly link that far left hooks
			// (Albany). A link whose stops sit where its track is, or that rides beside a main
			// line, keeps its real curve (Route 19 into Kalamazoo).
			const chord = a && b ? Math.hypot(b[0] - a[0], b[1] - a[1]) : 0;
			if (clear && a && b && s.mode !== "boat" && !alongside.has(s.partA) && !alongside.has(s.partB) && chord < clear.unit * 6 && moved > Math.max(chord * 0.25, clear.unit * 0.6)
				&& clear.crossings(a, b) <= clear.pathCrossings(pts)) {
				pts = resamplePolyline([a, b], pts.length);
			}
		}
		s.rawDraw = raw;
		s.rawBbox = bboxOf(raw);
		s.drawPts = pts;
		s.drawBbox = bboxOf(pts);
		s.octi = null;
		s.schem = true;
		s.octMap = octProgressMap(raw, pts);
		// a main line's lanes follow schematic.js's crossing-avoiding order, which is
		// given in the segment's own direction of travel: no canonical flip
		const ord = R.segOrders && R.segOrders.get(s.id);
		s.laneOrder = ord && ord.length === pts.length ? ord : null;
		s.offSign = s.secondary ? canonicalOffsetSign(pts) : 1;
	}
}

/* ----------------------------------------------------------------------------
 * 5c. SCHEMATIC SEGMENTS — one line per colour per corridor, everywhere
 * --------------------------------------------------------------------------
 * The drawing is no longer per rail. A drawn SEGMENT is (colour, unordered pair of
 * station parts):
 *
 *   1. PAIR AVERAGING. Every same-colour leg between the same two parts (the in/out
 *      track pair, plus any duplicate services) is resampled to SEG_SAMPLES points,
 *      oriented consistently and averaged pointwise into ONE centreline. Same-colour
 *      lines can therefore never braid, because there is only ever one of them.
 *   2. EXPRESS COVERAGE. A segment that spans several parts (an express A->D where the
 *      line also runs A-B-C-D) is suppressed when COVER_FRACTION of its samples sit
 *      within CORRIDOR_TOL of the line's other, shorter segments — unless dropping it
 *      would disconnect its two parts. It keeps `coveredBy`, so a journey riding the
 *      express still lights the chain underneath it.
 *   3. CROSS-COLOUR BUNDLING. Segments of DIFFERENT colours that share a corridor
 *      become companions; the sorted companion colour set gives each segment its
 *      (idx, count) for the screen-space parallel offset. Same-colour segments never
 *      offset against each other — that was the braiding bug.
 *   4. Z-ORDER. Drawn sorted by colour int, so overlap order never flickers.
 *
 * The raw per-leg polylines in state.legs are untouched: the planner and the vehicle
 * interpolation keep using REAL rail geometry. Only the drawing is schematic.
 * ------------------------------------------------------------------------- */

function buildSegments() {
	state.ribbons = [];
	state.segByPair = new Map();
	state.segsByColor = new Map();

	/* --- 1. collect legs per (colour, part pair) --- */
	const buckets = new Map();
	for (const rt of visibleRoutes()) {
		const line = state.lines.get(rt.hex);
		for (let i = 0; i < (rt.platforms || []).length - 1; i++) {
			const leg = state.legs.get(rt.id + "|" + i);
			if (!leg) continue;
			const a = partOfPlatform(leg.from), b = partOfPlatform(leg.to);
			if (!a || !b || a === b) continue;          // nothing to draw inside one part
			const key = pairKeyOf(a, b);
			const id = rt.hex + "|" + key;
			let bk = buckets.get(id);
			if (!bk) {
				bk = {
					id, key, hex: rt.hex, colorInt: line ? line.colorInt : ((rt.color || 0) & 0xFFFFFF),
					partA: a < b ? a : b, partB: a < b ? b : a,
					polys: [], routes: [], modes: new Set(), hidden: true, straight: true,
				};
				buckets.set(id, bk);
			}
			// cut turning loops off BEFORE averaging: a looped inbound track and a plain
			// outbound one must not be averaged together, or the pair folds into a bowtie
			bk.polys.push(resamplePolyline(
				truncateApproaches(leg.pts, partCentroid(a), partCentroid(b)), SEG_SAMPLES));
			if (!bk.routes.includes(rt)) bk.routes.push(rt);
			bk.modes.add(rt.mode || "train");
			if (!rt.hidden) bk.hidden = false;
			if (!leg.straight) bk.straight = false;
		}
	}

	/* --- 2. average each pair into one centreline, then snap it to the centroids --- */
	const all = [];
	for (const bk of buckets.values()) {
		if (!bk.polys.length) continue;
		let pts = bk.polys.length > 1
			? averagePolylines(bk.polys)
			: smoothLightly(bk.polys[0].map((p) => p.slice()), 1);
		const ca = partCentroid(bk.partA), cb = partCentroid(bk.partB);
		if (ca && cb && dist(pts[0], ca) + dist(pts[pts.length - 1], cb)
			> dist(pts[0], cb) + dist(pts[pts.length - 1], ca)) pts.reverse();
		snapEnds(pts, ca, cb);
		all.push({
			id: bk.id, key: bk.key, hex: bk.hex, colorInt: bk.colorInt,
			partA: bk.partA, partB: bk.partB,
			pts, samples: sampleAlong(pts, SAMPLE_STEP), len: polylineLength(pts), bbox: bboxOf(pts),
			mode: bk.modes.has("boat") ? "boat" : [...bk.modes][0] || "train",
			modes: [...bk.modes], routes: bk.routes, hidden: bk.hidden, straight: bk.straight,
			sourceCount: bk.polys.length,
			// Offset side must not depend on which part happened to sort first: the
			// polyline's direction is canonicalized by its dominant axis, so every
			// companion in a corridor offsets to the SAME side and a colour never
			// switches sides from one station-to-station segment to the next.
			offSign: canonicalOffsetSign(pts),
			idx: 0, count: 1, companions: [bk.hex], companionSegs: [],
			suppressed: false, coveredBy: [],
		});
	}

	/* --- 3. express coverage --- */
	const byColor = new Map();
	for (const s of all) {
		if (!byColor.has(s.hex)) byColor.set(s.hex, []);
		byColor.get(s.hex).push(s);
		state.segByPair.set(s.id, s);
	}
	for (const segs of byColor.values()) {
		suppressCoveredSegments(segs);
		suppressSkipStopSegments(segs);
	}

	/* --- 4. arrive at every shared station along ONE axis (no folding) --- */
	const drawn = all.filter((s) => !s.suppressed);
	alignEndTangents(drawn);
	for (const s of drawn) {
		s.samples = sampleAlong(s.pts, SAMPLE_STEP);
		s.len = polylineLength(s.pts);
		s.bbox = bboxOf(s.pts);
		s.offSign = canonicalOffsetSign(s.pts);
	}

	/* --- 5. cross-colour bundling over what survives --- */
	bundleCompanions(drawn);
	for (const s of drawn) {
		const colors = new Map([[s.hex, s.colorInt]]);
		for (const o of s.companionSegs) colors.set(o.hex, o.colorInt);
		const list = [...colors.keys()].sort((x, y) => colors.get(x) - colors.get(y) || (x < y ? -1 : 1));
		s.companions = list;
		s.count = list.length;
		s.idx = list.indexOf(s.hex);
	}

	/* --- 6. one reference centreline per bundle, so the gap is constant --- */
	buildDrawGeometry(all);

	/* --- 6b. lateral slots per SAMPLE: the colours actually beside each point --- */
	assignLocalSlots(drawn);
	// the 2026 MTA look: one fixed lane per line per corridor (mtamap.js)
	if (typeof window !== "undefined" && window.MtaMap && window.MtaMap.active) window.MtaMap.lanes(drawn);

	/* --- 7. stable paint order + per-colour index for the vehicle snap --- */
	drawn.sort((a, b) => a.colorInt - b.colorInt || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
	state.ribbons = drawn;
	for (const s of drawn) {
		if (!state.segsByColor.has(s.hex)) state.segsByColor.set(s.hex, []);
		state.segsByColor.get(s.hex).push(s);
	}
}

/**
 * Suppress the express segments of ONE line. Candidates are tested longest first, and
 * only STRICTLY SHORTER segments of the same line may cover them, so a chain can never
 * be swallowed by the express it covers. A segment is kept regardless if removing it
 * would leave its two parts with no other path through the line's own segments — a
 * lone long link is the connection, not a duplicate of one.
 */
function suppressCoveredSegments(segs) {
	const order = segs.slice().sort((a, b) => b.len - a.len);
	for (const s of order) {
		const bb = s.bbox;
		const others = segs.filter((o) => o !== s && !o.suppressed && o.len < s.len - 1e-6
			// a shorter segment can only cover part of `s` if their bboxes come within TOL
			&& o.bbox[2] >= bb[0] - COVER_TOL && o.bbox[0] <= bb[2] + COVER_TOL
			&& o.bbox[3] >= bb[1] - COVER_TOL && o.bbox[1] <= bb[3] + COVER_TOL);
		if (!others.length) continue;
		let covered = 0;
		const by = new Set();
		for (const p of s.samples) {
			let bestD = Infinity, bestSeg = null;
			for (const o of others) {
				const ob = o.bbox;
				if (p[0] < ob[0] - COVER_TOL || p[0] > ob[2] + COVER_TOL
					|| p[1] < ob[1] - COVER_TOL || p[1] > ob[3] + COVER_TOL) continue;
				const d = pointPolylineDist(p, o.pts);
				if (d < bestD) { bestD = d; bestSeg = o; }
				if (bestD <= 0.5) break;                     // already sitting on top of it
			}
			if (bestD <= COVER_TOL) { covered++; if (bestSeg) by.add(bestSeg.id); }
		}
		if (covered / s.samples.length < COVER_FRACTION) continue;
		if (!partsConnectedWithout(segs, s)) continue;
		s.suppressed = true;
		s.coveredBy = coveringChain(segs.filter((o) => by.has(o.id)), s.partA, s.partB, [...by]);
	}
}

/**
 * SECOND express pass, by topology rather than by tracing the same rails. An express of
 * colour X that skips stops a local of the SAME colour serves (E: Canarsie -> Albany,
 * C: Canarsie -> JKP -> Wrightwood -> State -> HWL -> Albany) is the MTA's one line
 * with local/express dots, even when the express has its own track a block or two away
 * — drawing it separately crossed the local in a figure 8 at Wrightwood. Suppressed when:
 * a chain of this colour's other live segments joins the same two parts through at least
 * one stop; the chain is not a huge detour (<= SKIP_CHAIN_RATIO of the express); and the
 * express never strays further from it than SKIP_STRAY (blocks, or a share of its length).
 */
const SKIP_CHAIN_RATIO = 2.2;
const SKIP_STRAY = 90, SKIP_STRAY_FRAC = 0.3;

function suppressSkipStopSegments(segs) {
	const order = segs.filter((x) => !x.suppressed).sort((a, b) => b.len - a.len);
	for (const s of order) {
		const chain = shortestSegChain(segs, s);
		if (!chain || chain.segs.length < 2) continue;
		if (chain.len > s.len * SKIP_CHAIN_RATIO) continue;
		if (!routeRunsChain(s.hex, chainParts(chain.segs, s.partA))) continue;
		const stray = Math.max(SKIP_STRAY, s.len * SKIP_STRAY_FRAC);
		let ok = true;
		for (const p of s.samples) {
			let best = Infinity;
			for (const o of chain.segs) {
				best = Math.min(best, pointPolylineDist(p, o.pts));
				if (best <= stray) break;
			}
			if (best > stray) { ok = false; break; }
		}
		if (!ok) continue;
		s.suppressed = true;
		s.coveredBy = chain.segs.map((o) => o.id).sort();
	}
}

/** The parts a chain of segments visits, in order from `start`. */
function chainParts(segs, start) {
	const out = [start];
	let cur = start;
	for (const o of segs) {
		cur = o.partA === cur ? o.partB : o.partA;
		out.push(cur);
	}
	return out;
}

/**
 * Do routes of colour `hex` call at `parts` as consecutive stops in BOTH directions?
 * A one-way LOOP (Route 19: in via Hyde Park, out direct) only runs each side one way,
 * so its sides are never mistaken for an express and its local.
 */
function routeRunsChain(hex, parts) {
	const want = parts.join("|"), back = parts.slice().reverse().join("|");
	let fwd = false, rev = false;
	for (const rt of candidateRoutes()) {
		if (rt.hex !== hex) continue;
		const seq = [];
		for (const pid of rt.platforms || []) {
			const part = partOfPlatform(pid);
			if (part && seq[seq.length - 1] !== part) seq.push(part);
		}
		for (let i = 0; i + parts.length <= seq.length; i++) {
			const run = seq.slice(i, i + parts.length).join("|");
			if (run === want) fwd = true;
			if (run === back) rev = true;
		}
		if (fwd && rev) return true;
	}
	return false;
}

/** Shortest (by drawn length) chain of `segs`' live members joining skip's two parts, skip excluded. */
function shortestSegChain(segs, skip) {
	const adj = new Map();
	for (const o of segs) {
		if (o === skip || o.suppressed) continue;
		for (const [a, b] of [[o.partA, o.partB], [o.partB, o.partA]]) {
			if (!adj.has(a)) adj.set(a, []);
			adj.get(a).push({ to: b, seg: o });
		}
	}
	const distTo = new Map([[skip.partA, 0]]);
	const prev = new Map();
	const open = [skip.partA];
	while (open.length) {
		open.sort((a, b) => distTo.get(a) - distTo.get(b));
		const cur = open.shift();
		if (cur === skip.partB) break;
		for (const e of adj.get(cur) || []) {
			const d = distTo.get(cur) + e.seg.len;
			if (d < (distTo.has(e.to) ? distTo.get(e.to) : Infinity)) {
				distTo.set(e.to, d);
				prev.set(e.to, { from: cur, seg: e.seg });
				if (!open.includes(e.to)) open.push(e.to);
			}
		}
	}
	if (!prev.has(skip.partB)) return null;
	const out = [];
	for (let p = skip.partB; prev.has(p); p = prev.get(p).from) out.push(prev.get(p).seg);
	return { segs: out.reverse(), len: distTo.get(skip.partB) };
}

/**
 * The nearest-segment scan can pick up a neighbour that merely converges on the same
 * station (it is nearest for the samples right at the end). Reduce `by` to the actual
 * chain of parts from A to B, so highlighting an express lights exactly the stops it
 * runs over and nothing hanging off them.
 */
function coveringChain(members, partA, partB, fallback) {
	const adj = new Map();
	for (const s of members) {
		if (!adj.has(s.partA)) adj.set(s.partA, []);
		if (!adj.has(s.partB)) adj.set(s.partB, []);
		adj.get(s.partA).push({ to: s.partB, seg: s });
		adj.get(s.partB).push({ to: s.partA, seg: s });
	}
	const prev = new Map([[partA, null]]);
	const queue = [partA];
	while (queue.length) {
		const cur = queue.shift();
		if (cur === partB) {
			const out = [];
			for (let p = partB; prev.get(p); p = prev.get(p).from) out.push(prev.get(p).seg.id);
			return out.sort();
		}
		for (const e of adj.get(cur) || []) {
			if (prev.has(e.to)) continue;
			prev.set(e.to, { from: cur, seg: e.seg });
			queue.push(e.to);
		}
	}
	return fallback.slice().sort();
}

/** Are `skip`'s two parts still joined by the rest of this line's live segments? */
function partsConnectedWithout(segs, skip) {
	const adj = new Map();
	const link = (a, b) => {
		if (!adj.has(a)) adj.set(a, []);
		adj.get(a).push(b);
	};
	for (const s of segs) {
		if (s === skip || s.suppressed) continue;
		link(s.partA, s.partB);
		link(s.partB, s.partA);
	}
	const seen = new Set([skip.partA]);
	const queue = [skip.partA];
	while (queue.length) {
		const cur = queue.shift();
		if (cur === skip.partB) return true;
		for (const nx of adj.get(cur) || []) if (!seen.has(nx)) { seen.add(nx); queue.push(nx); }
	}
	return false;
}

/**
 * Companion detection. A uniform spatial grid (cell GRID_CELL) over every segment's
 * ~SAMPLE_STEP-spaced samples is the broad phase; the narrow phase is an exact
 * point-to-polyline distance. Two different-colour segments are companions when
 * COMPANION_FRACTION of the SHORTER one's samples lie within CORRIDOR_TOL of the other.
 */
function bundleCompanions(drawn) {
	const grid = new Map();
	const cellOf = (x, z) => Math.floor(x / GRID_CELL) + "," + Math.floor(z / GRID_CELL);
	for (const s of drawn) {
		for (const p of s.samples) {
			const k = cellOf(p[0], p[1]);
			let cell = grid.get(k);
			if (!cell) { cell = new Set(); grid.set(k, cell); }
			cell.add(s);
		}
	}
	// a sample can be CORRIDOR_TOL away and still land up to SAMPLE_STEP further along
	const reach = Math.ceil((CORRIDOR_TOL + SAMPLE_STEP) / GRID_CELL);
	const hits = new Map();          // segment -> Map(other -> samples of `segment` near `other`)
	for (const s of drawn) {
		let mine = hits.get(s);
		if (!mine) { mine = new Map(); hits.set(s, mine); }
		for (const p of s.samples) {
			const cx = Math.floor(p[0] / GRID_CELL), cz = Math.floor(p[1] / GRID_CELL);
			const cands = new Set();
			for (let i = -reach; i <= reach; i++) for (let j = -reach; j <= reach; j++) {
				const cell = grid.get((cx + i) + "," + (cz + j));
				if (cell) for (const o of cell) cands.add(o);
			}
			for (const o of cands) {
				if (o === s || o.hex === s.hex) continue;      // NEVER offset a colour against itself
				if (pointPolylineDist(p, o.pts) <= CORRIDOR_TOL) mine.set(o, (mine.get(o) || 0) + 1);
			}
		}
	}
	// keep the DIRECTIONAL containment fraction: "this much of me runs inside that one",
	// which is what decides whether a companion may lend me its geometry
	for (const [s, mine] of hits) {
		s.nearFrac = new Map();
		for (const [o, c] of mine) s.nearFrac.set(o, c / Math.max(1, s.samples.length));
	}
	const done = new Set();
	for (const [s, mine] of hits) {
		for (const o of mine.keys()) {
			const key = s.id < o.id ? s.id + "~" + o.id : o.id + "~" + s.id;
			if (done.has(key)) continue;
			done.add(key);
			// the SHORTER segment's own coverage decides — a short link inside a long
			// corridor is a companion of it, but not the other way round
			const shorter = s.len <= o.len ? s : o;
			const longer = shorter === s ? o : s;
			const near = (hits.get(shorter) || new Map()).get(longer) || 0;
			if (near / shorter.samples.length < COMPANION_FRACTION) continue;
			s.companionSegs.push(o);
			o.companionSegs.push(s);
		}
	}
}

/**
 * Lateral slot per DRAW SAMPLE of every ribbon.
 *
 * The slot used to be one number per segment, ranked inside that segment's own
 * companion set — and two overlapping segments could have different sets. North of
 * Albany, line 1's segment (companions A, D, 1, 2) sat in slot 2 of 4 while line 2's
 * (companions 1, 2 — its next stop differs, so the containment test disagreed) sat in
 * slot 1 of 2: the SAME offset, two lines drawn on top of each other. And a colour's
 * slot changed from one segment to the next, so lines jogged across every station.
 *
 * Now every sample of a ribbon looks around it: the distinct colours whose drawn
 * ribbons pass within SLOT_TOL and run roughly parallel (a crossing line is not a
 * neighbour) form the row at that point, ranked in colour order, and the sample's
 * offset is its rank in that row. Overlapping ribbons see the same neighbours, so they
 * agree; both ends of a station see the same trunk, so a line keeps its lane through
 * it; a companion joining or leaving ramps the offset over five samples instead of
 * stepping it. `slotMax` is the widest row along the ribbon.
 */
/** Blocks of line a schematic lane change is spread over (Baker City scale). */
const SCHEM_LANE_RAMP = 70;

/** The point `d` along a polyline from vertex `i`, walking toward the middle of the line. */
function inwardProbe(pts, i, d) {
	const n = pts.length, step = i < (n - 1) / 2 ? 1 : -1;
	let k = i;
	while (k + step >= 0 && k + step < n) {
		const a = pts[k], b = pts[k + step], l = Math.hypot(b[0] - a[0], b[1] - a[1]);
		if (l >= d) return [a[0] + (b[0] - a[0]) * d / l, a[1] + (b[1] - a[1]) * d / l];
		d -= l; k += step;
	}
	return pts[k];
}

function assignLocalSlots(drawn) {
	const grid = new Map();
	const cellOf = (x, z) => Math.floor(x / GRID_CELL) + "," + Math.floor(z / GRID_CELL);
	for (const s of drawn) {
		const pts = s.drawPts || s.pts;
		const samples = sampleAlong(pts, SAMPLE_STEP);
		for (let i = 0; i < samples.length; i++) {
			const a = samples[Math.max(0, i - 1)], b = samples[Math.min(samples.length - 1, i + 1)];
			const dx = b[0] - a[0], dz = b[1] - a[1], l = Math.hypot(dx, dz) || 1;
			const k = cellOf(samples[i][0], samples[i][1]);
			let cell = grid.get(k);
			if (!cell) { cell = []; grid.set(k, cell); }
			cell.push({ seg: s, p: samples[i], tx: dx / l, tz: dz / l });
		}
	}
	const reach = Math.ceil((SLOT_TOL + SAMPLE_STEP) / GRID_CELL);
	const byHex = new Map();
	for (const s of drawn) { if (!byHex.has(s.hex)) byHex.set(s.hex, []); byHex.get(s.hex).push(s); }
	for (const s of drawn) {
		const pts = s.drawPts || s.pts;
		const raw = new Array(pts.length), rows = new Array(pts.length);
		const sideOf = new Map(), pending = [];
		let widest = 1;
		for (let i = 0; i < pts.length; i++) {
			const p = pts[i];
			const a = pts[Math.max(0, i - 1)], b = pts[Math.min(pts.length - 1, i + 1)];
			const dx = b[0] - a[0], dz = b[1] - a[1], l = Math.hypot(dx, dz) || 1;
			const tx = dx / l, tz = dz / l;
			const row = new Map([[s.hex, s.colorInt]]);
			const cx = Math.floor(p[0] / GRID_CELL), cz = Math.floor(p[1] / GRID_CELL);
			const seen = new Set(), nbrs = [];
			for (let gi = -reach; gi <= reach; gi++) {
				for (let gj = -reach; gj <= reach; gj++) {
					const cell = grid.get((cx + gi) + "," + (cz + gj));
					if (!cell) continue;
					for (const o of cell) {
						if (o.seg === s || o.seg.hex === s.hex || row.has(o.seg.hex) || seen.has(o.seg)) continue;
						if (!!o.seg.secondary !== !!s.secondary) continue;        // background lines run apart from the subway's lanes
						if (Math.abs(o.tx * tx + o.tz * tz) < 0.7) continue;          // crossing, not beside
						if (Math.hypot(o.p[0] - p[0], o.p[1] - p[1]) > SLOT_TOL + SAMPLE_STEP) continue;
						seen.add(o.seg);
						// beside means beside along the way too: two lines that only TOUCH at a
						// station (one arriving, the other leaving the other way) are not a row
						// (West Town's 1 and 2 swapped sides under the capsule over that)
						// ...and the probe a little way in must lie BESIDE the other line, not past
						// its end (Albany's B starts at the Top level 31 blocks off and joined the
						// 1/2's row there, crossing them over)
						const qq = o.seg.drawPts || o.seg.pts;
						const probe = inwardProbe(pts, i, SLOT_TOL * 3);
						// past the other line's end is fine where the same colour runs on in its next
						// segment (a point just past Fey River probed back across the station: the 2
						// dropped out of the 1's row there, a pinch at every stop); where the other
						// line really parts away (the L and 2 out of LavaLand) the row ends
						const sameColourOn = () => (byHex.get(o.seg.hex) || []).some((r) => r !== o.seg && pointPolylineDist(probe, r.drawPts || r.pts) <= SLOT_TOL * 1.5);
						const besideNotPast = () => {
							let bd = Infinity, bt = 0, bk = 1;
							for (let k = 1; k < qq.length; k++) {
								const ax = qq[k - 1][0], az = qq[k - 1][1], ex = qq[k][0] - ax, ez = qq[k][1] - az;
								const t = clamp(((probe[0] - ax) * ex + (probe[1] - az) * ez) / ((ex * ex + ez * ez) || 1), 0, 1);
								const dd = (ax + ex * t - probe[0]) ** 2 + (az + ez * t - probe[1]) ** 2;
								if (dd < bd) { bd = dd; bt = t; bk = k; }
							}
							if (Math.sqrt(bd) > SLOT_TOL * 1.5) return sameColourOn();
							return !((bk === 1 && bt <= 0) || (bk === qq.length - 1 && bt >= 1)) || sameColourOn();
						};
						// and the same seen from the other line, so both agree on the row (Albany's
						// B counted the 1/2 as its row while they did not count it: B drew on the 2)
						const besideBack = () => {
							let bj = 0, bd = Infinity;
							for (let k = 0; k < qq.length; k++) { const dd = (qq[k][0] - p[0]) ** 2 + (qq[k][1] - p[1]) ** 2; if (dd < bd) { bd = dd; bj = k; } }
							// probed BOTH ways along the other line: a line running through this
							// station (the 2 at Fey River) is beside the next segment one way only
							for (const st of [1, -1]) {
								let k2 = bj, d2 = SLOT_TOL * 3, q2 = qq[bj];
								while (k2 + st >= 0 && k2 + st < qq.length) {
									const a2 = qq[k2], b2 = qq[k2 + st], l2 = Math.hypot(b2[0] - a2[0], b2[1] - a2[1]);
									if (l2 >= d2) { q2 = [a2[0] + (b2[0] - a2[0]) * d2 / l2, a2[1] + (b2[1] - a2[1]) * d2 / l2]; d2 = 0; break; }
									d2 -= l2; k2 += st; q2 = b2;
								}
								if (d2 === 0 && pointPolylineDist(q2, pts) <= SLOT_TOL * 1.5) return true;
							}
							return false;
						};
						if (pointPolylineDist(p, qq) <= SLOT_TOL && besideNotPast() && besideBack()) {
							row.set(o.seg.hex, o.seg.colorInt); nbrs.push(o.seg);
							// which side of this line the other track really runs on (a split
							// station's lines leave it from opposite ends of the capsule)
							const q = o.seg.drawPts || o.seg.pts;
							// nearest point on the other path (its steps can be hundreds of blocks),
							// measured here and a little way in: where two lines meet AT a station
							// the side only shows once they are apart (West Town's 1 and 2)
							const latAt = (pt) => {
								let cx0 = q[0][0], cz0 = q[0][1], bd = Infinity;
								for (let k = 1; k < q.length; k++) {
									const ax = q[k - 1][0], az = q[k - 1][1], ex = q[k][0] - ax, ez = q[k][1] - az;
									const t = clamp(((pt[0] - ax) * ex + (pt[1] - az) * ez) / ((ex * ex + ez * ez) || 1), 0, 1);
									const qx = ax + ex * t, qz = az + ez * t, dd = (qx - pt[0]) ** 2 + (qz - pt[1]) ** 2;
									if (dd < bd) { bd = dd; cx0 = qx; cz0 = qz; }
								}
								return (cx0 - pt[0]) * -tz + (cz0 - pt[1]) * tx;
							};
							const l0 = latAt(p), l1 = latAt(inwardProbe(pts, i, SLOT_TOL * 3));
							const lat = Math.abs(l1) > Math.abs(l0) ? l1 : l0;
							const prev = sideOf.get(o.seg.hex);
							if (prev === undefined || Math.abs(lat) > Math.abs(prev)) sideOf.set(o.seg.hex, lat);
						}
					}
				}
			}
			// the corridor's crossing-avoiding order, when it knows every colour in this
			// row; a row of lines the layout did not bundle falls back to colour order,
			// the one order every ribbon in it agrees on
			let lo = s.laneOrder && s.laneOrder[i], loPart = null;
			if (lo) for (const h of row.keys()) if (!lo.includes(h)) { loPart = lo; lo = null; break; }
			// no order of its own for this row: borrow a neighbour's that knows every colour
			// in it (turned to this ribbon's direction), or the two would pick one lane
			if (!lo && s.schem && !s.secondary) {
				for (const o of nbrs) {
					const q = o.drawPts || o.pts, los = o.laneOrder;
					if (!los || los.length !== q.length) continue;
					let bi = 0, bd = Infinity;
					for (let k = 0; k < q.length; k++) { const dd = (q[k][0] - p[0]) ** 2 + (q[k][1] - p[1]) ** 2; if (dd < bd) { bd = dd; bi = k; } }
					const l2 = los[bi];
					if (!l2 || [...row.keys()].some((h) => !l2.includes(h))) continue;
					const qa = q[Math.max(0, bi - 1)], qb = q[Math.min(q.length - 1, bi + 1)];
					lo = (qb[0] - qa[0]) * tx + (qb[1] - qa[1]) * tz >= 0 ? l2 : l2.slice().reverse();
					break;
				}
			}
			// still none: keep the part of the corridor's order it knows and put the other
			// colours on the side their tracks run (the known pair can no longer flip)
			if (!lo && loPart && s.schem && !s.secondary) {
				const known = loPart.filter((h) => row.has(h)), lt = [], rt = [];
				for (const h of row.keys()) if (!known.includes(h)) ((sideOf.get(h) || 0) < 0 ? lt : rt).push(h);
				if (known.length >= 2 && known.includes(s.hex)) lo = [...lt, ...known, ...rt];
			}
			const rank = (h) => lo.indexOf(h);
			// schematic main lines draw in their own direction (offSign 1), so colour order
			// is flipped where this ribbon runs "backwards", for both ways to agree
			const flip = s.schem && !s.secondary && !lo && tx * 0.985 + tz * 0.174 < 0 ? -1 : 1;
			const order = [...row.entries()].sort((x, y) => (lo ? rank(x[0]) - rank(y[0]) : 0)
				|| flip * (x[1] - y[1]) || flip * (x[0] < y[0] ? -1 : 1));
			raw[i] = order.findIndex((c) => c[0] === s.hex) - (order.length - 1) / 2;
			if (s.schem && !s.secondary && !lo) pending.push([i, order, flip]);
			rows[i] = order.length;
			if (i === 0) s.rowHexA = [...row.keys()];
			if (i === pts.length - 1) s.rowHexB = [...row.keys()];
			widest = Math.max(widest, order.length);
		}
		// no corridor order: each other line goes on the side its track was seen on (the
		// pair's widest separation, so both ribbons agree), colour order only when the
		// tracks never part; lane index grows toward (-tz, tx), the side a positive
		// slot is drawn on
		const SIDE_MIN = 3;
		for (const [i, order, flip] of pending) {
			const me = order.findIndex((c) => c[0] === s.hex);
			let before = 0;
			order.forEach((c, k) => {
				if (c[0] === s.hex) return;
				const lat = sideOf.get(c[0]);
				before += lat !== undefined && Math.abs(lat) >= SIDE_MIN ? (lat < 0 ? 1 : 0) : (k < me ? 1 : 0);
			});
			raw[i] = before - (order.length - 1) / 2;
		}
		const n = raw.length, slots = new Array(n);
		if (s.schem) {
			// schematic sheet: a lane change (a line joining, leaving or swapping sides)
			// slides over SCHEM_LANE_RAMP blocks of line, triangle-weighted, so it reads
			// as a calm diagonal instead of a jog at the station where it happens (light
			// rail too: a 5-sample window let a short link's lane flip back and forth)
			const cum = [0];
			for (let i = 1; i < n; i++) cum.push(cum[i - 1] + Math.hypot(pts[i][0] - pts[i - 1][0], pts[i][1] - pts[i - 1][1]));
			const ramp = SCHEM_LANE_RAMP * Math.max(0.15, (state.networkBox ? Math.max(state.networkBox.maxX - state.networkBox.minX, state.networkBox.maxZ - state.networkBox.minZ) : 6700) / 6700);
			for (let i = 0; i < n; i++) {
				let acc = 0, wsum = 0;
				for (let j = i; j >= 0 && cum[i] - cum[j] <= ramp; j--) { const w = 1 - (cum[i] - cum[j]) / ramp + 1e-3; acc += raw[j] * w; wsum += w; }
				for (let j = i + 1; j < n && cum[j] - cum[i] <= ramp; j++) { const w = 1 - (cum[j] - cum[i]) / ramp + 1e-3; acc += raw[j] * w; wsum += w; }
				slots[i] = acc / wsum;
			}
		} else {
			for (let i = 0; i < n; i++) {
				let acc = 0, c = 0;
				for (let k = -2; k <= 2; k++) { const j = i + k; if (j >= 0 && j < n) { acc += raw[j]; c++; } }
				slots[i] = acc / c;
			}
		}
		s.slots = slots;
		s.endShift = null;
		s.slotMax = widest;
		s.rowsAt = rows;                           // row width at every draw point (corner radius)
		s.rowEnds = [rows[0], rows[n - 1]];        // how wide the row is where it meets each part
		s.count = Math.max(s.count, widest);
	}
	joinSchematicLanes(drawn);
	holdLoneLanes(drawn);
}

/**
 * Schematic sheet: where one colour's ribbons meet at a station, their lanes must meet
 * too, or the line jumps sideways at the dot (each ribbon picked its lane from its own
 * neighbours). Every ribbon end is moved to the ends' mean lateral position, measured
 * in one frame (offsets are along each ribbon's own left normal), and the move fades
 * out over SCHEM_LANE_RAMP blocks of line.
 */
/**
 * Schematic sheet: a line running ALONE between stations keeps the lane it had beside its
 * partner instead of sliding back to the centre a little after the station (the 1 east of
 * Valley Lake, the 3 east of 187 St stepped half a lane on a diagonal). A chain of lone
 * segments of one colour takes the offset of its end that meets a row; when both ends meet
 * rows it slides evenly along the whole chain.
 */
function holdLoneLanes(drawn) {
	const lone = (s) => s.schem && !s.secondary && s.slots && s.rowsAt && s.rowsAt.every((r) => r <= 1);
	const at = new Map();                      // part|hex -> lone segments ending there
	for (const s of drawn) {
		if (!lone(s)) continue;
		for (const part of [s.partA, s.partB]) {
			const k = part + "|" + s.hex;
			if (!at.has(k)) at.set(k, []);
			at.get(k).push(s);
		}
	}
	// a part where this colour is in a row too (a non-lone segment of it ends there)
	const rowAt = new Set();
	for (const s of drawn) if (s.schem && !s.secondary && s.slots && !lone(s)) { rowAt.add(s.partA + "|" + s.hex); rowAt.add(s.partB + "|" + s.hex); }
	const done = new Set();
	for (const s0 of drawn) {
		if (!lone(s0) || done.has(s0)) continue;
		// walk the chain both ways through parts where only this colour's two lone segments meet
		const chain = [{ s: s0, fwd: true }];
		done.add(s0);
		const walk = (part, prepend) => {
			for (;;) {
				const k = part + "|" + s0.hex;
				if (rowAt.has(k)) return;
				const nx = (at.get(k) || []).filter((o) => !done.has(o));
				if (nx.length !== 1 || (at.get(k) || []).length !== 2) return;
				const o = nx[0]; done.add(o);
				const fwd = prepend ? o.partB === part : o.partA === part;
				if (prepend) chain.unshift({ s: o, fwd }); else chain.push({ s: o, fwd });
				part = o.partA === part ? o.partB : o.partA;
			}
		};
		walk(s0.partB, false);
		walk(s0.partA, true);
		// chain in travel order: each item's slots read along fwd
		const first = chain[0], last = chain[chain.length - 1];
		const slotAt = (it, start) => {
			const sl = it.s.slots, i = (start === it.fwd) ? 0 : sl.length - 1;
			// the slot is drawn on the ribbon's own normal: reading against travel flips it
			return sl[i] * (it.fwd ? 1 : -1);
		};
		const vA = slotAt(first, true), vB = slotAt(last, false);
		const endA = first.fwd ? first.s.partA : first.s.partB, endB = last.fwd ? last.s.partB : last.s.partA;
		const joinA = rowAt.has(endA + "|" + s0.hex), joinB = rowAt.has(endB + "|" + s0.hex);
		if (!joinA && !joinB) continue;
		// lengths along the chain
		let total = 0;
		const lens = chain.map((it) => {
			const p = it.s.drawPts || it.s.pts, c = [0];
			for (let i = 1; i < p.length; i++) c.push(c[i - 1] + Math.hypot(p[i][0] - p[i - 1][0], p[i][1] - p[i - 1][1]));
			total += c[c.length - 1];
			return c;
		});
		if (total < 1) continue;
		let acc = 0;
		chain.forEach((it, ci) => {
			const c = lens[ci], L = c[c.length - 1], sl = it.s.slots;
			for (let i = 0; i < sl.length; i++) {
				const along = acc + (it.fwd ? c[i] : L - c[i]);
				const v = joinA && joinB ? vA + (vB - vA) * along / total : joinA ? vA : vB;
				sl[i] = v * (it.fwd ? 1 : -1);
			}
			acc += L;
		});
	}
}

function joinSchematicLanes(drawn) {
	const ends = new Map();
	for (const s of drawn) {
		if (!s.schem || s.secondary || !s.slots) continue;
		const pts = s.drawPts || s.pts, n = pts.length;
		if (n < 2) continue;
		for (const [part, i, j] of [[s.partA, 0, 1], [s.partB, n - 1, n - 2]]) {
			const dx = pts[Math.max(i, j)][0] - pts[Math.min(i, j)][0], dz = pts[Math.max(i, j)][1] - pts[Math.min(i, j)][1];
			const l = Math.hypot(dx, dz) || 1;
			const key = part + "|" + s.hex;
			if (!ends.has(key)) ends.set(key, []);
			ends.get(key).push({ s, i, nx: -dz / l, nz: dx / l });     // travel-direction left normal
		}
	}
	const ramp = SCHEM_LANE_RAMP * Math.max(0.15, (state.networkBox ? Math.max(state.networkBox.maxX - state.networkBox.minX, state.networkBox.maxZ - state.networkBox.minZ) : 6700) / 6700);
	for (const list of ends.values()) {
		if (list.length < 2) continue;
		const n0 = list[0];
		let sum = 0, c = 0, cw = 0;
		for (const e of list) {
			const dot = e.nx * n0.nx + e.nz * n0.nz;
			if (Math.abs(dot) < 0.5) continue;
			// a lane that runs alone (slot 0) takes the offset of the shared corridor it
			// joins, so merging lines arrive side by side instead of pinching to a point
			const wt = Math.abs(e.s.slots[e.i]) > 0.05 ? 1 : 1e-3;
			sum += e.s.slots[e.i] * dot * wt; c++; cw += wt;
		}
		if (c < 2) continue;
		// the lanes swap order at this station: let them change sides under the capsule
		// (which spans the row) rather than averaging to a pinch along both segments
		const vals = list.filter((e) => Math.abs(e.nx * n0.nx + e.nz * n0.nz) >= 0.5)
			.map((e) => e.s.slots[e.i] * (e.nx * n0.nx + e.nz * n0.nz));
		// only where every line beside it stops here too (a line running through would be
		// left alone while this one jumped)
		const part = list[0].s.partA === list[0].s.partB ? null : (list[0].i === 0 ? list[0].s.partA : list[0].s.partB);
		const allStop = list.every((e) => ((e.i === 0 ? e.s.rowHexA : e.s.rowHexB) || []).every((h) => ends.has(part + "|" + h)));
		if (allStop && Math.max(...vals) - Math.min(...vals) > 0.75 && list.every((e) => (e.s.rowsAt ? e.s.rowsAt[e.i] : 1) >= 2)) continue;
		const target = sum / cw;
		const sign0 = n0.s.offSign || 1;
		for (const e of list) {
			const dot = e.nx * n0.nx + e.nz * n0.nz;
			if (Math.abs(dot) < 0.5) continue;
			const want = target / dot, delta = want - e.s.slots[e.i];
			if (Math.abs(delta) < 1e-3) continue;
			const pts = e.s.drawPts || e.s.pts, n = pts.length;
			const step = e.i === 0 ? 1 : -1;
			// a lone lane leaving at an angle: a sideways offset along ITS normal puts its
			// end beside the row's lane, not on it (Route 19's loop arms at Kamiezoo started
			// apart and crossed) — slide its end onto the lane's own end point instead
			if (Math.abs(dot) < 0.97 && Math.abs(e.s.slots[e.i]) < 0.05 && (!e.s.rowsAt || e.s.rowsAt[e.i] <= 1)) {
				const vx = target * n0.nx * sign0, vz = target * n0.nz * sign0;
				if (!e.s.endShift) e.s.endShift = new Array(n).fill(null);
				let d2 = 0;
				for (let k = e.i; k >= 0 && k < n; k += step) {
					if (k !== e.i) d2 += Math.hypot(pts[k][0] - pts[k - step][0], pts[k][1] - pts[k - step][1]);
					if (d2 > ramp) break;
					const f = 1 - d2 / ramp, o = e.s.endShift[k] || [0, 0];
					e.s.endShift[k] = [o[0] + vx * f, o[1] + vz * f];
				}
				continue;
			}
			let d = 0;
			for (let k = e.i; k >= 0 && k < n; k += step) {
				if (k !== e.i) d += Math.hypot(pts[k][0] - pts[k - step][0], pts[k][1] - pts[k - step][1]);
				if (d > ramp) break;
				e.s.slots[k] += delta * (1 - d / ramp);
			}
		}
	}
}

/**
 * The AXIS the drawn lines run along at one station part — what the interchange capsule
 * has to be perpendicular to.
 *
 * Averaged in DOUBLE ANGLE. The two segments of a through station leave it in opposite
 * directions, and a plain vector mean of those (however you fold them into a
 * half-plane) cancels to nothing or, worse, to the perpendicular; doubling the angle
 * first is the standard way to average undirected axes, and it makes a north-south
 * trunk read north-south.
 */
function segmentDirAtPart(partId) {
	let sx = 0, sz = 0, n = 0;
	for (const s of state.ribbons) {
		let a = null, b = null;
		// measured a few samples in, past the worst of the centroid blend, or the
		// direction would read as the sideways kink rather than how the line leaves
		const pts = s.drawPts || s.pts;
		const span = Math.min(4, pts.length - 1);
		const oc = s.octi;                         // straightened: the leg that leaves the dot
		if (s.partA === partId) { a = pts[0]; b = oc ? oc[1] : pts[span]; }
		else if (s.partB === partId) { a = pts[pts.length - 1]; b = oc ? oc[oc.length - 2] : pts[pts.length - 1 - span]; }
		else continue;
		const vx = b[0] - a[0], vz = b[1] - a[1];
		const l = Math.hypot(vx, vz);
		if (l < 0.01) continue;
		const c = vx / l, s2 = vz / l;
		sx += c * c - s2 * s2;          // cos 2t
		sz += 2 * c * s2;               // sin 2t
		n++;
	}
	if (!n || Math.hypot(sx, sz) < 1e-6) return null;
	const t = Math.atan2(sz, sx) / 2;
	const dx = Math.cos(t), dz = Math.sin(t);
	return dx < 0 || (dx === 0 && dz < 0) ? [-dx, -dz] : [dx, dz];
}

/* ----------------------------------------------------------------------------
 * 5d. EXPRESS / LOCAL STOP MARKS (feature 1) — the NYC convention
 * --------------------------------------------------------------------------
 * On an NYC map a station where EVERY service of the lines serving it stops is a
 * solid dot; a station some service runs past is a smaller OPEN ring ("local only").
 *
 * The test is per (part, line). A route counts against a part only when its corridor
 * actually RUNS THROUGH that part — an express whose own long segment was suppressed
 * by the local chain (section 5c) runs over that chain, and the chain is exactly the
 * list of parts it passes; a route on a different branch never comes near and is
 * therefore irrelevant. So:
 *
 *   part P is full-service  <=>  for every line L touching P,
 *                                every route of L whose covered segments touch P
 *                                also stops at P.
 * ------------------------------------------------------------------------- */

function computeStopMarks() {
	/* 1. the segments incident to each part (drawn AND suppressed — the suppressed
	      express is what we resolve THROUGH, never what we test against) */
	const segsAtPart = new Map();
	for (const seg of state.segByPair.values()) {
		for (const p of [seg.partA, seg.partB]) {
			let s = segsAtPart.get(p);
			if (!s) { s = new Set(); segsAtPart.set(p, s); }
			s.add(seg.id);
		}
	}

	/* 2. per route: which corridor segments it runs over, and which parts it stops at */
	const byLine = new Map();          // hex -> [{covers:Set, stops:Set}]
	const stopsAt = new Map();         // partId -> Set(hex) of lines that CALL there
	for (const rt of visibleRoutes()) {
		const covers = new Set(), stops = new Set();
		const plats = rt.platforms || [];
		for (const pid of plats) {
			const part = partOfPlatform(pid);
			if (!part) continue;
			stops.add(part);
			let hexes = stopsAt.get(part);
			if (!hexes) { hexes = new Set(); stopsAt.set(part, hexes); }
			hexes.add(rt.hex);
		}
		for (let i = 0; i < plats.length - 1; i++) {
			const lg = state.legs.get(rt.id + "|" + i);
			if (!lg) continue;
			const a = partOfPlatform(lg.from), b = partOfPlatform(lg.to);
			if (!a || !b || a === b) continue;
			const seg = state.segByPair.get(rt.hex + "|" + pairKeyOf(a, b));
			if (!seg) continue;
			if (seg.suppressed && seg.coveredBy.length) for (const id of seg.coveredBy) covers.add(id);
			else covers.add(seg.id);
		}
		if (!byLine.has(rt.hex)) byLine.set(rt.hex, []);
		byLine.get(rt.hex).push({ covers, stops });
	}

	/* 3. the verdict per part (and which lines run an express somewhere at all) */
	const marks = new Map();
	state.expressLines = new Set();
	for (const [partId, hexes] of stopsAt) {
		const incident = segsAtPart.get(partId);
		let full = true;
		for (const hex of hexes) {
			for (const svc of byLine.get(hex) || []) {
				if (svc.stops.has(partId)) continue;                       // it calls here
				if (!incident) continue;
				let through = false;
				for (const id of svc.covers) if (incident.has(id)) { through = true; break; }
				if (through) { full = false; state.expressLines.add(hex); break; } // runs past: local only
			}
			if (!full) break;
		}
		marks.set(partId, full);
	}
	return marks;
}

/** Station part glyphs: dot, or capsule when the part serves two or more ribbon colours. */
function buildGlyphs() {
	state.stopMarks = computeStopMarks();
	const shown = new Set(visibleRoutes().map((r) => r.id));
	const known = new Set(candidateRoutes().map((r) => r.id));
	state.glyphs = [];
	// how many drawn segments of each colour touch each part: exactly one = the line
	// ends there (its terminal bullet)
	const degree = new Map();
	for (const sg of state.ribbons) {
		for (const pid of [sg.partA, sg.partB]) {
			const k = pid + "|" + sg.hex;
			degree.set(k, (degree.get(k) || 0) + 1);
		}
	}
	for (const st of state.stations.values()) {
		for (const part of st.parts) {
			const colors = new Set();
			const services = new Map();       // service label -> hex: what actually STOPS here
			let accessible = false;
			let notAllAccessible = false;
			let dx = 0, dz = 0, n = 0;
			let servedAtAll = false;
			for (const pid of part.platforms.length ? part.platforms : st.platformIds) {
				const pl = state.platforms.get(pid);
				if (!pl) continue;
				if (pl.accessible) accessible = true; else notAllAccessible = true;
				for (const rid of pl.routeIds) {
					const rt = state.routes.get(rid);
					if (!rt) continue;
					if (known.has(rid)) servedAtAll = true;
					if (shown.has(rid)) {
						colors.add(rt.hex);
						const sl = routeServiceLabel(rt);
						if (sl && !services.has(sl)) services.set(sl, rt.hex);
					}
				}
				// dominant track direction, folded to a half-plane so opposite platform
				// vectors reinforce instead of cancelling
				let [ax, az] = pl.dir;
				const l = Math.hypot(ax, az);
				if (l > 0.01) {
					if (ax < 0 || (ax === 0 && az < 0)) { ax = -ax; az = -az; }
					dx += ax / l; dz += az / l; n++;
				}
			}
			if (!colors.size && !part.platforms.length) continue;
			// a part served ONLY by modes the Layers list has switched off goes away;
			// one shared with a visible mode stays
			if (servedAtAll && !colors.size) continue;
			const dl = Math.hypot(dx, dz);
			const terminals = new Set();
			for (const hex of colors) if (degree.get(part.id + "|" + hex) === 1) terminals.add(hex);
			// the widest row of ribbons ARRIVING here (the row at the ribbon's own end, not
			// its widest point elsewhere): what the dot has to cover
			let spread = 1;
			for (const sg of state.ribbons) {
				if (sg.partA === part.id) spread = Math.max(spread, (sg.rowEnds && sg.rowEnds[0]) || 1);
				else if (sg.partB === part.id) spread = Math.max(spread, (sg.rowEnds && sg.rowEnds[1]) || 1);
			}
			state.glyphs.push({
				stationId: st.id, partId: part.id,
				...(([gx, gz]) => ({ x: gx, z: gz }))(drawnPartPos(part.id) || [part.x, part.z]),
				// outline badge when this dot's platforms are only partly step-free
				partial: accessible && notAllAccessible,
				colors: [...colors],
				services: [...services].map(([label, hex]) => ({ label, hex })),
				terminals,
				spread,
				capsule: colors.size >= 2,
				// schematic sheet: a stop served only by background lines (light rail, ferry…)
				bg: !!(colors.size && [...colors].every((h) => bgHexSet().has(h))),
				// the capsule spans the bundle, so it must follow the SCHEMATIC line's
				// direction here, not the raw platform vectors
				dir: segmentDirAtPart(part.id) || (n && dl > 0.05 ? [dx / dl, dz / dl] : [1, 0]),
				accessible: accessible || (!!st.accessible && part.id === st.mainPartId),
				// cached on the glyph: the drawn ring is picked from this every frame
				fullService: state.stopMarks.get(part.id) !== false,
				main: part.id === st.mainPartId,
				weight: (part.platforms.length || st.platformIds.length || 1),
				label: st.display,
				sub: part.sub,
			});
		}
	}
}

/* ----------------------------------------------------------------------------
 * 5e. CROSS-STREET TRANSFERS (feature 2) — one source, two consumers
 * --------------------------------------------------------------------------
 * Two different stations close enough to walk between are a real interchange even when
 * MTR knows nothing about it — the 14 St / 6 Av case. Each station keeps only its
 * STREET_TRANSFER_NEIGHBOURS nearest neighbours inside STREET_TRANSFER_RADIUS, measured
 * between the closest platform of each, so a dense downtown adds a handful of links
 * rather than a clique; a link counts for BOTH stations whenever EITHER side picked it.
 *
 * Two stations that are ADJACENT STOPS on some service are deliberately excluded. A
 * street transfer exists to reach a line you cannot otherwise reach; between consecutive
 * stops the service itself IS the connection, and on a network whose stops sit ~100
 * blocks apart an unfiltered radius turns every trunk into a footpath and the planner
 * starts telling riders to walk the line instead of riding it.
 *
 * The result is computed ONCE per geometry rebuild and shared: buildGraph turns it into
 * walk edges, buildStreetLinks turns it into the dotted connectors on the map. They can
 * therefore never disagree about which stations are walkable.
 * ------------------------------------------------------------------------- */
function streetTransferPairs() {
	if (state.streetPairs) return state.streetPairs;
	const byStation = new Map();
	for (const pl of state.platforms.values()) {
		if (!pl.stationId) continue;
		if (!byStation.has(pl.stationId)) byStation.set(pl.stationId, []);
		byStation.get(pl.stationId).push(pl);
	}
	const rideAdjacent = new Set();
	for (const rt of state.routes.values()) {
		if (rt.hidden && !state.prefs.showHidden) continue;
		const plats = rt.platforms || [];
		for (let i = 0; i < plats.length - 1; i++) {
			if (!state.legs.get(rt.id + "|" + i)) continue;
			const a = state.platforms.get(plats[i]), b = state.platforms.get(plats[i + 1]);
			if (!a || !b || a.stationId === b.stationId) continue;
			rideAdjacent.add(a.stationId + ">" + b.stationId);
			rideAdjacent.add(b.stationId + ">" + a.stationId);
		}
	}
	const closestPair = (aList, bList) => {
		let best = null;
		for (const a of aList) for (const b of bList) {
			const m = dist(a.xz, b.xz);
			if (!best || m < best.meters) {
				best = { a: a.id, b: b.id, meters: m, stationA: a.stationId, stationB: b.stationId };
			}
		}
		return best;
	};
	const ids = [...byStation.keys()];
	const out = [], seen = new Set();
	for (const sa of ids) {
		const cands = [];
		for (const sb of ids) {
			if (sa === sb || rideAdjacent.has(sa + ">" + sb)) continue;
			const pair = closestPair(byStation.get(sa) || [], byStation.get(sb) || []);
			if (pair && pair.meters <= STREET_TRANSFER_RADIUS) cands.push(pair);
		}
		cands.sort((x, y) => x.meters - y.meters);
		for (const pair of cands.slice(0, STREET_TRANSFER_NEIGHBOURS)) {
			const key = pair.a < pair.b ? pair.a + ">" + pair.b : pair.b + ">" + pair.a;
			if (seen.has(key)) continue;
			seen.add(key);
			out.push(pair);
		}
	}
	state.streetPairs = out;
	return out;
}

/**
 * The drawable form: a dotted connector between the two stations' NEAREST part
 * centroids, so it starts and ends exactly where the two glyphs are. A link whose
 * station part is not drawn (a Layers filter took its only mode away) is dropped rather
 * than left dangling in space.
 */
function buildStreetLinks() {
	state.streetLinks = [];
	const drawnParts = new Set(state.glyphs.map((g) => g.partId));
	for (const pair of streetTransferPairs()) {
		const pa = partOfPlatform(pair.a), pb = partOfPlatform(pair.b);
		if (pa && pb && (!drawnParts.has(pa) || !drawnParts.has(pb))) continue;
		const pla = state.platforms.get(pair.a), plb = state.platforms.get(pair.b);
		const a = (pa && drawnPartPos(pa)) || (pla && schemPt(pla.xz[0], pla.xz[1]));
		const b = (pb && drawnPartPos(pb)) || (plb && schemPt(plb.xz[0], plb.xz[1]));
		if (!a || !b) continue;
		state.streetLinks.push({
			ax: a[0], az: a[1], bx: b[0], bz: b[1],
			dist: pair.meters, partA: pa, partB: pb,
			stationA: pair.stationA, stationB: pair.stationB,
		});
	}
}

/** Dotted connectors between the parts of a split station, with a "90 m" walk chip. */
function buildWalks() {
	state.walks = [];
	for (const st of state.stations.values()) {
		if (st.parts.length < 2) continue;
		const byId = new Map(st.parts.map((p) => [p.id, p]));
		// partWalks name parts by INDEX (the server's form, and splitStationParts'); an
		// id is accepted too. The old lookup only knew ids, so every published walk was
		// dropped and a split station's dots floated unconnected (Canarsie).
		const part = (v) => typeof v === "number" ? st.parts[v] : byId.get(v);
		for (const w of st.partWalks || []) {
			const a = part(w.a), b = part(w.b);
			if (!a || !b) continue;
			const [ax, az] = drawnPartPos(a.id) || [a.x, a.z], [bx, bz] = drawnPartPos(b.id) || [b.x, b.z];
			state.walks.push({ ax, az, bx, bz, dist: w.dist || dist([a.x, a.z], [b.x, b.z]) });
		}
		// no partWalks published: still connect consecutive parts so the split reads
		if (!(st.partWalks || []).length) {
			for (let i = 1; i < st.parts.length; i++) {
				const a = st.parts[i - 1], b = st.parts[i];
				const [ax, az] = drawnPartPos(a.id) || [a.x, a.z], [bx, bz] = drawnPartPos(b.id) || [b.x, b.z];
				state.walks.push({ ax, az, bx, bz, dist: dist([a.x, a.z], [b.x, b.z]) });
			}
		}
	}
}

/* ============================================================================
 * 6. canvas, view maths
 * ========================================================================== */

const canvas = $("map");
const ctx = canvas.getContext("2d");
let staticCanvas = document.createElement("canvas");
let staticDirty = true;
let staticRenderedView = null;    // the view the cached layer was last drawn at

function invalidateStatic() { staticDirty = true; }

function resize() {
	const dpr = window.devicePixelRatio || 1;
	const w = canvas.clientWidth, h = canvas.clientHeight;
	if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
		canvas.width = Math.round(w * dpr); canvas.height = Math.round(h * dpr);
		staticCanvas.width = canvas.width; staticCanvas.height = canvas.height;
		staticRenderedView = null;    // the bitmap is gone — never stale-blit it
		invalidateStatic();
	}
	return dpr;
}

function worldToScreen(x, z) {
	const v = state.view;
	return [canvas.clientWidth / 2 + (x - v.x) * v.scale, canvas.clientHeight / 2 + (z - v.z) * v.scale];
}
function screenToWorld(sx, sy) {
	const v = state.view;
	return [v.x + (sx - canvas.clientWidth / 2) / v.scale, v.z + (sy - canvas.clientHeight / 2) / v.scale];
}

function fitView() {
	const b = state.networkBox;
	if (!b) return;
	const w = canvas.clientWidth || 1280, h = canvas.clientHeight || 800;
	// leave room for the planner card on the left, then shift the world centre right by
	// half that reserve so the network sits in the free part of the canvas
	const padL = w > 900 ? 440 : 40;
	const sx = (w - padL - 60) / Math.max(40, b.maxX - b.minX);
	const sz = (h - 120) / Math.max(40, b.maxZ - b.minZ);
	state.view.scale = clamp(Math.min(sx, sz), 0.02, 20);
	state.view.x = (b.minX + b.maxX) / 2 - (padL - 60) / 2 / state.view.scale;
	state.view.z = (b.minZ + b.maxZ) / 2;
	invalidateStatic();
}

/** World polyline -> screen polyline, dropping points closer than ~1.2 px. */
function toScreenPath(pts) {
	return toScreenPathIdx(pts).pts;
}

/** ...plus, for each kept screen point, the index of the world point it came from. */
function toScreenPathIdx(pts, keep) {
	const out = [], idx = [];
	for (let i = 0; i < pts.length; i++) {
		const p = worldToScreen(pts[i][0], pts[i][1]);
		if (i === 0 || i === pts.length - 1 || (keep && keep[i]) || Math.abs(p[0] - out[out.length - 1][0]) + Math.abs(p[1] - out[out.length - 1][1]) > 1.2) {
			out.push(p);
			idx.push(i);
		}
	}
	return { pts: out, idx };
}

/**
 * A ribbon's drawn screen polyline: its draw points offset laterally by the per-sample
 * slots (assignLocalSlots), in screen pixels, on the side canonicalOffsetSign fixed.
 */
function ribbonScreenPath(rb, unit) {
	// the 2026 MTA sheet draws its lanes leg by leg (mtamap.js)
	if (rb.mtaGeo && state.schem && state.schem.mta && typeof window !== "undefined" && window.MtaMap && window.MtaMap.lanePath) { const l = window.MtaMap.lanePath(rb, unit); if (l) return l; }
	const src = rb.drawPts || rb.pts;
	const sp = toScreenPathIdx(src, rb.octi ? rb.octCorner : null);
	const sign = rb.offSign || 1;
	if (rb.slots && rb.slots.length === src.length) {
		const d = sp.idx.map((i) => rb.slots[i] * unit * sign);
		let line = offsetPolyline(sp.pts, d);
		// joinSchematicLanes: a lone lane's end slid onto a row's lane (in lane units)
		if (rb.endShift && rb.endShift.length === src.length) line = line.map((p, k) => {
			const v = rb.endShift[sp.idx[k]];
			return v ? [p[0] + v[0] * unit, p[1] + v[1] * unit] : p;
		});
		return rb.octi ? roundRibbonCorners(sp, line, d, rb, unit) : line;
	}
	return offsetPolyline(sp.pts, (rb.idx - (rb.count - 1) / 2) * unit * sign);
}

/**
 * Round the corners of a straightened ribbon, in screen space.
 *
 * `sp` is the centreline (screen points + their draw-point indices), `line` the same
 * vertices pushed out to this ribbon's lane by `d`. Each corner gets ONE centre: the
 * centreline's radius grows with the row of lanes turning there (so the innermost lane
 * still has a curve) and is capped by the legs either side; a lane's own radius is that
 * minus its signed offset — the arcs of a bundle are therefore concentric and the gap
 * between lanes stays constant round the bend.
 */
function roundRibbonCorners(sp, line, d, rb, unit) {
	const n = line.length;
	if (n < 3) return line;
	const corners = [];
	for (let i = 1; i < n - 1; i++) if (rb.octCorner[sp.idx[i]]) corners.push(i);
	if (!corners.length) return line;
	const c = sp.pts;
	const cum = [0];
	for (let i = 1; i < n; i++) cum.push(cum[i - 1] + Math.hypot(c[i][0] - c[i - 1][0], c[i][1] - c[i - 1][1]));
	const fillets = new Map();
	for (let k = 0; k < corners.length; k++) {
		const i = corners[k];
		const prev = k > 0 ? corners[k - 1] : 0, next = k < corners.length - 1 ? corners[k + 1] : n - 1;
		// the centreline's turn here
		let ix = c[i][0] - c[i - 1][0], iy = c[i][1] - c[i - 1][1];
		let ox = c[i + 1][0] - c[i][0], oy = c[i + 1][1] - c[i][1];
		let il = Math.hypot(ix, iy), ol = Math.hypot(ox, oy);
		if (il < 1e-6 || ol < 1e-6) continue;
		ix /= il; iy /= il; ox /= ol; oy /= ol;
		const cross = ix * oy - iy * ox, dot = clamp(ix * ox + iy * oy, -1, 1);
		const theta = Math.acos(dot);
		if (theta < 0.2) continue;
		const tan = Math.tan(theta / 2);
		const legIn = (cum[i] - cum[prev]) * (prev === 0 ? 0.9 : 0.48);
		const legOut = (cum[next] - cum[i]) * (next === n - 1 ? 0.9 : 0.48);
		const row = (rb.rowsAt && rb.rowsAt[sp.idx[i]]) || 1;
		const want = unit * ((row - 1) / 2 + 1.7);
		const rc = Math.min(want, Math.min(legIn, legOut) / tan);
		const side = cross >= 0 ? 1 : -1;              // the centre is on the +normal side when > 0
		const r = rc - side * d[i];
		if (r < 0.6) continue;                         // too tight for this lane: stays a corner
		// the lane's own directions at its corner
		const q = line[i];
		let ax = q[0] - line[i - 1][0], ay = q[1] - line[i - 1][1];
		let bx = line[i + 1][0] - q[0], by = line[i + 1][1] - q[1];
		const al = Math.hypot(ax, ay), bl = Math.hypot(bx, by);
		if (al < 1e-6 || bl < 1e-6) continue;
		ax /= al; ay /= al; bx /= bl; by /= bl;
		const th = Math.acos(clamp(ax * bx + ay * by, -1, 1));
		if (th < 0.1) continue;
		let t = r * Math.tan(th / 2);
		const roomIn = Math.hypot(q[0] - line[prev][0], q[1] - line[prev][1]) * (prev === 0 ? 0.95 : 0.5);
		const roomOut = Math.hypot(line[next][0] - q[0], line[next][1] - q[1]) * (next === n - 1 ? 0.95 : 0.5);
		t = Math.min(t, roomIn, roomOut);
		const rr = t / Math.tan(th / 2);
		const sx = q[0] - ax * t, sy = q[1] - ay * t;
		const cx = sx + -ay * rr * side, cy = sy + ax * rr * side;
		const a0 = Math.atan2(sy - cy, sx - cx);
		const steps = Math.max(2, Math.ceil(th / 0.14));
		const arc = [];
		for (let j = 0; j <= steps; j++) {
			const a = a0 + side * th * j / steps;
			arc.push([cx + Math.cos(a) * rr, cy + Math.sin(a) * rr]);
		}
		fillets.set(i, { t, arc });
	}
	if (!fillets.size) return line;
	const out = [];
	let k = 0;
	for (let i = 0; i < n; i++) {
		const f = fillets.get(i);
		if (f) { for (const p of f.arc) out.push(p); continue; }
		while (k < corners.length && corners[k] < i) k++;
		const before = k > 0 ? fillets.get(corners[k - 1]) : null, bi = k > 0 ? corners[k - 1] : -1;
		const after = k < corners.length ? fillets.get(corners[k]) : null, ai = k < corners.length ? corners[k] : -1;
		// a vertex inside a fillet's tangent length has been replaced by the arc
		if (before && Math.hypot(line[i][0] - line[bi][0], line[i][1] - line[bi][1]) <= before.t + 1e-6) continue;
		if (after && Math.hypot(line[i][0] - line[ai][0], line[i][1] - line[ai][1]) <= after.t + 1e-6) continue;
		out.push(line[i]);
	}
	return out;
}

/**
 * Offset a screen polyline along its normals. Each vertex uses the averaged normal of
 * its two adjacent segments, lengthened by the miter factor 1/cos(θ/2) (capped) so a
 * bundle keeps a constant gap around corners instead of pinching.
 */
/**
 * +1 / −1 by the polyline's dominant-axis direction. Companion segments in a
 * corridor run near-parallel, so they share a dominant axis and get the same
 * sign — which is what pins each colour to one side of the bundle regardless of
 * which station-part happened to sort first into the pair key.
 */
function canonicalOffsetSign(pts) {
	const dx = pts[pts.length - 1][0] - pts[0][0];
	const dz = pts[pts.length - 1][1] - pts[0][1];
	return (Math.abs(dx) >= Math.abs(dz) ? dx : dz) >= 0 ? 1 : -1;
}

function offsetPolyline(pts, d) {
	const perVertex = Array.isArray(d);
	if ((!perVertex && !d) || pts.length < 2) return pts;
	const out = [];
	for (let i = 0; i < pts.length; i++) {
		const di = perVertex ? d[i] || 0 : d;
		let nx = 0, ny = 0;
		if (i > 0) {
			const dx = pts[i][0] - pts[i - 1][0], dy = pts[i][1] - pts[i - 1][1];
			const l = Math.hypot(dx, dy) || 1;
			nx += -dy / l; ny += dx / l;
		}
		if (i < pts.length - 1) {
			const dx = pts[i + 1][0] - pts[i][0], dy = pts[i + 1][1] - pts[i][1];
			const l = Math.hypot(dx, dy) || 1;
			nx += -dy / l; ny += dx / l;
		}
		const nl = Math.hypot(nx, ny);
		if (nl < 1e-6) { out.push([pts[i][0], pts[i][1]]); continue; }
		nx /= nl; ny /= nl;
		let miter = 1;
		if (i > 0 && i < pts.length - 1) {
			const ax = pts[i][0] - pts[i - 1][0], ay = pts[i][1] - pts[i - 1][1];
			const bx = pts[i + 1][0] - pts[i][0], by = pts[i + 1][1] - pts[i][1];
			const la = Math.hypot(ax, ay) || 1, lb = Math.hypot(bx, by) || 1;
			const cos = clamp((ax * bx + ay * by) / (la * lb), -1, 1);
			miter = Math.min(2.5, 1 / Math.max(0.35, Math.sqrt((1 + cos) / 2)));
		}
		out.push([pts[i][0] + nx * di * miter, pts[i][1] + ny * di * miter]);
	}
	return out;
}

/**
 * Ribbon stroke width: ~4.5 px at the reference zoom, clamped at both extremes, then
 * multiplied by the settings slider (0.6x - 1.6x).
 */
function ribbonWidth() {
	const z = Math.max(0.05, state.view.scale);
	const scale = clamp(state.prefs.lineScale || 1, LINE_SCALE_MIN, LINE_SCALE_MAX);
	return clamp(4.5 * uiScale() * Math.pow(z / 0.6, 0.3), 2.6, 9) * scale * (AI_EXPORT ? AI_EXPORT.look.lineScale || 1 : 1);
}

function strokePath(g, pts) {
	g.beginPath();
	g.moveTo(pts[0][0], pts[0][1]);
	for (let i = 1; i < pts.length; i++) g.lineTo(pts[i][0], pts[i][1]);
	g.stroke();
}

/* ============================================================================
 * 6b. SAVE AS .AI (aiexport.js)
 * ----------------------------------------------------------------------------
 * The whole network, not the viewport, as an Illustrator file. Nothing is laid out a
 * second time: the draw functions of section 7 run against AiExport.Recorder (a 2D
 * context that writes document objects) at an export view, so ribbons, lane offsets,
 * dots, label placement and bullets are exactly what the canvas draws at that zoom.
 * Each draw function says through `g.ai` which layer its objects go to and what they
 * are called. The basemap is traced from the class-mask tiles into vector shapes.
 * Trains, players and a selected journey are left out.
 * ========================================================================== */

/** Set only while an export draws: {look}. The look's weights are read in section 7. */
let AI_EXPORT = null;
/** The station whose label is drawing its bullets (names the bullet groups). */
let aiBulletOwner = "";
let aiPartNames = null;

/** "4 4* · Line 4" — the Layers-panel name (and swatch name) of one colour. */
function aiLineName(hex) {
	const line = state.lines.get(hex);
	if (!line) return hex;
	if (line.aiName) return line.aiName;
	const count = new Map();
	for (const id of line.routeIds) {
		const rt = state.routes.get(id);
		const d = rt && rt.display ? firstLang(String(rt.display)).trim() : "";
		if (d) count.set(d, (count.get(d) || 0) + 1);
	}
	const display = [...count.entries()].sort((a, b) => b[1] - a[1] || (a[0] < b[0] ? -1 : 1)).map((e) => e[0])[0] || "";
	line.aiDisplay = display;
	// "2 2◊": the diamond marks the express service of the same number
	const labels = [...new Set(lineLabels(hex).map((l) => bulletText(l) + (bulletIsExpress(l) ? "\u25CA" : "")))].join(" ");
	line.aiName = (labels && display && labels !== display ? labels + " · " + display : display || labels || hex);
	return line.aiName;
}

function aiGlyphName(gl) {
	const st = state.stations.get(gl.stationId);
	const name = (st && st.display) || gl.label || "Station";
	return gl.main || !gl.sub ? name : name + " (" + gl.sub + ")";
}

function aiPartName(partId) {
	if (!aiPartNames) {
		aiPartNames = new Map();
		for (const gl of state.glyphs) aiPartNames.set(gl.partId, aiGlyphName(gl));
	}
	return aiPartNames.get(partId) || "?";
}

function aiNearestName(x, z) {
	let best = null, bd = Infinity;
	for (const gl of state.glyphs) {
		const d = (gl.x - x) * (gl.x - x) + (gl.z - z) * (gl.z - z);
		if (d < bd) { bd = d; best = gl; }
	}
	return best ? aiGlyphName(best) : "?";
}

/** One mask tile, waited for: the image, or null when it was never scanned / timed out. */
function aiMaskTile(tx, tz) {
	return new Promise((resolve) => {
		const t0 = now();
		(function poll() {
			maskTileCanvas(tx, tz);                    // queues the fetch on first ask
			const rec = satTileRecord(tx, tz);
			if (rec.maskOk) resolve(rec.mask);
			else if (rec.maskFailed || now() - t0 > 25000) resolve(null);
			else setTimeout(poll, 50);
		})();
	});
}

const AI_MARGIN = 150;         // page points around the network (labels hang over its edge)
const AI_MAX_SIDE = 14000;     // Illustrator's canvas is 16383 pt

/**
 * Builds the document. `lookKey`: "screen" (the current theme) or a key of
 * AiExport.LOOKS. Detail follows the zoom on screen: zoom in first for a bigger sheet
 * with every stop's bullets, out for an overview.
 */
async function buildAiDocument(lookKey) {
	const AX = typeof window !== "undefined" ? window.AiExport : null;
	const b = state.networkBox;
	if (!AX || !b) return null;
	const look = lookKey && lookKey !== "screen" && AX.LOOKS[lookKey] ? AX.LOOKS[lookKey] : { label: "As on screen", palette: {} };
	const spanX = Math.max(40, b.maxX - b.minX), spanZ = Math.max(40, b.maxZ - b.minZ);
	const scale = clamp(Math.max(state.view.scale, look.minScale || 0.3), 0.02, (AI_MAX_SIDE - AI_MARGIN * 2) / Math.max(spanX, spanZ));
	const W = spanX * scale + AI_MARGIN * 2, H = spanZ * scale + AI_MARGIN * 2;
	const palette = Object.assign({}, PALETTE, look.palette);

	// terrain first: it waits for tiles, and nothing below may be interrupted by a frame
	let terrain = null;
	const meta = state.satmeta;
	if (!state.prefs.hideTerrain && meta && meta.available && meta.mask && meta.tiles.length) {
		const m = AI_MARGIN / scale;
		try {
			terrain = await AX.traceTerrain(Object.assign({ meta, bbox: [b.minX - m, b.minZ - m, b.maxX + m, b.maxZ + m],
				getMask: aiMaskTile }, look.terrain || {}));
		} catch (e) { terrain = null; }
	}

	const doc = new AX.Doc({ width: W, height: H, title: "System Map+ (" + look.label + ")" });
	for (const name of ["Background", "Terrain", "Water names", "Streets", "Districts", "Neighbourhoods", "Street names", "Lines", "Interchange bars", "Street transfers", "Stations",
		"Exits", "Places", "Label leaders", "Station labels", "Service letters", "Route bullets", "Accessibility badges",
		"Place labels", "Key"]) doc.layer([name]);
	const lines = [...state.lines.values()].sort((x, y) => x.colorInt - y.colorInt || (x.hex < y.hex ? -1 : 1));
	for (const line of lines) { line.aiName = null; doc.swatch(aiLineName(line.hex), line.hex); }
	AX.Doc.rect(doc.layer(["Background"]), "Land", 0, 0, W, H, { fill: palette.paper, fillSwatch: doc.swatch("Land", palette.paper) });

	// a schematic look (Hertz) lays the network out again for the sheet, then puts the
	// screen's geometry back
	const relayout = !!look.schematic && !state.schem && typeof window !== "undefined" && !!window.Schematic;
	// the 2026 MTA look: every line dead straight at 0 / 45 / 90 degrees (mtamap.js)
	const mta = look.layout === "mta" && !relayout && typeof window !== "undefined" && !!window.MtaMap;
	if (relayout) {
		// the layout needs the sheet's line width to keep light rail off the subway lines
		const sv = state.view, se = AI_EXPORT;
		state.view = Object.assign({}, sv, { scale }); AI_EXPORT = { look };
		const w = ribbonWidth();
		state.view = sv; AI_EXPORT = se;
		SCHEM_SHEET = { scale, lane: w + Math.max(0.6, w * 0.16), width: w };
		SCHEM_FORCE = true; prepareGeometry();
	}
	if (mta) { window.MtaMap.active = true; window.MtaMap.begin(); prepareGeometry(); }
	const saved = { view: state.view, palette: PALETTE, selection: state.selection };
	const measure = document.createElement("canvas").getContext("2d");
	const g = new AX.Recorder(doc, measure);
	const vp = { l: -Infinity, r: Infinity, t: -Infinity, b: Infinity };
	try {
		// the draw functions read the canvas size and the view: lend them the page's
		Object.defineProperty(canvas, "clientWidth", { configurable: true, get: () => W });
		Object.defineProperty(canvas, "clientHeight", { configurable: true, get: () => H });
		state.view = Object.assign({}, state.view, { x: (b.minX + b.maxX) / 2, z: (b.minZ + b.maxZ) / 2, scale });
		state.selection = null;
		PALETTE = palette;
		AI_EXPORT = { look };
		aiPartNames = null;
		labelObstacles = [];
		// the land moves with the stations on a schematic sheet
		const project = (x, z) => worldToScreen(...schemPt(x, z));
		AX.addTerrain(doc, terrain, project, { water: palette.water, parks: palette.forest, snow: palette.snow });
		AI_WATER = aiWaterTester(terrain, project);
		if (!state.prefs.hideStreets && look.streets !== false) drawStreets(g, vp, 1, look);
		// the hand map names places as map text (no pins): drawn after the labels below
		const handPlaces = !!look.lineBullets;
		if (!state.prefs.hidePlaces && !handPlaces) drawDistricts(g, vp, null);
		drawRibbons(g, vp, null, 1);
		if (relayout) { aiDotsOnLanes(); aiMergeHubs(); }
		if (!state.ribbons.length) {
			g.strokeStyle = PALETTE.rawRail; g.lineWidth = 2; g.lineCap = "round";
			for (const r of state.rails.values()) { g.ai.to(["Lines", "Track"], "Track"); strokePath(g, toScreenPath(r.pts)); }
		}
		if (mta) {
			// MTA stops: route-letter bullets on each strip, black transfer bars (mtamap.js)
			window.MtaMap.drawStops(g);
			if (!state.prefs.hideWalks) drawStreetLinks(g, vp, 1);
		} else {
			if (!state.prefs.hideWalks) { drawWalks(g, vp, 1); drawStreetLinks(g, vp, 1); }
			drawGlyphs(g, vp, null);
		}
		if (!state.prefs.hideExits && look.exits !== false) drawExitPins(g, vp, null);
		if (!state.prefs.hidePlaces && !handPlaces && look.places !== false) drawPlaces(g, vp, null);
		let busy = null;
		if (look.ownLabels) busy = aiDrawLabels(g, look, W, H);
		else drawLabels(g, vp, null);
		if (busy && look.lineBullets && !state.prefs.hideBullets) aiDrawLineMarks(g, look, W, H, busy);
		if (busy && mta && !state.prefs.hideBullets) window.MtaMap.drawEnds(g, W, H, busy);
		if (busy) labelObstacles = busy.placed.concat(busy.dots);
		if (!state.prefs.hidePlaces && look.places !== false) {
			if (handPlaces && busy) aiDrawPlaceNames(g, look, W, H, busy);
			else drawPlaceLabels(g, vp, null);
		}
		if (busy && !state.prefs.hideStreets && look.streets !== false) {
			if (handPlaces) aiDrawAreaNames(g, look, W, H, busy);
			drawStreetNames(g, vp, busy.placed.concat(busy.dots), { look, W, H, lineHits: busy.lineHits });
		}
		if (look.key) aiDrawKey(doc, AX, look, palette, W, H, busy);
	} finally {
		delete canvas.clientWidth;
		delete canvas.clientHeight;
		state.view = saved.view;
		state.selection = saved.selection;
		PALETTE = saved.palette;
		AI_EXPORT = null;
		AI_WATER = null;
		aiPartNames = null;
		aiBulletOwner = "";
		if (relayout) { SCHEM_FORCE = false; SCHEM_SHEET = null; prepareGeometry(); }
		if (mta) { window.MtaMap.active = false; window.MtaMap.end(); state.schem = null; prepareGeometry(); }
		invalidateStatic();              // hit boxes and label obstacles were the page's
	}
	doc.children = doc.children.filter((l) => l.children.length);
	doc.scale = scale;
	doc.terrainTiles = terrain ? terrain.tiles : 0;
	return doc;
}

/**
 * Station labels for the printed looks (Hertz, 2026 MTA). The screen's declutterer may
 * drop a label that has no room; a printed sheet may not, and its type must stay off
 * the lines. So every label tries eight sides at growing distances and takes the spot
 * that touches no other label and no station, and crosses the fewest lines; a label
 * pushed far from its dot gets a thin leader. Under the name sits the services line:
 * letters ("1·2·C", the Hertz way) or bullets, then the wheelchair badge.
 * Returns what is now occupied, for the key to avoid.
 */
/**
 * Schematic export: a stop served by ONE line that runs in a row of lanes sits on that
 * line's lane, not on the corridor's centre (Hatstaf Street's dot sat on the D beside
 * Route 19). Moves the glyph itself, so its label and leader follow; the glyphs are
 * rebuilt when the export lays the map out again.
 */
function aiDotsOnLanes() {
	const w = ribbonWidth(), unit = w + Math.max(0.6, w * 0.16);
	const ends = new Map();
	for (const rb of state.ribbons) {
		if (!rb.slots) continue;
		let line = null;
		for (const [pid, first] of [[rb.partA, true], [rb.partB, false]]) {
			const k = pid + "|" + rb.hex;
			if (!ends.has(k)) ends.set(k, []);
			line = line || ribbonScreenPath(rb, unit);
			if (line.length) ends.get(k).push(first ? line[0] : line[line.length - 1]);
		}
	}
	for (const gl of state.glyphs) {
		// one subway line (a background line calling here too still counts as one)
		const own = gl.bg ? [] : gl.colors.filter((h) => !bgHexSet().has(h));
		// a capsule of 2+ lines sits across ITS lanes, not on the corridor centre: when the
		// row's lanes all lie to one side (Barnfield's 3/4) it hung beside them
		if (own.length >= 2 && gl.capsule && !gl.mergeR) {
			const per = [];
			for (const h of own) {
				const list = ends.get(gl.partId + "|" + h);
				if (!list || !list.length) continue;
				let x = 0, y = 0;
				for (const p of list) { x += p[0]; y += p[1]; }
				per.push([x / list.length, y / list.length]);
			}
			if (per.length < 2) continue;
			let a = per[0], b = per[1], far = -1;
			for (const p of per) for (const q of per) { const d = Math.hypot(p[0] - q[0], p[1] - q[1]); if (d > far) { far = d; a = p; b = q; } }
			const cx = (a[0] + b[0]) / 2, cy = (a[1] + b[1]) / 2;
			const [sx, sy] = worldToScreen(gl.x, gl.z);
			if (Math.hypot(cx - sx, cy - sy) > unit * 3 || far > unit * (own.length + 1)) continue;
			// across the lanes: the capsule's long axis runs from lane a to lane b
			if (far > unit * 0.5) gl.dir = [(b[1] - a[1]) / far, -(b[0] - a[0]) / far];
			const ox = gl.x, oz = gl.z;
			[gl.x, gl.z] = screenToWorld(cx, cy);
			for (const o of state.glyphs) if (o.bg && o.stationId === gl.stationId && Math.hypot(o.x - ox, o.z - oz) < 0.5) { o.x = gl.x; o.z = gl.z; }
			for (const w of state.walks) {
				if (Math.hypot(w.ax - ox, w.az - oz) < 0.5) { w.ax = gl.x; w.az = gl.z; }
				if (Math.hypot(w.bx - ox, w.bz - oz) < 0.5) { w.bx = gl.x; w.bz = gl.z; }
			}
			continue;
		}
		if (own.length !== 1) continue;
		const list = ends.get(gl.partId + "|" + own[0]);
		if (!list || !list.length) continue;
		let x = 0, y = 0;
		for (const p of list) { x += p[0]; y += p[1]; }
		x /= list.length; y /= list.length;
		const [sx, sy] = worldToScreen(gl.x, gl.z);
		const d = Math.hypot(x - sx, y - sy);
		if (d < 0.3 || d > unit * 3) continue;
		const ox = gl.x, oz = gl.z;
		[gl.x, gl.z] = screenToWorld(x, y);
		// a background stop drawn AT this glyph (applySchematic) moves with it
		for (const o of state.glyphs) if (o.bg && o.stationId === gl.stationId && Math.hypot(o.x - ox, o.z - oz) < 0.5) { o.x = gl.x; o.z = gl.z; }
		// and so do the interchange bars to it (Kalamazoo's bar kinked to 19's old spot)
		for (const w of state.walks) {
			if (Math.hypot(w.ax - ox, w.az - oz) < 0.5) { w.ax = gl.x; w.az = gl.z; }
			if (Math.hypot(w.bx - ox, w.bz - oz) < 0.5) { w.bx = gl.x; w.bz = gl.z; }
		}
	}
}

/**
 * Schematic export: two parts of one station whose glyphs overlap are drawn as ONE white
 * circle round both (Albany's 1/2/C/E and A/B/D parts read as a lumpy double blob; the
 * hand-made sheet has one big interchange circle).
 */
function aiMergeHubs() {
	const s = uiScale(), w = ribbonWidth();
	const byStation = new Map();
	for (const gl of state.glyphs) {
		gl.mergeR = 0; gl.mergedInto = null;
		if (gl.bg) continue;
		if (!byStation.has(gl.stationId)) byStation.set(gl.stationId, []);
		byStation.get(gl.stationId).push(gl);
	}
	for (const list of byStation.values()) {
		if (list.length < 2) continue;
		const sc = list.map((gl) => ({ gl, p: worldToScreen(gl.x, gl.z), r: glyphRadius(gl, s, w) }));
		const group = sc.map((_, i) => i);
		const find = (i) => group[i] === i ? i : (group[i] = find(group[i]));
		for (let i = 0; i < sc.length; i++) for (let j = i + 1; j < sc.length; j++) {
			const d = Math.hypot(sc[i].p[0] - sc[j].p[0], sc[i].p[1] - sc[j].p[1]);
			// overlapping glyphs merge; so do parts nearly touching when the station has 3+
			// (Kalamazoo's 4 / 19 / A-D dots and their zigzag of bars: one circle on the PDF)
			// ...and two parts whose lines CROSS there (Kalamazoo: the 4 across the A/D)
			const di = sc[i].gl.dir, dj = sc[j].gl.dir;
			const crossing = !!(di && dj) && Math.abs(di[0] * dj[1] - di[1] * dj[0]) > 0.5;
			const lim = crossing ? sc[i].r + sc[j].r + w * 2.6 : sc.length >= 3 ? sc[i].r + sc[j].r + w * 1.6 : Math.max(sc[i].r, sc[j].r) + Math.min(sc[i].r, sc[j].r) * 0.5;
			if (d < lim) { group[find(i)] = find(j); if (crossing) sc[i].cross = sc[j].cross = true; }
		}
		const clusters = new Map();
		sc.forEach((e, i) => { const k = find(i); if (!clusters.has(k)) clusters.set(k, []); clusters.get(k).push(e); });
		for (const c of clusters.values()) {
			if (c.length < 2) continue;
			let x = 0, y = 0, wt = 0;
			for (const e of c) { x += e.p[0] * e.r; y += e.p[1] * e.r; wt += e.r; }
			x /= wt; y /= wt;
			let R = 0;
			for (const e of c) R = Math.max(R, Math.hypot(e.p[0] - x, e.p[1] - y) + e.r);
			// parts on crossing lines: ONE circle where their lines meet (least-squares
			// meeting point of every part's line), just big enough for the lanes through it —
			// a circle round all the dots was as big as Albany's (Ebisu, Kalamazoo)
			const lined = c.filter((e) => e.gl.dir && Number.isFinite(e.gl.dir[0]));
			if (lined.length >= 2 && lined.some((e) => e.cross || c.length >= 3)) {
				let a11 = 0, a12 = 0, a22 = 0, b1 = 0, b2 = 0;
				for (const e of lined) {
					const [dx, dy] = e.gl.dir, l = Math.hypot(dx, dy) || 1, ux = dx / l, uy = dy / l;
					const m11 = 1 - ux * ux, m12 = -ux * uy, m22 = 1 - uy * uy;
					a11 += m11; a12 += m12; a22 += m22;
					b1 += m11 * e.p[0] + m12 * e.p[1]; b2 += m12 * e.p[0] + m22 * e.p[1];
				}
				const det = a11 * a22 - a12 * a12;
				if (det > 0.15 * lined.length * lined.length / 4) {
					const ix = (b1 * a22 - b2 * a12) / det, iy = (a11 * b2 - a12 * b1) / det;
					const gap = Math.max(0.6, w * 0.16), r0 = 6 * s;
					let R2 = r0 * 1.45;
					for (const e of lined) {
						const [dx, dy] = e.gl.dir, l = Math.hypot(dx, dy) || 1;
						const off = Math.abs(-(dy / l) * (ix - e.p[0]) + (dx / l) * (iy - e.p[1]));
						// lanes side by side here: the widest row arriving (1/2/C/E at Albany is two
						// rows of two crossing, not four abreast)
						const nc = (e.gl.colors || []).filter((h) => !bgHexSet().has(h)).length;
						const n = Math.max(1, nc <= 2 ? nc : Math.min(nc, Math.max(2, e.gl.spread || 2)));
						R2 = Math.max(R2, off + (n - 1) / 2 * (w + gap) + w / 2 + 3 * s);
					}
					// the circle may sit a little off the parts' own dots: the PDF puts Ebisu's
					// capsule right on the 3 x B/D crossing
					const reach = Math.max(...c.map((e) => Math.hypot(e.p[0] - ix, e.p[1] - iy)));
					if (Number.isFinite(ix) && reach < R2 + w * 5 && R2 < R) { x = ix; y = iy; R = R2; }
				}
			}
			const head = c.reduce((a, b) => (b.r > a.r ? b : a));
			const old = c.map((e) => [e.gl.x, e.gl.z]);
			[head.gl.x, head.gl.z] = screenToWorld(x, y);
			// the bars between the merged parts shrink to nothing (Kalamazoo's bar poked out)
			for (const wk of state.walks) {
				if (old.some((o) => Math.hypot(wk.ax - o[0], wk.az - o[1]) < 0.5)) { wk.ax = head.gl.x; wk.az = head.gl.z; }
				if (old.some((o) => Math.hypot(wk.bx - o[0], wk.bz - o[1]) < 0.5)) { wk.bx = head.gl.x; wk.bz = head.gl.z; }
			}
			head.gl.mergeR = R;
			for (const e of c) if (e !== head) e.gl.mergedInto = head.gl;
		}
	}
}

function aiDrawLabels(g, look, W, H) {
	const s = uiScale() * (look.labelScale || 1);
	const w = ribbonWidth(), gap = Math.max(0.6, w * 0.16);
	const CELL = 32;
	const grid = new Map();
	const addSample = (x, y, wt) => {
		const k = Math.floor(x / CELL) + "," + Math.floor(y / CELL);
		let a = grid.get(k);
		if (!a) { a = []; grid.set(k, a); }
		a.push(x, y, wt);
	};
	// which way the drawn lines leave each part, on the sheet (a schematic sheet bends them
	// away from the real track): a stop on an east-west run takes a 45-degree name
	const runDirs = new Map();
	const runDir = (part, line, fromEnd) => {
		if (line.length < 2) return;
		const a = fromEnd ? line[line.length - 1] : line[0];
		let b = null, acc = 0;
		for (let k = 1; k < line.length; k++) {
			const p = fromEnd ? line[line.length - 1 - k] : line[k], q = fromEnd ? line[line.length - k] : line[k - 1];
			acc += Math.hypot(p[0] - q[0], p[1] - q[1]);
			b = p;
			if (acc > w * 4) break;
		}
		const l = Math.hypot(b[0] - a[0], b[1] - a[1]);
		if (l < 1) return;
		if (!runDirs.has(part)) runDirs.set(part, []);
		runDirs.get(part).push([(b[0] - a[0]) / l, (b[1] - a[1]) / l]);
	};
	for (const rb of state.ribbons) {
		const line = ribbonScreenPath(rb, w + gap);
		if (!rb.secondary) { runDir(rb.partA, line, false); runDir(rb.partB, line, true); }
		// a name may cross a thin light rail / ferry line sooner than it takes a leader
		// (a ferry's dashes are as heavy as a line; a name over them is hard to read)
		const wt = !rb.secondary || rb.mode === "boat" ? 1 : 0.45;
		for (let i = 1; i < line.length; i++) {
			const a = line[i - 1], b = line[i];
			const n = Math.max(1, Math.ceil(Math.hypot(b[0] - a[0], b[1] - a[1]) / 4));
			for (let k = 0; k <= n; k++) addSample(a[0] + (b[0] - a[0]) * k / n, a[1] + (b[1] - a[1]) * k / n, wt);
		}
	}
	const lineHits = (box) => {
		const m = w * 0.6;
		const x0 = box[0] - m, y0 = box[1] - m, x1 = box[2] + m, y1 = box[3] + m;
		let n = 0;
		for (let cx = Math.floor(x0 / CELL); cx <= Math.floor(x1 / CELL); cx++) {
			for (let cy = Math.floor(y0 / CELL); cy <= Math.floor(y1 / CELL); cy++) {
				const a = grid.get(cx + "," + cy);
				if (!a) continue;
				for (let i = 0; i < a.length; i += 3) if (a[i] >= x0 && a[i] <= x1 && a[i + 1] >= y0 && a[i + 1] <= y1) n += a[i + 2];
			}
		}
		return n;
	};
	const hit = (a, b) => a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1];
	// a light rail stop whose name starts a subway station's beside it (applySchematic's
	// alias) is that station's stop: its square stays an obstacle, it prints no name
	const aliasOf = (state.schem && state.schem.alias) || new Map();
	const dots = state.glyphs.filter((gl) => (gl.colors || []).length).map((gl) => {
		const [x, y] = worldToScreen(gl.x, gl.z);
		const r = (gl.bg ? (gl.drawR || 3) : Math.max(6 * uiScale(), gl.drawR || 0)) + 1.5;
		return { gl, x, y, r, box: [x - r, y - r, x + r, y + r] };
	});
	const placed = [];
	// the spot straight past each line end is the terminal square's (drawn later): no name there
	const reserved = new Set();
	if (look.lineBullets && !state.prefs.hideBullets)
		for (const sp of aiTerminalSpots(look)) {
			const b = aiTerminalBox(look, sp);
			if (lineHits(b) || dots.some((o) => o.gl !== sp.gl && hit(b, o.box))) continue;
			placed.push(b); reserved.add(b);
		}
	const colorInt = (hex) => { const l = state.lines.get(hex); return l ? l.colorInt : 0; };
	const order = dots.slice().sort((a, b) => (!!a.gl.bg !== !!b.gl.bg ? (a.gl.bg ? 1 : -1)
		: a.gl.main !== b.gl.main ? (a.gl.main ? -1 : 1) : b.gl.weight - a.gl.weight));
	// unit directions, most wanted first: beside the dot, then the diagonals, then above / below
	const DIRS = [[1, 0, 0], [-1, 0, 1], [0.72, -0.72, 2], [0.72, 0.72, 2], [-0.72, -0.72, 3], [-0.72, 0.72, 3], [0, -1, 2.5], [0, 1, 2.5]];
	const letters = look.labelStyle !== "bullets";
	const weight = look.labelWeight || 500;
	// one name per station (Thomas): the main part's label lists the services of EVERY
	// part, main lines first, and the other parts stay unlabelled
	const stationHexes = new Map(), stationAccess = new Map(), hasMain = new Set(), stationServices = new Map();
	for (const gl of state.glyphs) {
		if (!stationHexes.has(gl.stationId)) stationHexes.set(gl.stationId, new Set());
		for (const h of gl.colors || []) stationHexes.get(gl.stationId).add(h);
		if (!stationServices.has(gl.stationId)) stationServices.set(gl.stationId, new Map());
		for (const sv of gl.services || []) if (!stationServices.get(gl.stationId).has(sv.label)) stationServices.get(gl.stationId).set(sv.label, sv.hex);
		if (gl.accessible) stationAccess.set(gl.stationId, true);
		if (gl.main) hasMain.add(gl.stationId);
	}
	const bgHex = bgHexSet();
	// an express that stops wherever its line does is no news on a label: only a LIMITED
	// express (it runs past some of its line's stops) keeps its diamond
	const stopsOf = new Map(), lineStops = new Map();
	for (const [sid, m] of stationServices) {
		for (const [label, hex] of m) {
			if (!stopsOf.has(label)) stopsOf.set(label, new Set());
			stopsOf.get(label).add(sid);
			if (!lineStops.has(hex)) lineStops.set(hex, new Set());
			lineStops.get(hex).add(sid);
		}
	}
	const limited = (label, hex) => (stopsOf.get(label) || new Set()).size < (lineStops.get(hex) || new Set()).size;

	// the dot that carries a station's name: its main part, unless that is a background
	// stop drawn hidden under a subway part (Muck Shower's light rail stop) — then the
	// subway part, or the name was placed round a square nobody can see
	const nameDot = new Map();
	for (const gl of state.glyphs) {
		const cur = nameDot.get(gl.stationId);
		const rank = (x) => (x.bg ? 0 : 2) + (x.main ? 1 : 0);
		if (!cur || rank(gl) > rank(cur) || (rank(gl) === rank(cur) && gl.weight > cur.weight)) nameDot.set(gl.stationId, gl);
	}
	for (const d of order) {
		const gl = d.gl;
		if (nameDot.get(gl.stationId) !== gl || aliasOf.has(gl.stationId)) continue;
		// a station is a background stop only when every part of it is
		const lbg = !!gl.bg && [...(stationHexes.get(gl.stationId) || [])].every((h) => bgHex.has(h));
		const size = (lbg ? 10 : gl.weight >= 3 ? 16 : 14.5) * s * labelScale();
		const name = gl.label;
		const hexes = [...(stationHexes.get(gl.stationId) || gl.colors || [])]
			.sort((a, b) => (bgHex.has(a) - bgHex.has(b)) || colorInt(a) - colorInt(b) || (a < b ? -1 : 1));
		const marks = [];
		// the services that STOP here (a limited express that runs past is left off);
		// the line's whole list only when the stop data is missing
		const stops = stationServices.get(gl.stationId);
		if (!state.prefs.hideBullets && look.labelStyle !== "names" && !lbg) {
			// a subway station's name does not list the light rail / ferry stops in it:
			// those have their own small labels (the hand map's way)
			const mainHex = hexes.filter((h) => !bgHex.has(h));
			for (const hex of mainHex.length ? mainHex : hexes) {
				const own = stops && stops.size ? [...stops].filter(([, h]) => h === hex).map(([l]) => l) : lineLabels(hex);
				// a sheet with bullet rows along the lines (Hertz) shows the diamonds THERE, the
				// hand map's way ("3 4 ◆4" beside the line); its labels are plain letters
				for (const label of own) if (look.lineBullets || !bulletIsExpress(label) || limited(label, hex)) marks.push({ hex, label });
			}
			marks.sort((a, b) => compareServiceLabels(bulletText(a.label), bulletText(b.label)) || (bulletIsExpress(a.label) - bulletIsExpress(b.label)));
		}
		// letters for the plain services; an express service keeps its diamond (a small
		// bullet after the letters), so "4·◆4" says the express stops here too
		const plain = letters && !look.lineBullets ? marks.filter((m) => !bulletIsExpress(m.label)) : marks;
		const diam = letters && !look.lineBullets ? marks.filter((m) => bulletIsExpress(m.label)) : [];
		const text2 = letters ? plain.map((m) => bulletText(m.label)).filter((t, i, a) => a.indexOf(t) === i).join("·") : "";
		const size2 = size * 0.62;
		const R = size * 0.36, pitch = R * 2.25;
		const dR = size2 * 0.66, dPitch = dR * 2.75;
		// a light rail / ferry stop is a quiet name only: no letters, no badge
		const badge = !lbg && (gl.accessible || stationAccess.get(gl.stationId)) ? size2 * 1.25 : 0;
		g.font = weight + " " + size.toFixed(1) + "px " + FONT;
		// a long name may also go on two lines (the hand map's "Blackbriar / Island"),
		// split at the space nearest its middle; one line is preferred
		const variants = [[name]];
		if (name && name.length >= 14 && name.includes(" ") && AI_EXPORT && AI_EXPORT.look.lineBullets) {
			let cut = -1;
			for (let i = 0; i < name.length; i++) if (name[i] === " " && (cut < 0 || Math.abs(i - name.length / 2) < Math.abs(cut - name.length / 2))) cut = i;
			if (cut > 0) variants.push([name.slice(0, cut), name.slice(cut + 1)]);
		}
		const tws = variants.map((v) => Math.max(...v.map((t) => (t ? g.measureText(t).width : 0))));
		const tw = tws[0];
		g.font = "700 " + size2.toFixed(1) + "px " + FONT;
		const w2core = letters ? (text2 ? g.measureText(text2).width : 0) + (diam.length ? diam.length * dPitch + (text2 ? size2 * 0.2 : 0) : 0)
			: Math.min(marks.length, MAX_LABEL_BULLETS) * pitch;
		const w2 = w2core + (badge ? badge + (w2core ? size2 * 0.35 : 0) : 0);
		if (!name && !w2) continue;
		const h2 = w2 ? Math.max(size2 * 1.25, letters ? 0 : R * 2.2) : 0;
		const dims = (vi) => {
			const h1 = name ? size * 1.0 * variants[vi].length : 0;
			return { h1, bw: Math.max(tws[vi], w2), bh: h1 + h2 + (h1 && h2 ? size * 0.08 : 0) };
		};
		const pad = 5 * s;
		let best = null;
		// the hand map: one name per station, set by whichever of its dots has room
		// (Canarsie's name hung off the L/C/E capsule on a leader across the 3)
		const anchors = [d];
		if (!lbg && AI_EXPORT && AI_EXPORT.look.lineBullets)
			for (const o of dots) if (o !== d && o.gl.stationId === gl.stationId && !o.gl.bg && !o.gl.mergedInto) anchors.push(o);
		// a dot on an east-west line may take a 45-degree name
		const rd = runDirs.get(gl.partId) || [];
		const flat = rd.length > 0 && rd.every((v) => Math.abs(v[1]) < 0.38);
		const rotOk = !lbg && !!name && (rd.length ? flat : !!gl.dir && Math.abs(gl.dir[1]) < 0.4) && !!(AI_EXPORT && AI_EXPORT.look.lineBullets);
		// ...and on the PDF every plain stop on such a run DOES (Fey River, Patagonia, Atlantic,
		// Levi): one line, no capsule, not a hub. Interchanges keep upright names (Albany).
		const rotPref = rotOk && flat && !gl.capsule && !gl.mergeR && gl.weight < 3
			&& hexes.filter((h) => !bgHex.has(h)).length <= 1;
		// a background stop's name sits right by its dot or not at all (no leader lines)
		// half-steps out (a name beside a two-lane row needs just past the far lane, not a whole
		// step further: Muck Shower hung on a leader, Fey River lost its 30-degree name)
		for (let ring = 0; ring < (lbg ? 6 : 28) && !(best && best.cost < 6 && (!rotPref || best.rot || ring > 4)); ring++) {
			const dist0 = d.r + pad + ring * size * 0.4;
			for (let vi = 0; vi < variants.length; vi++) {
			const { bw, bh, h1 } = dims(vi);
			for (const an of anchors) {
			const aDist = dist0 - d.r + an.r;
			for (const [dx, dy, pref1] of DIRS) {
				const pref = pref1 + (an === d ? 0 : 4);
				const ax = an.x + dx * aDist, ay = an.y + dy * aDist;
				const x0 = dx > 0.1 ? ax : dx < -0.1 ? ax - bw : ax - bw / 2;
				const y0 = dy > 0.1 ? ay : dy < -0.1 ? ay - bh : ay - bh / 2;
				const box = [x0 - 2, y0 - 1.5, x0 + bw + 2, y0 + bh + 1.5];
				let hard = 0;
				if (box[0] < 6 || box[1] < 6 || box[2] > W - 6 || box[3] > H - 6) hard++;
				for (const p of placed) if (hit(box, p)) hard++;
				for (const o of dots) if (o !== an && hit(box, o.box)) hard++;
				// a light rail stop's name never sits nearer another stop of its own line than its
				// own dot (Jefferson Avenue's name read as Washington Avenue's)
				if (lbg && AI_EXPORT && AI_EXPORT.look.lineBullets) {
					const bd = (o) => Math.hypot(Math.max(box[0] - o.x, 0, o.x - box[2]), Math.max(box[1] - o.y, 0, o.y - box[3]));
					const own = bd(an), mine = stationHexes.get(gl.stationId) || new Set();
					for (const o of dots) {
						if (o === an || o.gl.stationId === gl.stationId || bd(o) >= own - 1) continue;
						if ([...(stationHexes.get(o.gl.stationId) || [])].some((h) => mine.has(h))) { hard++; break; }
					}
				}
				// a printed label stays by its dot: crossing a line costs less than a long leader
				// a leader line (ring 6+) is the hand map's last resort: a name crossing a thin
				// line by its dot reads better than one hung off a long hairline
				const cost = hard * 1000 + lineHits(box) * 3 + pref + ring * (AI_EXPORT && AI_EXPORT.look.lineBullets ? 8 : 3.5) + vi * 5
					+ (ring >= 6 && AI_EXPORT && AI_EXPORT.look.lineBullets ? 80 : 0);
				if (!best || cost < best.cost) best = { cost, hard, box, x0, y0, dx, ring, vi, an };
			}
			}
			// the hand map's answer to an east-west line: the name set at 30 degrees, rising
			// from the dot above the line or rising INTO it from below. Never 60 (Thomas: "60
			// is unpleasurable") — the bullet rows are placed after the names and step aside.
			if (rotOk && ring <= 4) {
				for (const [deg, extra] of [[30, 0]]) {
				const th = deg * Math.PI / 180;
				const ux = Math.cos(th), uy = -Math.sin(th), vx = Math.sin(th), vy = Math.cos(th);
				// clear of its own glyph (a capsule reaches further than its radius)
				const off = d.r * (gl.capsule ? 1.9 : 1) + pad * 0.6 + ring * size * 0.25;
				// a plain stop on the run prefers it; anything else only where the upright
				// names would need a far ring or a leader
				// k 2: FALLING at 30 degrees from the dot, below the line (the PDF's "John Kennedy
				// Peninsula", "Redwood Forest"), the letters under its start by the dot
				for (const [k, pref0] of rotPref ? [[0, -1], [1, 1.5], [2, -0.5]] : [[0, 30], [1, 33], [2, 34]]) {
					const pref = pref0 + extra;
					const thk = k === 2 ? -th : th;
					const ux = Math.cos(thk), uy = -Math.sin(thk), vx = Math.sin(thk), vy = Math.cos(thk);
					// k 0: the block's lower-left corner sits on the dot's diagonal, far enough
					// out to clear the line (the small service letters under the name touched it);
					// k 1: its upper-right corner, the name ending at the dot from below-left
					const offL = Math.max(off, (d.r + 1.5) / Math.sin(th) + ring * size * 0.25);
					const ox = k === 0 ? d.x + ux * offL - vx * bh : k === 2 ? d.x + ux * offL : d.x - ux * (offL + bw);
					const oy = k === 0 ? d.y + uy * offL - vy * bh : k === 2 ? d.y + uy * offL : d.y - uy * (offL + bw);
					// small squares along BOTH rows of the block (the name, then the letters
					// under it): one row of boxes down the middle missed the letters, which
					// then sat on the next lane (Fey River) or a terminal square (Armory)
					const boxes = [];
					const rows2 = h2 && h1 ? [[h1 / 2, h1 * 0.95], [h1 + (bh - h1) / 2, (bh - h1) + 2]] : [[bh / 2, bh * 0.9]];
					for (const [vo, side] of rows2) {
						// the letters row sits at the dot's end of the name: under its start when
						// the name rises from the dot, under its END when it ends at the dot (k 1)
						const second = vo > bh * 0.6, rowLen = second ? w2 + 2 : bw, rowAt = second && k === 1 ? bw - w2 - 2 : 0;
						// evenly from end to end, both ends always covered (stepping from the start
						// stopped short of the badge at the row's end)
						const t1 = Math.max(side / 2, rowLen - side / 2), nB = Math.max(1, Math.ceil((t1 - side / 2) / (side * 0.6)) + 1);
						for (let q = 0; q < nB; q++) {
							const t = rowAt + (nB === 1 ? side / 2 : side / 2 + (t1 - side / 2) * q / (nB - 1));
							const cx = ox + ux * t + vx * vo, cy = oy + uy * t + vy * vo;
							// padded like an upright block (2 / 1.5): a place name stopped 1 px short
							// of the rotated badge's corner and touched it (Towpath at Atlantic)
							boxes.push([cx - side / 2 - 2, cy - side / 2 - 1.5, cx + side / 2 + 2, cy + side / 2 + 1.5]);
						}
					}
					let hard = 0, lh = 0;
					for (const b of boxes) {
						if (b[0] < 6 || b[1] < 6 || b[2] > W - 6 || b[3] > H - 6) hard++;
						for (const p of placed) if (hit(b, p)) hard++;
						for (const o of dots) if (o !== d && hit(b, o.box)) hard++;
						lh += lineHits(b);
					}
					const cost = hard * 1000 + lh * 3 + pref + ring * 8 + vi * 5;
					if (!best || cost < best.cost) {
						const bb = boxes.reduce((a, b) => [Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[2], b[2]), Math.max(a[3], b[3])]);
						best = { cost, hard, box: bb, boxes, x0: 0, y0: 0, dx: k === 1 ? -1 : 1, ring: 0, vi, rot: [ox, oy, thk] };
					}
				}
				}
			}
			}
		}
		// on a printed sheet a background stop's quiet name never sits on a line
		if (lbg && best && AI_EXPORT && AI_EXPORT.look.lineBullets && lineHits(best.box) > 0) continue;
		if (!best || (best.hard && lbg)) continue;      // no room: a background stop goes unnamed
		if (best.boxes) placed.push(...best.boxes); else placed.push(best.box);
		const { h1, bw } = dims(best.vi);
		if (best.rot) { g.save(); g.translate(best.rot[0], best.rot[1]); g.rotate(-best.rot[2]); }
		const align = best.dx > 0.1 ? "left" : best.dx < -0.1 ? "right" : "center";
		const edge = (wd) => align === "left" ? best.x0 : align === "right" ? best.x0 + bw - wd : best.x0 + (bw - wd) / 2;
		const label = aiGlyphName(gl);
		if (best.ring >= 6) {
			const an = best.an || d;
			const tx = clamp(an.x, best.box[0], best.box[2]), ty = clamp(an.y, best.box[1], best.box[3]);
			const l = Math.hypot(tx - an.x, ty - an.y) || 1;
			g.ai.to(["Label leaders"], label);
			g.strokeStyle = PALETTE.ink3; g.lineWidth = 0.7 * s; g.setLineDash([]);
			g.beginPath(); g.moveTo(an.x + (tx - an.x) / l * an.r, an.y + (ty - an.y) / l * an.r); g.lineTo(tx, ty); g.stroke();
		}
		g.textAlign = "left";
		if (name) {
			g.ai.to(["Station labels"], label);
			g.font = weight + " " + size.toFixed(1) + "px " + FONT;
			g.fillStyle = lbg ? PALETTE.ink3 : PALETTE.ink;
			variants[best.vi].forEach((t, k) => g.fillText(t, edge(g.measureText(t).width), best.y0 + size * (0.84 + k)));
		}
		if (w2) {
			const top = best.y0 + (h1 ? h1 + size * 0.08 : 0);
			let x = edge(w2);
			if (letters && (text2 || diam.length)) {
				if (text2) {
					g.ai.to(["Service letters"], label);
					g.font = "700 " + size2.toFixed(1) + "px " + FONT;
					g.fillStyle = PALETTE.ink;
					g.fillText(text2, x, top + size2 * 0.95);
				}
				if (diam.length) {
					let dx = x + (text2 ? g.measureText(text2).width + size2 * 0.2 : 0) + dPitch / 2;
					aiBulletOwner = label;
					for (const m of diam) { drawBullet(g, dx, top + size2 * 0.62, dR, m.hex, m.label); dx += dPitch; }
					aiBulletOwner = "";
				}
				x += w2core + size2 * 0.35;
			} else if (!letters && marks.length) {
				aiBulletOwner = label;
				for (const m of marks.slice(0, MAX_LABEL_BULLETS)) { drawBullet(g, x + pitch / 2, top + h2 / 2, R, m.hex, m.label); x += pitch; }
				aiBulletOwner = "";
				x += size2 * 0.35;
			}
			if (badge) {
				g.ai.group(["Accessibility badges"], label);
				drawAccessBadge(g, x, top + (h2 - badge) / 2, badge, gl.partial);
				g.ai.end();
			}
		}
		if (best.rot) g.restore();
	}
	return { placed: placed.filter((b) => !reserved.has(b)), dots: dots.map((o) => o.box), lineHits };
}

/**
 * The printed map's line marks (Thomas's hand-drawn Baker Metro map): a row of route
 * bullets beside the line partway between stations — every service running in that
 * stretch, in colour order, laid along the line — and a square letter at each end of a
 * service. Placed after the station labels so they only take room the labels left:
 * squares first (they belong to one spot), then bullets on the longest clear stretches
 * until every service has one every `spacing` of the sheet. Background lines
 * (light rail, cable, ferry) get neither, as on the hand map.
 */
/**
 * The line ends of the export: per terminal part its end squares and the way out along
 * its line. Shared by the labels (which keep the spot straight past the end free, the
 * PDF's place for the square: Deep Canyon's 1 above it, Armory's 1 right of it) and the
 * line marks that draw the squares there.
 */
function aiTerminalSpots(look) {
	const s = uiScale() * (look.labelScale || 1);
	const w = ribbonWidth();
	const R = Math.max(w * 1.15, 6.5 * s);
	const colorInt = (hex) => { const l = state.lines.get(hex); return l ? l.colorInt : 0; };
	const byOrder = (a, b) => compareServiceLabels(a.label, b.label) || colorInt(a.hex) - colorInt(b.hex);
	const mainRoute = (rt) => rt && !rt.hidden && !routeIsSecondary(rt) && (rt.mode || "train") !== "boat";
	const ends = new Map();                   // partId -> [{hex, label}]
	for (const rt of visibleRoutes()) {
		if (!mainRoute(rt) || !rt.platforms || rt.platforms.length < 2) continue;
		const a = partOfPlatform(rt.platforms[0]), b = partOfPlatform(rt.platforms[rt.platforms.length - 1]);
		if (!a || !b || a === b) continue;    // a loop has no end
		const label = routeServiceLabel(rt);
		if (!label) continue;
		for (const part of [a, b]) {
			if (!ends.has(part)) ends.set(part, []);
			const list = ends.get(part);
			if (!list.some((m) => bulletText(m.label) === bulletText(label))) list.push({ hex: rt.hex, label });
		}
	}
	const out = [];
	for (const [part, marks0] of ends) {
		const gl = state.glyphs.find((x) => x.partId === part);
		if (!gl) continue;
		// a short-turn (a service ending where its line runs on) gets no end square
		const marks = marks0.filter((m) => gl.terminals && gl.terminals.has(m.hex));
		if (!marks.length) continue;
		marks.sort(byOrder);
		// a part drawn inside another's circle (aiMergeHubs) ends its lines at THAT circle:
		// the squares go round it (Albany's A/B/D ends were searched for inside it, never placed)
		const head = gl.mergedInto || gl;
		const [gx, gy] = worldToScreen(head.x, head.z);
		// the way out of the station along its line: the squares want to sit where the
		// line would go on — measured on the line's OWN drawn lane, near the end
		let ox = 0, oy = 0;
		for (const rb of state.ribbons) {
			if (rb.secondary || (rb.partA !== part && rb.partB !== part) || !marks.some((m) => m.hex === rb.hex)) continue;
			const sp = toScreenPathIdx(rb.drawPts || rb.pts, rb.octi ? rb.octCorner : null).pts;
			if (sp.length < 2) continue;
			const path = rb.partA === part ? sp : sp.slice().reverse();
			let d = 0, k = 1;
			while (k < path.length - 1 && d + Math.hypot(path[k][0] - path[k - 1][0], path[k][1] - path[k - 1][1]) < R * 4) { d += Math.hypot(path[k][0] - path[k - 1][0], path[k][1] - path[k - 1][1]); k++; }
			const l = Math.hypot(path[0][0] - path[k][0], path[0][1] - path[k][1]) || 1;
			ox += (path[0][0] - path[k][0]) / l; oy += (path[0][1] - path[k][1]) / l;
		}
		const ol = Math.hypot(ox, oy);
		const base = ol > 0.2 ? Math.atan2(oy, ox) : Math.PI / 2;
		// two parts merged into one circle share one row per side
		const same = out.find((o) => o.gl === head && Math.abs(Math.atan2(Math.sin(o.base - base), Math.cos(o.base - base))) < Math.PI / 3);
		if (same) { for (const m of marks) if (!same.marks.some((q) => bulletText(q.label) === bulletText(m.label))) same.marks.push(m); same.marks.sort(byOrder); continue; }
		out.push({ gl: head, part, marks, base, gx, gy });
	}
	return out;
}

/** The box a terminal row takes straight past its line's end (ring 0, no turn). */
function aiTerminalBox(look, spot) {
	const s = uiScale() * (look.labelScale || 1);
	const w = ribbonWidth();
	const R = Math.max(w * 1.15, 6.5 * s), Q = R * 1.08, qPitch = Q * 2.25;
	const rowW = spot.marks.length * qPitch - (qPitch - Q * 2);
	const gr = Math.max(6 * uiScale(), spot.gl.drawR || 0);
	const dx = Math.cos(spot.base), dy = Math.sin(spot.base);
	const dist0 = gr + Q * 0.6 + Math.abs(dx) * rowW / 2 + Math.abs(dy) * Q;
	const cx = spot.gx + dx * dist0, cy = spot.gy + dy * dist0;
	return [cx - rowW / 2 - 1.5, cy - Q - 1.5, cx + rowW / 2 + 1.5, cy + Q + 1.5];
}

function aiDrawLineMarks(g, look, W, H, busy) {
	const s = uiScale() * (look.labelScale || 1);
	const w = ribbonWidth(), gap = Math.max(0.6, w * 0.16), unit = w + gap;
	const R = Math.max(w * 1.15, 6.5 * s), pitch = R * 2.3;
	const hit = (a, b) => a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1];
	const own = [];
	const free = (box) => {
		if (box[0] < 6 || box[1] < 6 || box[2] > W - 6 || box[3] > H - 6) return false;
		for (const p of busy.placed) if (hit(box, p)) return false;
		for (const p of busy.dots) if (hit(box, p)) return false;
		for (const p of own) if (hit(box, p)) return false;
		return busy.lineHits(box) === 0;
	};
	const colorInt = (hex) => { const l = state.lines.get(hex); return l ? l.colorInt : 0; };
	// by service, the local before its diamond ("3 4 ◆4"; an express route's colour can
	// sit a shade off its line's and must not split them)
	const byOrder = (a, b) => compareServiceLabels(a.label, b.label) || colorInt(a.hex) - colorInt(b.hex);
	const mainRoute = (rt) => rt && !rt.hidden && !routeIsSecondary(rt) && (rt.mode || "train") !== "boat";

	/* --- the screen centreline of a bundle: its shared reference path, unshifted --- */
	const centreOf = (rb) => {
		const src = rb.drawPts || rb.pts;
		const sp = toScreenPathIdx(src, rb.octi ? rb.octCorner : null).pts;
		const cum = [0];
		for (let i = 1; i < sp.length; i++) cum.push(cum[i - 1] + Math.hypot(sp[i][0] - sp[i - 1][0], sp[i][1] - sp[i - 1][1]));
		return { pts: sp, cum, len: cum[cum.length - 1] };
	};
	const at = (c, d) => {
		d = clamp(d, 0, c.len);
		let i = 1;
		while (i < c.pts.length - 1 && c.cum[i] < d) i++;
		const a = c.pts[i - 1], b = c.pts[i], l = (c.cum[i] - c.cum[i - 1]) || 1, f = (d - c.cum[i - 1]) / l;
		return { x: a[0] + (b[0] - a[0]) * f, y: a[1] + (b[1] - a[1]) * f, tx: (b[0] - a[0]) / l, ty: (b[1] - a[1]) / l };
	};

	const centres = new Map();
	const centre = (rb) => { let c = centres.get(rb); if (!c) { c = centreOf(rb); centres.set(rb, c); } return c; };
	/* --- 1. terminal squares --- */
	const Q = R * 1.08, qPitch = Q * 2.25;
	const placedAt = new Map();               // label -> [[x, y]] (squares and bullets)
	for (const { gl, marks, base, gx, gy } of aiTerminalSpots(look)) {
		const rowW = marks.length * qPitch - (qPitch - Q * 2);
		const gr = Math.max(6 * uiScale(), gl.drawR || 0);
		let best = null;
		// (a crowded hub such as Albany may find no room: further out the row floats far
		// from its circle, worse than none; the PDF prints no squares at Albany either)
		for (let ring = 0; ring < 4 && !best; ring++) {
			for (const k of [0, 1, -1, 2, -2, 3, -3, 4]) {
				const ang = base + k * Math.PI / 4;
				const dx = Math.cos(ang), dy = Math.sin(ang);
				// the row's centre sits so its near edge clears the dot by the same gap on every side
				const dist0 = gr + Q * 0.6 + ring * Q * 1.6 + Math.abs(dx) * rowW / 2 + Math.abs(dy) * Q;
				const cx = gx + dx * dist0, cy = gy + dy * dist0;
				const box = [cx - rowW / 2 - 1.5, cy - Q - 1.5, cx + rowW / 2 + 1.5, cy + Q + 1.5];
				if (free(box)) { best = { cx, cy, box }; break; }
			}
		}
		if (!best) continue;
		own.push(best.box);
		aiBulletOwner = "end – " + aiGlyphName(gl);
		let x = best.cx - rowW / 2 + Q;
		for (const m of marks) {
			drawBullet(g, x, best.cy, Q, m.hex, bulletText(m.label) + "#");
			for (const l of [m.label, bulletText(m.label), bulletText(m.label) + "*"]) {
				if (!placedAt.has(l)) placedAt.set(l, []);
				placedAt.get(l).push([x, best.cy]);
			}
			x += qPitch;
		}
		aiBulletOwner = "";
	}

	/* --- 2. bullets beside the line --- */
	// every main ribbon's centreline once, for "which services run beside this spot"
	const runs = [];
	// an express folded into its line's local segments (it runs past their stops) still
	// runs beside them: its diamond belongs in their rows
	const folded = new Map();                 // ribbon id -> routes of expresses drawn on it
	for (const seg of state.segByPair.values()) {
		if (!seg.suppressed || !seg.coveredBy || !seg.coveredBy.length) continue;
		for (const id of seg.coveredBy) {
			if (!folded.has(id)) folded.set(id, []);
			folded.get(id).push(...(seg.routes || []));
		}
	}
	for (const rb of state.ribbons) {
		if (rb.secondary || rb.hidden || rb.mode === "boat") continue;
		const c = centre(rb);
		if (c.len < 1) continue;
		let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
		for (const p of c.pts) { x0 = Math.min(x0, p[0]); y0 = Math.min(y0, p[1]); x1 = Math.max(x1, p[0]); y1 = Math.max(y1, p[1]); }
		const marks = [];
		for (const rt of (rb.routes || []).concat(folded.get(rb.id) || [])) {
			if (!mainRoute(rt)) continue;
			const label = routeServiceLabel(rt);
			if (label && !marks.some((m) => m.label === label)) marks.push({ hex: rt.hex, label });
		}
		if (marks.length) runs.push({ rb, c, box: [x0, y0, x1, y1], marks });
	}
	const nearOn = (c, x, y) => {
		let best = Infinity, tx = 0, ty = 0;
		for (let i = 1; i < c.pts.length; i++) {
			const a = c.pts[i - 1], b = c.pts[i];
			const dx = b[0] - a[0], dy = b[1] - a[1], l2 = dx * dx + dy * dy || 1;
			const f = clamp(((x - a[0]) * dx + (y - a[1]) * dy) / l2, 0, 1);
			const d = Math.hypot(a[0] + dx * f - x, a[1] + dy * f - y);
			if (d < best) { best = d; const l = Math.sqrt(l2); tx = dx / l; ty = dy / l; }
		}
		return { d: best, tx, ty };
	};
	// the services beside point (x, y) heading (tx, ty): every run through it in parallel
	const beside = (x, y, tx, ty) => {
		const out = [];
		for (const r of runs) {
			const m = r.rb.count * unit;
			if (x < r.box[0] - m || x > r.box[2] + m || y < r.box[1] - m || y > r.box[3] + m) continue;
			const n = nearOn(r.c, x, y);
			if (n.d > m * 0.5 + 1 || Math.abs(n.tx * tx + n.ty * ty) < 0.94) continue;
			for (const mk of r.marks) if (!out.some((o) => o.label === mk.label)) out.push(mk);
		}
		return out.sort(byOrder).slice(0, 6);
	};
	const spacing = Math.max(W, H) * 0.2;
	const wants = (marks, x, y, sp) => marks.some((m) => !(placedAt.get(m.label) || []).some((p) => Math.hypot(p[0] - x, p[1] - y) < sp));
	const list = runs.slice().sort((a, b) => b.c.len - a.c.len);
	// second pass: only services that still have no bullet anywhere
	for (const sp of [spacing, Infinity]) {
		for (const run of list) {
			const c = run.c;
			let done = null;
			for (const t of [0.5, 0.4, 0.6, 0.32, 0.68, 0.25, 0.75]) {
				const d = c.len * t;
				const pm = at(c, d);
				const marks = beside(pm.x, pm.y, pm.tx, pm.ty);
				// the row is laid along the line: on a line drawn right to left (or bottom to
				// top) it is reversed, so it always reads "3 4 ◆4"
				if (pm.tx < -0.2 || (Math.abs(pm.tx) <= 0.2 && pm.ty < 0)) marks.reverse();
				if (!marks.length || !wants(marks, pm.x, pm.y, sp)) continue;
				const n = marks.length, rowL = n * pitch - (pitch - R * 2);
				if (d - rowL / 2 < R * 3 || d + rowL / 2 > c.len - R * 3) continue;
				const p0 = at(c, d - rowL / 2), p1 = at(c, d + rowL / 2);
				// only on a straight stretch: a row of discs round a bend reads as a stray
				if (p0.tx * p1.tx + p0.ty * p1.ty < Math.cos(Math.PI / 9)) continue;
				// the bundle's edge: the widest run here, measured from this run's centreline
				const half = Math.max(...runs.filter((r) => marks.some((m) => r.marks.includes(m))).map((r) => r.rb.count)) * unit / 2;
				for (const side of [1, -1]) {
					const nx = -pm.ty * side, ny = pm.tx * side;
					const off = half + R * 1.3;
					const pts = [], boxes = [];
					for (let i = 0; i < n; i++) {
						const q = at(c, d - rowL / 2 + R + i * pitch);
						const x = q.x + nx * off, y = q.y + ny * off;
						pts.push([x, y]);
						boxes.push([x - R - 1.5, y - R - 1.5, x + R + 1.5, y + R + 1.5]);
					}
					if (boxes.every(free)) { done = { pts, boxes, marks }; break; }
				}
				if (done) break;
			}
			if (!done) continue;
			own.push(...done.boxes);
			aiBulletOwner = aiPartName(run.rb.partA) + " – " + aiPartName(run.rb.partB);
			done.marks.forEach((m, i) => {
				const [x, y] = done.pts[i];
				drawBullet(g, x, y, R, m.hex, m.label);
				if (!placedAt.has(m.label)) placedAt.set(m.label, []);
				placedAt.get(m.label).push([x, y]);
			});
			aiBulletOwner = "";
		}
	}
	busy.placed.push(...own);
}

/**
 * The key: title, every line with its bullets and name, and what the station marks mean.
 * It takes the page corner where it covers nothing; with no free corner the sheet grows
 * to the right for it.
 */
function aiDrawKey(doc, AX, look, palette, W, H, busy) {
	const D = AX.Doc;
	const f = clamp(W / 190, 11, 30);                 // body type, in page points
	// one row per line NAME (three lines all called "BakerLink" share a row), subway
	// lines first, then the background light rail / ferries
	const bgKey = bgHexSet();
	const byName = new Map();
	for (const line of state.lines.values()) {
		aiLineName(line.hex);
		const name = line.aiDisplay || "";
		let row = byName.get(name);
		if (!row) { row = { name, marks: [], bg: true, hex: line.hex }; byName.set(name, row); }
		if (!bgKey.has(line.hex)) row.bg = false;
		for (const label of line.serviceLabels) if (!row.marks.some((m) => m.label === label)) row.marks.push({ label, hex: line.hex });
	}
	const lines = [...byName.values()];
	for (const r of lines) r.marks.sort((a, b) => compareServiceLabels(bulletText(a.label), bulletText(b.label)) || (bulletIsExpress(a.label) - bulletIsExpress(b.label)));
	lines.sort((x, y) => (x.bg - y.bg) || compareServiceLabels(bulletText((x.marks[0] || {}).label || ""), bulletText((y.marks[0] || {}).label || "")));
	const cols = lines.length > 10 ? 2 : 1;
	const perCol = Math.ceil(lines.length / cols);
	const R = f * 0.62, pitch = R * 2.3;
	const measure = document.createElement("canvas").getContext("2d");
	measure.font = "400 " + f.toFixed(1) + "px " + FONT;
	let colW = f * 9;
	for (const line of lines) {
		const n = Math.min(4, line.marks.length);
		colW = Math.max(colW, n * pitch + f * 0.5 + measure.measureText(line.name).width + f * 1.6);
	}
	const padX = f * 1.1, rowH = f * 1.75;
	const marks = [
		{ kind: "local", text: "Local stop" },
		{ kind: "all", text: "All trains stop · transfer" },
		{ kind: "bar", text: "Transfer between platforms" },
		{ kind: "access", text: "Step-free station" },
	];
	if (state.glyphs.some((gl) => gl.bg)) marks.push({ kind: "bgstop", text: state.ribbons.some((rb) => rb.bus) ? "Light rail / bus / ferry stop" : "Light rail / ferry stop" });
	if (state.ribbons.some((rb) => rb.mode === "boat")) marks.push({ kind: "boat", text: "Ferry" });
	if (state.ribbons.some((rb) => rb.bus)) marks.push({ kind: "bus", text: "Bus" });
	// the title above the box must fit over it too (a short key would let it run off the sheet)
	const brand = (($("brandSub") && $("brandSub").textContent) || "Transit").trim().toUpperCase();
	measure.font = "700 " + (f * 2.5).toFixed(1) + "px " + FONT;
	const titleW = measure.measureText(brand).width;
	const KW = Math.max(cols * colW + padX * 2, f * 17 + padX * 2, titleW + f * 0.5);
	const headH = f * 2.3, titleH = f * 3.4;
	const KH = headH + f * 0.9 + perCol * rowH + f * 1.2 + Math.ceil(marks.length / 2) * rowH + f * 2.6;
	const m = f * 2.2;
	// corner with nothing under it
	const spots = [[W - KW - m, m + titleH], [m, m + titleH], [W - KW - m, H - KH - m], [m, H - KH - m]];
	let at = null;
	if (busy) {
		for (const [x, y] of spots) {
			const box = [x - f, y - titleH - f, x + KW + f, y + KH + f];
			const hit = (p) => box[0] < p[2] && box[2] > p[0] && box[1] < p[3] && box[3] > p[1];
			if (!busy.placed.some(hit) && !busy.dots.some(hit) && !busy.lineHits(box)) { at = [x, y]; break; }
		}
	}
	const layer = doc.layer(["Key"]);
	if (!at) {
		at = [W + m * 0.5, m + titleH];
		doc.width = W + KW + m * 1.5;
		D.rect(doc.layer(["Background"]), "Key ground", W, 0, doc.width - W, H, { fill: palette.paper, fillSwatch: doc.swatchFor(palette.paper) });
	}
	const [x, y] = at;
	D.text(layer, "Title", x, y - f * 0.9, brand, { size: f * 2.5, weight: 700, fill: palette.ink });
	const box = D.group(layer, "Legend");
	D.rect(box, "Legend box", x, y, KW, KH, { fill: "#ffffff", stroke: "#111111", width: Math.max(1.5, f * 0.16) });
	D.rect(box, "Legend header", x, y, KW, headH, { fill: "#111111" });
	D.text(box, "Legend heading", x + padX, y + headH * 0.7, "Legend", { size: f * 1.45, weight: 700, fill: "#ffffff" });
	let top = y + headH + f * 0.9;
	const linesGroup = D.group(box, "Lines");
	lines.forEach((line, i) => {
		const cx = x + padX + Math.floor(i / perCol) * colW, cy = top + (i % perCol) * rowH + rowH * 0.5;
		const row = D.group(linesGroup, line.name || aiLineName(line.hex));
		let bx = cx + R;
		for (const { label, hex } of line.marks.slice(0, 4)) {
			const sw = doc.swatchFor(hex);
			const text = bulletText(label).slice(0, 3);
			if (bulletIsExpress(label)) {
				const d = R * 1.2;
				D.polygon(row, "", [[bx, cy - d], [bx + d, cy], [bx, cy + d], [bx - d, cy]], { fill: hex, fillSwatch: sw });
			} else D.circle(row, "", bx, cy, R, { fill: hex, fillSwatch: sw });
			const fs = R * (text.length > 2 ? 0.78 : text.length > 1 ? 1.05 : 1.3);
			D.text(row, "", bx, cy + fs * 0.36, text, { size: fs, weight: 700, align: "center", fill: bulletInk(label, hex) });
			bx += pitch;
		}
		D.text(row, "", bx - R + f * 0.5, cy + f * 0.36, line.name, { size: f, weight: 400, fill: line.bg ? "#555555" : "#111111" });
	});
	top += perCol * rowH + f * 0.5;
	D.polyline(box, "Rule", [[x + padX, top], [x + KW - padX, top]], { stroke: "#111111", width: Math.max(0.75, f * 0.07) });
	top += f * 0.7;
	const marksGroup = D.group(box, "Station marks");
	const halfW = (KW - padX * 2) / 2;
	marks.forEach((mk, i) => {
		const cx = x + padX + (i % 2) * halfW, cy = top + Math.floor(i / 2) * rowH + rowH * 0.5;
		const row = D.group(marksGroup, mk.text);
		const mx = cx + f * 1.1, r = f * 0.42;
		if (mk.kind === "local") D.circle(row, "", mx, cy, r * 0.85, { fill: palette.localFill || "#111111" });
		else if (mk.kind === "all") D.circle(row, "", mx, cy, r, { fill: "#ffffff", stroke: "#111111", width: f * 0.16 });
		else if (mk.kind === "bar") {
			D.polyline(row, "", [[mx - f * 0.6, cy], [mx + f * 0.6, cy]], { stroke: "#111111", width: f * 0.34, cap: "round" });
			D.circle(row, "", mx - f * 0.6, cy, r * 0.8, { fill: "#ffffff", stroke: "#111111", width: f * 0.14 });
			D.circle(row, "", mx + f * 0.6, cy, r * 0.8, { fill: "#ffffff", stroke: "#111111", width: f * 0.14 });
		} else if (mk.kind === "access") D.rect(row, "", mx - r, cy - r, r * 2, r * 2, { fill: ACCESS_BLUE }, r * 0.4);
		else if (mk.kind === "bgstop") D.rect(row, "", mx - r * 0.45, cy - r * 0.45, r * 0.9, r * 0.9, { fill: PALETTE.ink2 });
		else if (mk.kind === "bus") D.polyline(row, "", [[mx - f, cy], [mx + f, cy]], { stroke: "#555555", width: f * 0.24, cap: "round", dash: [0.1, f * 0.36] });
		else D.polyline(row, "", [[mx - f, cy], [mx + f, cy]], { stroke: "#555555", width: f * 0.2, cap: "round", dash: [f * 0.32, f * 0.3] });
		D.text(row, "", cx + f * 2.5, cy + f * 0.33, mk.text, { size: f * 0.9, weight: 400, fill: "#111111" });
	});
	D.text(box, "Note", x + padX, y + KH - f * 0.8, "Geography is simplified to show service clearly.", { size: f * 0.68, weight: 400, fill: "#555555" });
}

let aiBusy = false;
async function saveAiFile(format) {
	if (aiBusy) return;
	const note = $("aiNote");
	const say = (t) => { if (note) note.textContent = t; };
	aiBusy = true;
	say("Drawing the whole network…");
	try {
		const lookKey = state.prefs.aiLook || "screen";
		const doc = await buildAiDocument(lookKey);
		if (!doc) { say("Nothing to save yet — the network has not loaded."); return; }
		const stem = "system-map-" + (lookKey === "screen" ? state.prefs.theme === "dark" ? "dark" : "light" : lookKey);
		const AX = window.AiExport;
		const bytes = format === "svg"
			? AX.download(stem + ".svg", doc.toSVG(), "image/svg+xml")
			: AX.download(stem + ".ai", doc.toAI(), "application/postscript");
		const inches = (v) => (v / 72).toFixed(1);
		say("Saved " + stem + (format === "svg" ? ".svg" : ".ai") + " — " + inches(doc.width) + " × " + inches(doc.height) + " in, "
			+ (bytes / 1048576).toFixed(1) + " MB. " + (format === "svg" ? "" : "Illustrator asks to update the text once: choose Update."));
	} catch (e) {
		say("Could not save: " + (e && e.message ? e.message : e));
		if (typeof console !== "undefined") console.error(e);
	} finally {
		aiBusy = false;
	}
}

function initAiUi() {
	const wrap = $("aiLooks");
	if (!wrap || typeof window === "undefined" || !window.AiExport) return;
	const paint = () => {
		for (const el of wrap.querySelectorAll("[data-look]")) {
			el.classList.toggle("on", el.getAttribute("data-look") === (state.prefs.aiLook || "screen"));
		}
	};
	for (const el of wrap.querySelectorAll("[data-look]")) {
		el.onclick = () => { state.prefs.aiLook = el.getAttribute("data-look"); savePrefs(); paint(); };
	}
	paint();
	const ai = $("saveAi"), svg = $("saveAiSvg");
	if (ai) ai.onclick = () => saveAiFile("ai");
	if (svg) svg.onclick = () => saveAiFile("svg");
}

/* ============================================================================
 * 7. static layer
 * ========================================================================== */

/**
 * Screen rects of chips/pins drawn this pass — the label declutterer seeds its
 * placed-list from these so text never lands on a walk chip, bundle chip or the
 * origin/destination markers. Reset per static render.
 */
let labelObstacles = [];

function drawStatic(dpr) {
	const g = staticCanvas.getContext("2d");
	g.setTransform(dpr, 0, 0, dpr, 0, 0);
	const W = canvas.clientWidth, H = canvas.clientHeight;
	labelObstacles = [];
	state.chipHits = [];

	// 1. land
	g.fillStyle = PALETTE.paper;
	g.fillRect(0, 0, W, H);

	// world-space viewport + 25 % margin (the pan fast path blits this cache offset)
	const v = state.view;
	const mx = W / v.scale * 0.25 + 8, mz = H / v.scale * 0.25 + 8;
	const vp = {
		l: v.x - W / 2 / v.scale - mx, r: v.x + W / 2 / v.scale + mx,
		t: v.z - H / 2 / v.scale - mz, b: v.z + H / 2 / v.scale + mz,
	};

	// 2. basemap, UNDER everything else, over the paper fill (which stays visible
	//    wherever the scan has no tile). Satellite = the colour tiles; schematic = the
	//    same scan's class mask styled as water / woodland / snow. With satellite
	//    SELECTED but nothing scanned the styled mask is drawn instead — a blank page
	//    would be strictly less map than the rider had a moment ago.
	// a schematic layout moves the stations; the world rasters cannot follow, so plain paper
	if (state.schem) { /* no basemap */ }
	else if (satEnabled() && satHasTiles()) drawSatellite(g, vp);
	else if (!state.prefs.hideTerrain) drawMaskMap(g, vp);

	// district names sit on the land, under everything that moves or can be clicked
	state.placeHits = [];
	state.exitHits = [];
	if (!state.prefs.hidePlaces) drawDistricts(g, vp, state.selection);
	if (!state.prefs.hideStreets) { drawStreets(g, vp, state.selection ? 0.5 : 1); drawAreaNames(g, vp, state.selection); }

	const sel = state.selection;
	const journeyKeys = sel ? sel.ribbonKeys : null;

	// 3. route ribbons (journey members are skipped here and drawn in the overlay)
	drawRibbons(g, vp, journeyKeys, sel ? PALETTE.dim : 1);

	// no mapdata at all: fall back to raw rails so the page still shows the network
	if (!state.ribbons.length) {
		g.globalAlpha = sel ? PALETTE.dim : 1;
		g.strokeStyle = PALETTE.rawRail;
		g.lineWidth = 2;
		g.lineCap = "round";
		for (const r of state.rails.values()) {
			const bb = r.bbox;
			if (bb[2] < vp.l || bb[0] > vp.r || bb[3] < vp.t || bb[1] > vp.b) continue;
			if (g.ai) g.ai.to(["Lines", "Track"], "Track");
			strokePath(g, toScreenPath(r.pts));
		}
		g.globalAlpha = 1;
	}

	// 4. walk connectors between split-station parts, then the cross-STATION street
	//    transfers (they mean the same thing to a rider, so they look the same)
	if (!state.prefs.hideWalks) {
		drawWalks(g, vp, sel ? PALETTE.dim : 1);
		drawStreetLinks(g, vp, sel ? PALETTE.dim : 1);
	}

	// 5. station glyphs, then the wayfinding pins (exits at street level, places)
	drawGlyphs(g, vp, sel);
	if (!state.prefs.hideExits) drawExitPins(g, vp, sel);
	if (!state.prefs.hidePlaces) drawPlaces(g, vp, sel);

	// journey overlay: glow + full-strength ribbons, walks, glyphs, origin/destination
	if (sel) drawJourneyOverlay(g, vp);

	// 6. labels last so nothing paints over them; place names only where a station
	//    name has not already claimed the space
	drawLabels(g, vp, sel);
	if (!state.prefs.hidePlaces) drawPlaceLabels(g, vp, sel);
	if (!state.prefs.hideStreets && !sel) drawStreetNames(g, vp, labelObstacles, null);
}

/**
 * Aerial imagery under the network (feature 5).
 *
 * Each tile's world extent becomes a screen rect through the same worldToScreen the rest
 * of the map uses, so imagery and lines can never drift apart. Smoothing is OFF — at high
 * zoom a Minecraft top-down scan should read as crisp blocks, not as mush — and the whole
 * layer is drawn at PALETTE.satAlpha over the paper fill, which is what keeps white type
 * and saturated ribbons readable on top (0.85 on paper, 0.6 on the near-black ground).
 */
function drawSatellite(g, vp) {
	const meta = state.satmeta;
	if (!meta || !meta.tiles.length) return;
	const span = satTileSpan(meta);
	g.save();
	g.imageSmoothingEnabled = false;
	g.globalAlpha = satAlpha();          // theme alpha x the rider's brightness slider
	for (const t of meta.tiles) {
		const tx = t[0], tz = t[1];
		const [x0, z0] = satWorldOf(meta, tx, tz, 0, 0);
		const x1 = x0 + span, z1 = z0 + span;
		if (x1 < vp.l || x0 > vp.r || z1 < vp.t || z0 > vp.b) continue;      // viewport cull
		const img = satTileImage(tx, tz);
		if (!img) continue;
		const a = worldToScreen(x0, z0), b = worldToScreen(x1, z1);
		// round outward by a hair so neighbouring tiles never show a sub-pixel seam
		const px = Math.floor(a[0]), py = Math.floor(a[1]);
		g.drawImage(img, px, py, Math.ceil(b[0]) - px, Math.ceil(b[1]) - py);
	}
	g.restore();
}

/**
 * The schematic basemap: water, woodland and snow from the scan's class mask, styled
 * in the theme's flat fills. Smoothing stays ON here (unlike the satellite) so a
 * 2-block mask reads as soft shorelines at every zoom rather than as a staircase.
 */
function drawMaskMap(g, vp) {
	const meta = state.satmeta;
	if (!meta || !meta.available || !meta.mask || !meta.tiles.length) return;
	const span = satTileSpan(meta);
	g.save();
	g.imageSmoothingEnabled = true;
	for (const t of meta.tiles) {
		const tx = t[0], tz = t[1];
		const [x0, z0] = satWorldOf(meta, tx, tz, 0, 0);
		const x1 = x0 + span, z1 = z0 + span;
		if (x1 < vp.l || x0 > vp.r || z1 < vp.t || z0 > vp.b) continue;
		const cv = maskTileCanvas(tx, tz);
		if (!cv) continue;
		const a = worldToScreen(x0, z0), b = worldToScreen(x1, z1);
		const px = Math.floor(a[0]), py = Math.floor(a[1]);
		g.drawImage(cv, px, py, Math.ceil(b[0]) - px, Math.ceil(b[1]) - py);
	}
	g.restore();
}

function drawRibbons(g, vp, skipKeys, alpha) {
	const w = ribbonWidth();
	const gap = Math.max(0.6, w * 0.16);
	g.lineCap = "round";
	g.lineJoin = "round";
	for (const rb of state.ribbons) {
		if (skipKeys && skipKeys.has(rb.id)) continue;
		const bb = rb.drawBbox || rb.bbox;
		if (bb[2] < vp.l || bb[0] > vp.r || bb[3] < vp.t || bb[1] > vp.b) continue;
		const line = ribbonScreenPath(rb, w + gap);
		if (line.length < 2) continue;
		g.globalAlpha = alpha * (rb.hidden ? 0.35 : 1);
		g.strokeStyle = rb.hex;
		g.lineWidth = rb.mode === "boat" ? w * 0.72 : w;
		if (rb.secondary) {
			g.lineWidth = w * (rb.mode === "boat" ? 0.42 : 0.34);
			g.globalAlpha = alpha * (rb.hidden ? 0.3 : 0.8);
		}
		// the 2026 MTA sheet: ferries and cable cars are thin grey lines in the background
		if (rb.secondary && state.schem && state.schem.mta) { g.strokeStyle = PALETTE.ink3; g.lineWidth = w * 0.3; }
		g.setLineDash(rb.bus ? [0.1, w * 0.62] : rb.mode !== "boat" ? [] : rb.secondary ? [w * 0.8, w * 0.75] : [1.5, w * 1.9]);
		if (rb.bus) g.lineWidth = w * 0.42;
		// the 2026 MTA sheet: a colour carrying several services is one strip per service
		if (rb.subLanes && state.schem && state.schem.mta && typeof window !== "undefined" && window.MtaMap) { window.MtaMap.strokeLanes(g, rb, w + gap, g.lineWidth); continue; }
		if (g.ai) g.ai.to(["Lines", aiLineName(rb.hex)], aiPartName(rb.partA) + " – " + aiPartName(rb.partB), { swatch: true });
		strokePath(g, line);
	}
	g.setLineDash([]);
	g.globalAlpha = 1;
}

/**
 * The interchange bar between a split station's dots: a white bar with the glyph's
 * black outline, joining the dots the way a printed map joins the platforms of one
 * station. No walking-distance chip — inside one station the bar IS the message.
 */
function drawWalks(g, vp, alpha) {
	if (!state.walks.length) return;
	const s = uiScale();
	g.globalAlpha = alpha;
	g.lineCap = "round";
	const inner = 7 * s, outline = 2.4 * s;
	for (const w of state.walks) {
		if (Math.max(w.ax, w.bx) < vp.l || Math.min(w.ax, w.bx) > vp.r) continue;
		if (Math.max(w.az, w.bz) < vp.t || Math.min(w.az, w.bz) > vp.b) continue;
		const a = worldToScreen(w.ax, w.az), b = worldToScreen(w.bx, w.bz);
		if (Math.hypot(a[0] - b[0], a[1] - b[1]) < 2) continue;      // the dots overlap: nothing to join
		if (g.ai) {
			const name = aiNearestName(w.ax, w.az) + " – " + aiNearestName(w.bx, w.bz);
			if (AI_EXPORT && AI_EXPORT.look.blackBars) {
				// the printed-map connector: one black bar between the dots
				g.ai.to(["Interchange bars"], name);
				g.strokeStyle = PALETTE.glyphStroke;
				g.lineWidth = inner * 0.62;
				g.beginPath(); g.moveTo(a[0], a[1]); g.lineTo(b[0], b[1]); g.stroke();
				continue;
			}
			g.ai.group(["Interchange bars"], name);
		}
		g.strokeStyle = PALETTE.glyphStroke;
		g.lineWidth = inner + outline * 2;
		g.beginPath(); g.moveTo(a[0], a[1]); g.lineTo(b[0], b[1]); g.stroke();
		g.strokeStyle = PALETTE.glyphFill;
		g.lineWidth = inner;
		g.beginPath(); g.moveTo(a[0], a[1]); g.lineTo(b[0], b[1]); g.stroke();
		if (g.ai) g.ai.end();
	}
	g.globalAlpha = 1;
}

/**
 * Cross-station street transfers (feature 2). Same dotted line + walk chip as the
 * split-station connectors — to a rider they are the same instruction — but they only
 * appear from mid-zoom up: at network scale a hundred of them would be noise, and the
 * overview is exactly where they matter least. Under a selection they dim with the rest
 * of the network; the one the journey actually walks is repainted at full strength by
 * the journey overlay.
 */
function drawStreetLinks(g, vp, alpha) {
	if (!state.streetLinks.length || state.view.scale < STREET_LINK_SCALE) return;
	const s = uiScale();
	g.globalAlpha = alpha;
	for (const w of state.streetLinks) {
		if (Math.max(w.ax, w.bx) < vp.l || Math.min(w.ax, w.bx) > vp.r) continue;
		if (Math.max(w.az, w.bz) < vp.t || Math.min(w.az, w.bz) > vp.b) continue;
		const a = worldToScreen(w.ax, w.az), b = worldToScreen(w.bx, w.bz);
		if (g.ai) g.ai.group(["Street transfers"], aiPartName(w.partA) + " – " + aiPartName(w.partB));
		g.strokeStyle = PALETTE.ink2;
		g.lineWidth = 2.4 * s;
		g.lineCap = "round";
		g.setLineDash([1.5, 7]);
		g.beginPath(); g.moveTo(a[0], a[1]); g.lineTo(b[0], b[1]); g.stroke();
		g.setLineDash([]);
		if (state.view.scale > STREET_LINK_CHIP_SCALE) {
			drawWalkChip(g, (a[0] + b[0]) / 2, (a[1] + b[1]) / 2, fmtMeters(w.dist));
		}
		if (g.ai) g.ai.end();
	}
	g.globalAlpha = 1;
}

function drawWalkChip(g, cx, cy, text) {
	const s = uiScale();
	const h = 24 * s, fs = 12.5 * s;
	g.font = "600 " + fs.toFixed(1) + "px " + FONT;
	const tw = g.measureText(text).width;
	const w = 8 * s + 14 * s + 4 * s + tw + 9 * s;
	const x = cx - w / 2, y = cy - h / 2;
	labelObstacles.push([x - 2, y - 2, x + w + 2, y + h + 2]);
	chipRect(g, x, y, w, h, h / 2);
	drawIcon(g, P_WALK, x + 8 * s + 7 * s, y + h / 2, 14 * s, PALETTE.ink2);
	g.fillStyle = PALETTE.chipInk;
	g.textAlign = "left";
	g.textBaseline = "middle";
	g.fillText(text, x + 8 * s + 14 * s + 4 * s, y + h / 2 + 0.5);
	g.textBaseline = "alphabetic";
}

/**
 * 0 = paint a glyph normally; 1 = its OUTLINE only (the shape grown by the ring, filled
 * in the ring colour); 2 = its FILL only. Glyphs of one station that touch are drawn in
 * passes 1 then 2, so they merge into one outlined shape instead of overlapping rings.
 */
let GLYPH_PASS = 0;

/** The radius a glyph will be drawn at (px), without drawing it. */
function glyphRadius(gl, s, w) {
	if (gl.mergeR) return gl.mergeR;
	if (gl.bg) return 2.6 * s * 1.3;
	const local = isLocalGlyph(gl);
	const r = (gl.main ? 6 : 5.2) * s * (gl.weight > 3 ? 1.12 : 1) * (local ? 0.78 : 1);
	if (gl.capsule && gl.colors.length >= 3) {
		const gap = Math.max(0.6, w * 0.16);
		return Math.max(r * 1.45, ((gl.spread || gl.colors.length) - 1) / 2 * (w + gap) + r * 0.75);
	}
	return gl.capsule ? r * 1.6 : r;
}

function drawGlyphs(g, vp, sel) {
	const s = uiScale();
	const w = ribbonWidth();
	const shown = [];
	for (const gl of state.glyphs) {
		if (gl.x < vp.l || gl.x > vp.r || gl.z < vp.t || gl.z > vp.b) continue;
		const inJourney = sel && sel.partIds.has(gl.partId);
		if (sel && inJourney) continue;             // drawn full-strength in the overlay
		shown.push(gl);
	}
	// touching parts of one station: outlines first, fills after
	const merged = new Set();
	const byStation = new Map();
	for (const gl of shown) {
		if (gl.bg || isLocalGlyph(gl)) continue;
		if (!byStation.has(gl.stationId)) byStation.set(gl.stationId, []);
		byStation.get(gl.stationId).push(gl);
	}
	for (const list of byStation.values()) {
		for (let i = 0; i < list.length; i++) for (let j = i + 1; j < list.length; j++) {
			const a = worldToScreen(list[i].x, list[i].z), b = worldToScreen(list[j].x, list[j].z);
			if (Math.hypot(a[0] - b[0], a[1] - b[1]) < glyphRadius(list[i], s, w) + glyphRadius(list[j], s, w) + 3 * s) {
				merged.add(list[i]); merged.add(list[j]);
			}
		}
	}
	g.globalAlpha = sel ? PALETTE.dim : 1;
	for (const pass of [1, 2]) {
		GLYPH_PASS = pass;
		for (const gl of shown) if (merged.has(gl)) drawGlyph(g, gl, s, w);
	}
	GLYPH_PASS = 0;
	// a background stop square that sits inside its own station's subway glyph is hidden
	// under it (Albany's light rail level drew a dark speck in the white circle)
	const covered = (gl) => gl.bg && shown.some((o) => !o.bg && o.stationId === gl.stationId
		&& Math.hypot(...worldToScreen(o.x, o.z).map((v, i) => v - worldToScreen(gl.x, gl.z)[i])) < glyphRadius(o, s, w) + 3 * s);
	for (const gl of shown) if (!merged.has(gl) && !covered(gl)) drawGlyph(g, gl, s, w);
	g.globalAlpha = 1;
}

function drawGlyph(g, gl, s, w) {
	// a printed sheet leaves out a station no line serves (Sprakton: a lone dot, no line)
	if (g.ai && !(gl.colors || []).length) { gl.drawR = 0; return; }
	const [sx, sy] = worldToScreen(gl.x, gl.z);
	if (g.ai) g.ai.to(["Stations"], aiGlyphName(gl));
	// EXPRESS/LOCAL (feature 1): a stop some service of its own line runs past is a
	// LOCAL stop, drawn the NYC way — a smaller solid black dot with a white ring
	// (Thomas, 2026-10-27: the old hollow ring read badly). Every other stop keeps
	// the white glyph with the dark outline.
	if (gl.bg) {
		// a background stop on a schematic sheet: a small square, as light rail is shown
		// under the subway on a Hertz map
		const q = 2.6 * s;
		gl.drawR = q * 1.3;
		g.fillStyle = PALETTE.ink2;
		g.fillRect(sx - q, sy - q, q * 2, q * 2);
		return;
	}
	if (gl.mergedInto) { gl.drawR = 0; return; }        // drawn inside its station's merged circle
	const local = isLocalGlyph(gl);
	let r = (gl.main ? 6 : 5.2) * s * (gl.weight > 3 ? 1.12 : 1) * (local ? 0.78 : 1);
	// a printed line END: the black dot as wide as the line, so the line's round cap
	// doesn't show as a coloured ring round it (Deep Canyon, Pinelawn, Tsingy)
	if (g.ai && local && gl.terminals && gl.terminals.size) r = Math.max(r, w * 0.5 + 0.4 * s);
	g.fillStyle = local ? PALETTE.localFill : PALETTE.glyphFill;
	g.strokeStyle = local ? PALETTE.localStroke : PALETTE.glyphStroke;
	g.lineWidth = (gl.main ? 3 : 2.5) * s * (local ? 0.72 : 1);
	g.lineJoin = "round";
	// stroke first, fill over its inner half: the ring stays crisp and the dot keeps its size
	const paint = () => {
		if (GLYPH_PASS === 1) { g.lineWidth *= 2; g.fillStyle = g.strokeStyle; g.stroke(); g.fill(); return; }
		if (GLYPH_PASS === 2) { g.fill(); return; }
		if (local) { g.stroke(); g.fill(); } else { g.fill(); g.stroke(); }
	};
	gl.drawR = r;
	if (gl.mergeR) {
		gl.drawR = gl.mergeR;
		g.beginPath();
		g.arc(sx, sy, gl.mergeR, 0, Math.PI * 2);
		paint();
	} else if (gl.capsule && gl.colors.length >= 3) {
		// Big interchange: a large plain circle (NYC-map style), wide enough to cover
		// the widest row of ribbons arriving here, so no line end pokes out around it.
		// A capsule stretched across 3+ slots grew enormous and diagonal instead.
		const gap = Math.max(0.6, w * 0.16);
		const hubR = Math.max(r * 1.45, ((gl.spread || gl.colors.length) - 1) / 2 * (w + gap) + r * 0.75);
		gl.drawR = hubR;
		g.beginPath();
		g.arc(sx, sy, hubR, 0, Math.PI * 2);
		paint();
	} else if (gl.capsule) {
		// elongate along the local track direction so the capsule spans the bundle,
		// but never further than the bundle can actually be wide
		const span = Math.min(Math.max(w * (gl.colors.length - 1) * 1.35, r * 1.6), r * 2.6);
		g.save();
		g.translate(sx, sy);
		// The capsule is authored with its long axis along local +Y, and rotate(t) maps
		// +Y to the PERPENDICULAR of dir — across the bundle, covering both parallel
		// ribbons. (It used to add PI/2, which laid the capsule ALONG the line.)
		g.rotate(Math.atan2(gl.dir[1], gl.dir[0]));
		g.beginPath();
		g.roundRect(-r, -(r + span / 2), r * 2, r * 2 + span, r);
		paint();
		g.restore();
	} else {
		g.beginPath();
		g.arc(sx, sy, r, 0, Math.PI * 2);
		paint();
	}
	// NOTE: the accessibility badge is drawn by drawLabels, inline after the
	// station name — anchoring it to the dot while the label floats produced
	// misaligned orphan badges (play-test feedback).
}

/**
 * The NYC rule for the black dot: a LOCAL stop is one an express service of its line
 * runs past, or any stop on a line that has no express at all. Express stops,
 * interchanges (2+ lines, a split station, a street transfer) stay white.
 */
function isLocalGlyph(gl) {
	if (gl.localDot !== undefined) return gl.localDot;
	let local;
	if (gl.capsule || (gl.colors || []).length !== 1) local = false;
	else if (gl.fullService === false) local = true;
	else {
		const st = state.stations.get(gl.stationId);
		const split = !!(st && st.parts && st.parts.length > 1);
		const street = state.streetLinks.some((w) => w.partA === gl.partId || w.partB === gl.partId);
		// the hand-drawn sheet: a stop where only one service calls is the black local
		// dot (the branch stops of the C/E, say); interchanges stay white
		const one = !!(AI_EXPORT && AI_EXPORT.look.lineBullets && (gl.services || []).length < 2);
		local = !split && !street && (one || !(state.expressLines && state.expressLines.has(gl.colors[0])));
	}
	gl.localDot = local;
	return local;
}

/**
 * One service bullet: a disc in the line colour with the service letter/number in
 * white, or — for an express service written "4*" — the NYC diamond.
 */
function drawBullet(g, x, y, R, hex, label) {
	const express = bulletIsExpress(label);
	const text = bulletText(label).slice(0, 3);
	if (g.ai) g.ai.group(["Route bullets"], "Bullet " + text + (aiBulletOwner ? " – " + aiBulletOwner : ""), { swatch: true });
	g.fillStyle = hex;
	g.beginPath();
	if (express) {
		const d = R * 1.25;
		g.moveTo(x, y - d); g.lineTo(x + d, y); g.lineTo(x, y + d); g.lineTo(x - d, y);
		g.closePath();
	} else if (bulletIsSquare(label)) {
		const h = R * 0.92;
		g.rect(x - h, y - h, h * 2, h * 2);
	} else if (bulletIsHex(label)) {
		const r = R * 1.1, half = r * 0.5, h = r * 0.866;
		g.moveTo(x - r, y); g.lineTo(x - half, y - h); g.lineTo(x + half, y - h);
		g.lineTo(x + r, y); g.lineTo(x + half, y + h); g.lineTo(x - half, y + h);
		g.closePath();
	} else {
		g.arc(x, y, R, 0, Math.PI * 2);
	}
	g.fill();
	g.fillStyle = bulletInk(label, hex);
	g.font = "700 " + (R * (text.length > 2 ? 0.78 : text.length > 1 ? 1.05 : 1.3)).toFixed(1) + "px " + FONT;
	g.textAlign = "center";
	g.textBaseline = "middle";
	g.fillText(text, x, y + R * 0.05);
	g.textBaseline = "alphabetic";
	g.textAlign = "left";
	if (g.ai) g.ai.end();
}

/**
 * The bullets that follow one station's name: every service of every line calling
 * there, in colour order. At overview zoom only interchanges and line ends carry
 * them (the MTA convention — a plain local stop's colour is the line it sits on);
 * zoomed in, every stop lists its services. A line that ENDS here gets a bigger
 * bullet, the terminal marker.
 */
function labelBullets(gl) {
	if (state.prefs.hideBullets || !gl.colors || !gl.colors.length) return [];
	const zoomed = state.view.scale >= BULLET_ZOOM;
	const interchange = gl.colors.length >= 2;
	const colorInt = (hex) => { const l = state.lines.get(hex); return l ? l.colorInt : 0; };
	const out = [];
	for (const hex of gl.colors.slice().sort((a, b) => colorInt(a) - colorInt(b) || (a < b ? -1 : 1))) {
		const terminal = !!(gl.terminals && gl.terminals.has(hex));
		if (!zoomed && !interchange && !terminal) continue;
		for (const label of lineLabels(hex)) out.push({ hex, label, terminal });
	}
	return out.slice(0, MAX_LABEL_BULLETS);
}

/* ---- labels: greedy decluttering with per-label alignment candidates ---- */

const FONT = '"Helvetica Neue", Helvetica, Arial, sans-serif';

/**
 * While a journey is selected ONLY its own stations keep their name (and sub-label);
 * every other station stays as a dim dot. Thomas's play-test: a highlighted journey
 * across a busy network was unreadable under the full label set.
 */
function labelVisibleFor(gl, sel) {
	// "Hide station names" keeps the dots and drops the names — except for the stations
	// the rider is actually looking at: the selected journey or line, and the journey
	// being tracked, which must stay legible whatever the layer says.
	if (state.prefs.hideLabels) {
		if (sel && sel.partIds.has(gl.partId)) return true;
		const tracked = trackedPartIds();
		return !!(tracked && tracked.has(gl.partId));
	}
	return !sel || sel.partIds.has(gl.partId);
}

function drawLabels(g, vp, sel) {
	const s = uiScale();
	const placed = labelObstacles.slice(); // chips + pins claimed their space first
	// Label hit boxes are kept in WORLD units: the static layer can be blitted at a
	// slightly different view for up to 100 ms, and a world box survives that (and any
	// pan) where a screen box would drift.
	state.labelHits = [];
	// journey stations claim space first, then the busiest stations
	const order = state.glyphs.slice().sort((a, b) => {
		const ja = sel && sel.partIds.has(a.partId) ? 1 : 0;
		const jb = sel && sel.partIds.has(b.partId) ? 1 : 0;
		if (ja !== jb) return jb - ja;
		if (!!a.bg !== !!b.bg) return a.bg ? 1 : -1;     // background stops name themselves last
		if (a.main !== b.main) return a.main ? -1 : 1;
		return b.weight - a.weight;
	});

	for (const gl of order) {
		if (!labelVisibleFor(gl, sel)) continue;
		// a light rail / ferry stop: a small grey name, no bullets or badge (the Hertz way)
		const quiet = !!gl.bg;
		if (gl.x < vp.l || gl.x > vp.r || gl.z < vp.t || gl.z > vp.b) continue;
		const [sx, sy] = worldToScreen(gl.x, gl.z);
		if (sx < -80 || sy < -40 || sx > canvas.clientWidth + 80 || sy > canvas.clientHeight + 40) continue;
		const inJourney = sel && sel.partIds.has(gl.partId);
		const big = gl.main && gl.weight >= 3;
		const size = (quiet ? 11 : big ? 15 : gl.main ? 14 : 12.5) * s * labelScale();
		// a secondary dot on the same level has no words of its own: its bullets label it;
		// and below mid zoom no secondary dot spells its level — at network scale a dozen
		// "Lower level"s are noise beside the station names
		const text = gl.main ? gl.label : (state.view.scale >= 0.3 ? (gl.sub || "") : "");
		g.font = (gl.main && !quiet ? "600 " : "500 ") + size.toFixed(1) + "px " + FONT;
		const tw = text ? g.measureText(text).width : 0;
		const th = size * 1.05;
		const pad = 7 * s;
		const r = Math.max(7 * s, gl.drawR || 0);      // a hub's circle is bigger than a dot
		// Accessibility badge rides INLINE after the name (mock style) so it can
		// never detach from a decluttered label; its width counts toward collision.
		const withBadge = !quiet && gl.accessible && ACCESS_ICON.complete && ACCESS_ICON.naturalWidth > 0
			&& state.view.scale > 0.28;
		const bw = withBadge ? size * 0.92 : 0;
		// Service bullets ride inline after the name (and badge), so they can never
		// detach from a decluttered label and their width counts toward collision.
		const bullets = quiet ? [] : labelBullets(gl);
		const R = size * 0.44;
		const pitch = R * 2.2;
		const bulletW = (b) => b.terminal ? R * 2.7 : pitch;
		const bulletsW = bullets.length ? (text ? 3 * s : 0) + bullets.reduce((w, b) => w + bulletW(b), 0) : 0;
		const fullW = tw + (withBadge ? bw + 4 * s : 0) + bulletsW;
		if (!text && !bullets.length) continue;

		// Candidate anchors. Order depends on the local track direction so the text
		// starts on the side the ribbon does NOT run through: a vertical trunk gets
		// the mock's right/left placement, a horizontal or diagonal line gets
		// above/below first (a beside-label there would sit on the ribbon).
		const right = { x: sx + r + pad, y: sy + th * 0.35, align: "left" };
		const left = { x: sx - r - pad, y: sy + th * 0.35, align: "right" };
		const above = { x: sx, y: sy - r - pad, align: "center" };
		const below = { x: sx, y: sy + r + pad + th * 0.85, align: "center" };
		const horizontalTrack = Math.abs(gl.dir[0]) >= Math.abs(gl.dir[1]);
		const near = horizontalTrack ? [above, below, right, left] : [right, left, above, below];
		// Second ring: the same four sides pushed one marker-width further out, so a
		// station whose dot is covered by the destination pin or a chip (the Airport
		// case) still names itself beside the marker instead of vanishing.
		const far = 17 * s;
		const cands = near.concat(near.map((c) => ({
			x: c.x + (c.align === "left" ? far : c.align === "right" ? -far : 0),
			y: c.y + (c.align === "center" ? (c === above ? -far : far) : 0),
			align: c.align,
		})));
		let chosen = null;
		for (const c of cands) {
			const x0 = c.align === "left" ? c.x : c.align === "right" ? c.x - fullW : c.x - fullW / 2;
			const box = [x0 - 2, c.y - th, x0 + fullW + 2, c.y + th * 0.3];
			if (!placed.some((p) => box[0] < p[2] && box[2] > p[0] && box[1] < p[3] && box[3] > p[1])) {
				chosen = { c, box, x0 };
				break;
			}
		}
		if (!chosen) continue;               // no room at this zoom — drop the label
		placed.push(chosen.box);
		const wA = screenToWorld(chosen.box[0], chosen.box[1]);
		const wB = screenToWorld(chosen.box[2], chosen.box[3]);
		state.labelHits.push({
			stationId: gl.stationId, partId: gl.partId,
			box: [Math.min(wA[0], wB[0]), Math.min(wA[1], wB[1]), Math.max(wA[0], wB[0]), Math.max(wA[1], wB[1])],
		});

		g.globalAlpha = sel ? (inJourney ? 1 : PALETTE.dim) : 1;
		g.textAlign = "left";                 // chosen.x0 already encodes the alignment
		g.lineJoin = "round";
		g.miterLimit = 2;
		g.lineWidth = 4 * s;
		g.strokeStyle = PALETTE.paper;                // halo, so labels survive over ribbons
		if (text) {
			if (g.ai) g.ai.to(["Station labels"], aiGlyphName(gl));
			g.strokeText(text, chosen.x0, chosen.c.y);
			g.fillStyle = quiet ? PALETTE.ink3 : gl.main ? PALETTE.ink : PALETTE.ink2;
			g.fillText(text, chosen.x0, chosen.c.y);
		}
		if (withBadge && g.ai) {
			// the saved file gets the badge as vectors, not as a picture of the icon
			g.ai.group(["Accessibility badges"], aiGlyphName(gl));
			drawAccessBadge(g, chosen.x0 + tw + 4 * s, chosen.c.y - size * 0.36 - bw / 2, bw, gl.partial);
			g.ai.end();
		} else if (withBadge) {
			// inline after the name, centred on its cap height — never orphaned
			g.drawImage(gl.partial ? ACCESS_ICON_OUTLINE : ACCESS_ICON, chosen.x0 + tw + 4 * s,
				chosen.c.y - size * 0.36 - bw / 2, bw, bw);
		}
		if (bullets.length) {
			let bx = chosen.x0 + tw + (withBadge ? bw + 4 * s : 0) + (text ? 3 * s : 0);
			const by = chosen.c.y - size * 0.36;
			aiBulletOwner = aiGlyphName(gl);
			for (const b of bullets) {
				const w = bulletW(b);
				const cx = bx + w / 2;
				drawBullet(g, cx, by, b.terminal ? R * 1.3 : R, b.hex, b.label);
				// each bullet is a line-view target (feature 4), kept in WORLD units like
				// the label boxes so a stale blit cannot move the hit box
				const wa = screenToWorld(cx - w / 2, by - R * 1.4), wb = screenToWorld(cx + w / 2, by + R * 1.4);
				state.chipHits.push({
					hex: b.hex,
					box: [Math.min(wa[0], wb[0]), Math.min(wa[1], wb[1]), Math.max(wa[0], wb[0]), Math.max(wa[1], wb[1])],
				});
				bx += w;
			}
			aiBulletOwner = "";
			g.font = (gl.main ? "600 " : "500 ") + size.toFixed(1) + "px " + FONT;
		}

		// secondary parts of a split station also name themselves faintly
		if (gl.main && gl.sub) {
			const s2 = size * 0.82;
			g.font = "500 " + s2.toFixed(1) + "px " + FONT;
			g.lineWidth = 3.5 * s;
			if (g.ai) g.ai.to(["Station labels"], aiGlyphName(gl) + " – level");
			g.strokeText(gl.sub, chosen.x0, chosen.c.y + s2 * 1.25);
			g.fillStyle = PALETTE.ink2;
			g.fillText(gl.sub, chosen.x0, chosen.c.y + s2 * 1.25);
		}
		g.globalAlpha = 1;
	}
	g.textAlign = "left";
	labelObstacles = placed;   // place names (drawn next) must not cover a station name
}

/* ---- wayfinding layer: districts, exit pins, places (feature 11) ---- */

/**
 * `exits` (mapdata) -> the pinned positions, flattened: one entry per Exit Marker,
 * `{name:"Exit A1", short:"A1", destinations, xz, y}`. The planner walks riders through
 * these and the map draws them as small green badges.
 */
function exitPointsOf(exits, layout) {
	const out = [];
	for (const e of exits || []) {
		if (!e || !Array.isArray(e.pins)) continue;
		const short = firstLang(String(e.name == null ? "" : e.name)).trim();
		if (!short) continue;
		const name = /exit/i.test(short) ? short : "Exit " + short;
		const destinations = (e.destinations || []).map((d) => firstLang(String(d == null ? "" : d)).trim()).filter(Boolean);
		for (const p of e.pins) {
			if (!Array.isArray(p) || p.length < 3 || !p.every(Number.isFinite)) continue;
			const point = { name, short: short.replace(/^exit\s*/i, ""), destinations, xz: [p[0], p[2]], y: p[1], anchor: null,
				access: null, lift: false };
			// the layout anchor for THIS marker: same exit name, same spot
			if (layout) {
				let best = null, bestD = 3;
				for (const a of layout.anchors.values()) {
					if (a.kind !== "exit" || a.name !== short) continue;
					const d = Math.hypot(a.pos[0] - p[0], a.pos[2] - p[2]);
					if (d < bestD) { bestD = d; best = a; }
				}
				if (best) { point.anchor = best.id; point.access = best.stepFree; point.lift = best.lift; }
			}
			out.push(point);
		}
	}
	if (!out.length && layout) {
		// no Exit Marker at all: the street openings the scan found stand in for exits —
		// or, with none of those either (a station inside a building), its fare control
		for (const kind of ["opening", "fare"]) {
			for (const a of layout.anchors.values()) {
				if (a.kind !== kind || (kind === "fare" && !a.entrance)) continue;
				out.push({ name: kind === "fare" ? "Fare control" : "Street entrance", short: "", destinations: [],
					xz: [a.pos[0], a.pos[2]], y: a.pos[1], anchor: a.id, opening: true, fare: kind === "fare",
					access: a.stepFree, lift: a.lift });
			}
			if (out.length) break;
		}
	}
	return out;
}

/* ---- station layouts (feature 12): the scanned walks inside a station ---- */

/** mapdata `layout` -> {anchors: Map(id -> anchor), links: Map("from>to" -> link), scannedAt}. */
function normalizeLayout(raw) {
	if (!raw || !Array.isArray(raw.anchors) || !Array.isArray(raw.links)) return null;
	const anchors = new Map();
	for (const a of raw.anchors) {
		if (!a || !a.id || !Array.isArray(a.pos)) continue;
		// stepFree: all | some | none (what an exit / entrance reaches without steps), lift: by lift;
		// entrance: fare control standing in for the street; usedBy: the anchors walking through it
		anchors.set(String(a.id), { id: String(a.id), kind: a.kind, name: String(a.name || ""), pos: a.pos,
			stepFree: a.stepFree || null, lift: !!a.lift, entrance: !!a.entrance,
			usedBy: Array.isArray(a.usedBy) ? a.usedBy.map(String) : [] });
	}
	const links = new Map();
	for (const l of raw.links) {
		if (l && l.from && l.to) links.set(l.from + ">" + l.to, l);
	}
	return { anchors, links, scannedAt: raw.scannedAt || 0 };
}

/** A scanned leg list walked the other way: reversed, climbs become descents. */
function reverseLegs(legs) {
	return (legs || []).slice().reverse().map((g) => ({ ...g, dy: -(g.dy || 0) }));
}

/**
 * The scanned walk between two anchors of a station, in the asked direction:
 * `{meters, extraSeconds, stepFree, legs, path, alt}` (alt = the step-free alternative,
 * same shape) or null when the station was not scanned / the pair was not found.
 */
function layoutLink(st, fromId, toId) {
	const layout = st && st.layout;
	if (!layout) return null;
	const pack = (l, reverse) => l && {
		meters: +l.meters || 0, extraSeconds: +l.extraSeconds || 0, stepFree: !!l.stepFree,
		legs: reverse ? reverseLegs(l.legs) : (l.legs || []).slice(),
		path: Array.isArray(l.path) ? (reverse ? l.path.slice().reverse() : l.path.slice()) : null,
	};
	let l = layout.links.get(fromId + ">" + toId), reverse = false;
	if (!l) { l = layout.links.get(toId + ">" + fromId); reverse = !!l; }
	if (!l) return null;
	const out = pack(l, reverse);
	out.alt = l.stepFreeAlt ? pack(l.stepFreeAlt, reverse) : null;
	return out;
}

/** "stairs ↓10 · fare control · 12 m" — what a scanned walk asks of the rider. */
function stepsText(legs) {
	const parts = [];
	for (const g of legs || []) {
		const dy = Math.round(g.dy || 0);
		const arrow = dy > 0 ? " ↑" + dy + " m" : dy < 0 ? " ↓" + (-dy) + " m" : "";
		if (g.kind === "stairs") parts.push("Stairs" + arrow);
		else if (g.kind === "escalator") parts.push("Escalator" + arrow);
		else if (g.kind === "lift") parts.push("Lift" + arrow);
		else if (g.kind === "fare") parts.push("Fare control");
		else if (g.kind === "emergency") parts.push("Emergency door");
		else if ((g.meters || 0) >= 1) parts.push(fmtMeters(g.meters));
	}
	return parts.join(" · ");
}

/** Places whose icon is visible at the current zoom (districts and water are labels, never pins). */
function placeVisible(p) {
	if (PLACE_AREA_LABELS.has(p.category)) return false;
	return state.view.scale >= (PLACE_MAJOR.has(p.category) ? PLACE_MAJOR_ZOOM : PLACE_ZOOM);
}

/** A place that is one end of the planned journey stays at full strength. */
function placeInPlan(p) {
	const f = state.plan.from, t = state.plan.to;
	return !!((f && f.placeId === p.id) || (t && t.placeId === p.id));
}

function pushWorldHit(list, x0, y0, x1, y1, extra) {
	const a = screenToWorld(x0, y0), b = screenToWorld(x1, y1);
	list.push({ ...extra, box: [Math.min(a[0], b[0]), Math.min(a[1], b[1]), Math.max(a[0], b[0]), Math.max(a[1], b[1])] });
}

/** Neighbourhood names: wide, spaced, faint capitals over their radius. */
function drawDistricts(g, vp, sel) {
	const scale = state.view.scale;
	if (scale < DISTRICT_ZOOM_MIN || scale > DISTRICT_ZOOM_MAX) return;
	const s = uiScale();
	g.save();
	g.textAlign = "center";
	g.textBaseline = "middle";
	for (const p of state.places) {
		if (!PLACE_AREA_LABELS.has(p.category)) continue;
		const water = p.category === "water";
		const reach = Math.max(p.radius, 24);
		if (p.x + reach < vp.l || p.x - reach > vp.r || p.z + reach < vp.t || p.z - reach > vp.b) continue;
		const [sx, sy] = worldToScreen(...schemPt(p.x, p.z));
		// the PDF's lettering: condensed blue capitals for a district, white serif italics on water
		const size = water ? clamp(reach * scale * 0.2, 12 * s, 30 * s) : clamp(reach * scale * 0.14, 10 * s, 18 * s);
		const type = water ? "water" : "area";
		const text = setPlaceFont(g, type, +size.toFixed(1), p.name);
		g.globalAlpha = sel && !placeInPlan(p) ? 0.25 : water ? 1 : 0.85;
		if (g.ai) g.ai.to(["Districts"], p.name);
		if (!water) {
			g.lineWidth = 3 * s;
			g.lineJoin = "round";
			g.strokeStyle = PALETTE.paper;
			g.strokeText(text, sx, sy);
		}
		g.fillStyle = placeInk(type);
		g.fillText(text, sx, sy);
		const w = g.measureText(text).width;
		g.letterSpacing = "0px";
		pushWorldHit(state.placeHits, sx - w / 2, sy - size / 2, sx + w / 2, sy + size / 2, { place: p });
	}
	g.restore();
}

/**
 * Exit Marker pins: a small green badge with the exit's letter, at street level.
 * `onlyUsed` redraws just the selected journey's exits on top of its walk lines.
 */
function drawExitPins(g, vp, sel, onlyUsed) {
	const used = sel && sel.exitsUsed ? sel.exitsUsed : null;
	if (state.view.scale < EXIT_PIN_ZOOM && !used) return;
	const s = uiScale();
	g.save();
	g.textAlign = "center";
	g.textBaseline = "middle";
	for (const st of state.stations.values()) {
		for (const e of st.exitPoints || []) {
			if (e.opening) continue;            // a scan suggestion, not a real exit
			const key = st.id + "|" + e.short + "|" + e.xz[0] + "," + e.xz[1];
			const inJourney = !!(used && used.has(key));
			if ((onlyUsed || state.view.scale < EXIT_PIN_ZOOM) && !inJourney) continue;
			if (e.xz[0] < vp.l || e.xz[0] > vp.r || e.xz[1] < vp.t || e.xz[1] > vp.b) continue;
			const [sx, sy] = worldToScreen(...schemPt(e.xz[0], e.xz[1]));
			const size = (inJourney ? 10.5 : 9) * s;
			g.font = "700 " + size.toFixed(1) + "px " + FONT;
			const w = Math.max(size * 1.6, g.measureText(e.short).width + size * 0.9);
			const h = size * 1.55;
			g.globalAlpha = sel && !inJourney ? PALETTE.dim : 1;
			if (g.ai) g.ai.group(["Exits"], (st.display || "Station") + " – " + e.name);
			g.fillStyle = PALETTE.paper;
			roundRect(g, sx - w / 2 - 1.5 * s, sy - h / 2 - 1.5 * s, w + 3 * s, h + 3 * s, 4 * s);
			g.fill();
			g.fillStyle = EXIT_GREEN;
			roundRect(g, sx - w / 2, sy - h / 2, w, h, 3 * s);
			g.fill();
			g.fillStyle = "#fff";
			g.fillText(e.short, sx, sy + 0.5);
			// step-free from this exit (scanned): the wheelchair badge beside it, outline = some platforms only
			let right = sx + w / 2;
			if (e.access === "all" || e.access === "some") {
				drawAccessBadge(g, right + 1.5 * s, sy - h / 2, h, e.access === "some");
				right += 1.5 * s + h;
			}
			if (g.ai) g.ai.end();
			pushWorldHit(state.exitHits, sx - w / 2, sy - h / 2, right, sy + h / 2, { stationId: st.id, exit: e });
		}
	}
	g.restore();
}

/** The wheelchair badge (dispatch/access_badge.svg) on the canvas; `outline` = step-free at some platforms only. */
let ACCESS_GLYPH = null;
const ACCESS_GLYPH_D = [
	"M102.482,65.992h-26.943c-11.211,0-20.332-9.116-20.332-20.322h15c0,2.935,2.393,5.322,5.332,5.322h26.943v15Z",
	"M119.543,117.349l-18.115-18.11c-5.762-5.767-13.74-9.072-21.895-9.072h-24.326v-42.334h15v27.334h9.326c12.1,0,23.945,4.907,32.5,13.467l18.115,18.11-10.605,10.605Z",
	"M71.681,128.409c-20.557,0-37.285-16.724-37.285-37.285,0-17.397,11.807-32.319,28.711-36.299l1.719,7.305c-13.506,3.174-22.93,15.098-22.93,28.994,0,16.426,13.359,29.785,29.785,29.785s29.785-13.359,29.785-29.785h7.5c0,20.562-16.729,37.285-37.285,37.285Z",
];
function drawAccessBadge(g, x, y, size, outline) {
	const u = size / 150;
	g.save();
	g.fillStyle = PALETTE.paper;
	roundRect(g, x - 1, y - 1, size + 2, size + 2, 31 * u + 1);
	g.fill();
	g.fillStyle = outline ? "#fff" : ACCESS_BLUE;
	roundRect(g, x, y, size, size, 30 * u);
	g.fill();
	if (outline) {
		g.strokeStyle = ACCESS_BLUE;
		g.lineWidth = Math.max(1, 10 * u);
		roundRect(g, x + 5 * u, y + 5 * u, size - 10 * u, size - 10 * u, 26 * u);
		g.stroke();
	}
	if (g.ai) {
		g.translate(x, y);
		g.scale(u, u);
		g.fillStyle = outline ? ACCESS_BLUE : "#fff";
		g.beginPath(); g.arc(62.71, 27.036, 10.659, 0, Math.PI * 2); g.fill();
		for (const d of ACCESS_GLYPH_D) { g.beginPath(); g.svgPath(d); g.fill(); }
	} else if (typeof Path2D === "function") {
		if (!ACCESS_GLYPH) ACCESS_GLYPH = ACCESS_GLYPH_D.map((d) => new Path2D(d));
		g.translate(x, y);
		g.scale(u, u);
		g.fillStyle = outline ? ACCESS_BLUE : "#fff";
		g.beginPath(); g.arc(62.71, 27.036, 10.659, 0, Math.PI * 2); g.fill();
		for (const path of ACCESS_GLYPH) g.fill(path);
	}
	g.restore();
}

function roundRect(g, x, y, w, h, r) {
	g.beginPath();
	g.moveTo(x + r, y);
	g.lineTo(x + w - r, y); g.quadraticCurveTo(x + w, y, x + w, y + r);
	g.lineTo(x + w, y + h - r); g.quadraticCurveTo(x + w, y + h, x + w - r, y + h);
	g.lineTo(x + r, y + h); g.quadraticCurveTo(x, y + h, x, y + h - r);
	g.lineTo(x, y + r); g.quadraticCurveTo(x, y, x + r, y);
	g.closePath();
}

/** Place icons: a category-coloured disc with a white pictogram. */
function drawPlaces(g, vp, sel) {
	const s = uiScale();
	for (const p of state.places) {
		if (!placeVisible(p) && !placeInPlan(p)) continue;
		if (p.x < vp.l || p.x > vp.r || p.z < vp.t || p.z > vp.b) continue;
		const [sx, sy] = worldToScreen(...schemPt(p.x, p.z));
		const r = (PLACE_MAJOR.has(p.category) ? 8 : 7) * s;
		g.save();
		if (g.ai) g.ai.group(["Places"], p.name);
		g.globalAlpha = sel && !placeInPlan(p) ? PALETTE.dim : 1;
		g.beginPath(); g.arc(sx, sy, r + 1.8 * s, 0, Math.PI * 2);
		g.fillStyle = PALETTE.paper; g.fill();
		g.beginPath(); g.arc(sx, sy, r, 0, Math.PI * 2);
		g.fillStyle = p.color; g.fill();
		drawPlaceGlyph(g, p.category, sx, sy, r);
		if (g.ai) g.ai.end();
		g.restore();
		pushWorldHit(state.placeHits, sx - r, sy - r, sx + r, sy + r, { place: p });
	}
}

/** The white pictogram inside a place disc, drawn in a unit box scaled to the disc. */
function drawPlaceGlyph(g, category, cx, cy, r) {
	const u = r / 10;                     // the pictograms are authored on a 20-unit disc
	g.save();
	g.translate(cx, cy);
	g.scale(u, u);
	g.fillStyle = "#fff";
	g.strokeStyle = "#fff";
	g.lineWidth = 1.6;
	g.lineCap = "round";
	g.lineJoin = "round";
	const star = (points, outer, inner) => {
		g.beginPath();
		for (let i = 0; i < points * 2; i++) {
			const a = -Math.PI / 2 + i * Math.PI / points;
			const rr = i % 2 ? inner : outer;
			if (i) g.lineTo(Math.cos(a) * rr, Math.sin(a) * rr); else g.moveTo(Math.cos(a) * rr, Math.sin(a) * rr);
		}
		g.closePath(); g.fill();
	};
	switch (category) {
		case "landmark": star(5, 6.2, 2.6); break;
		case "attraction": star(4, 6.2, 1.8); break;
		case "park":
			g.beginPath(); g.moveTo(0, -6); g.lineTo(5, 2.5); g.lineTo(-5, 2.5); g.closePath(); g.fill();
			g.fillRect(-0.9, 2.5, 1.8, 3.5);
			break;
		case "shopping":
			g.fillRect(-4.5, -1.5, 9, 7);
			g.beginPath(); g.arc(0, -1.5, 2.6, Math.PI, 0); g.stroke();
			break;
		case "food":
			g.beginPath(); g.moveTo(-2.5, -5.5); g.lineTo(-2.5, 5.5); g.stroke();
			g.beginPath(); g.moveTo(-4.2, -5.5); g.lineTo(-4.2, -2); g.moveTo(-0.8, -5.5); g.lineTo(-0.8, -2); g.stroke();
			g.beginPath(); g.moveTo(3, -5.5); g.quadraticCurveTo(5, -2, 3, 0); g.lineTo(3, 5.5); g.stroke();
			break;
		case "culture":
			g.beginPath(); g.moveTo(-6, -2.5); g.lineTo(0, -6.5); g.lineTo(6, -2.5); g.closePath(); g.fill();
			for (const x of [-4, 0, 4]) g.fillRect(x - 0.8, -1.5, 1.6, 5.5);
			g.fillRect(-6, 4.5, 12, 1.6);
			break;
		case "sports":
			g.beginPath(); g.arc(0, 0, 5.2, 0, Math.PI * 2); g.stroke();
			g.beginPath(); g.moveTo(-5, -1.5); g.quadraticCurveTo(0, 2, 5, -1.5); g.stroke();
			break;
		case "civic":
			g.beginPath(); g.moveTo(-3.5, 6); g.lineTo(-3.5, -6); g.stroke();
			g.beginPath(); g.moveTo(-3.5, -6); g.lineTo(5, -4); g.lineTo(-3.5, -1); g.closePath(); g.fill();
			break;
		default:
			g.beginPath(); g.arc(0, 0, 2.6, 0, Math.PI * 2); g.fill();
	}
	g.restore();
}

/** Place names beside their icons, only where no station name already sits. */
function drawPlaceLabels(g, vp, sel) {
	if (state.prefs.hideLabels && !sel) return;
	const s = uiScale();
	const placed = labelObstacles;
	g.save();
	g.textAlign = "left";
	g.textBaseline = "alphabetic";
	for (const p of state.places) {
		if (PLACE_AREA_LABELS.has(p.category)) continue;
		const inPlan = placeInPlan(p);
		if (sel && !inPlan) continue;
		const threshold = PLACE_MAJOR.has(p.category) ? PLACE_LABEL_ZOOM * 0.66 : PLACE_LABEL_ZOOM;
		if (!inPlan && (state.view.scale < threshold || !placeVisible(p))) continue;
		if (p.x < vp.l || p.x > vp.r || p.z < vp.t || p.z > vp.b) continue;
		const [sx, sy] = worldToScreen(...schemPt(p.x, p.z));
		// the PDF's lettering: blue serif capitals for landmarks and parks
		const type = p.category === "water" ? "park" : placeTypeOf(null, p.category);   // white water type would vanish on its halo
		const size = 10.5 * s * labelScale();
		const text = setPlaceFont(g, type, +size.toFixed(1), p.name);
		const tw = g.measureText(text).width;
		const r = 9 * s;
		const th = size * 1.05;
		let chosen = null;
		for (const x0 of [sx + r + 4 * s, sx - r - 4 * s - tw]) {
			const box = [x0 - 2, sy - th * 0.7, x0 + tw + 2, sy + th * 0.45];
			if (!placed.some((q) => box[0] < q[2] && box[2] > q[0] && box[1] < q[3] && box[3] > q[1])) {
				chosen = { x0, box };
				break;
			}
		}
		if (!chosen) continue;
		placed.push(chosen.box);
		g.lineWidth = 3.5 * s;
		g.lineJoin = "round";
		g.strokeStyle = PALETTE.paper;
		if (g.ai) g.ai.to(["Place labels"], p.name);
		g.strokeText(text, chosen.x0, sy + size * 0.35);
		g.fillStyle = placeInk(type);
		g.fillText(text, chosen.x0, sy + size * 0.35);
		pushWorldHit(state.placeHits, chosen.box[0], chosen.box[1], chosen.box[2], chosen.box[3], { place: p });
	}
	g.restore();
}

/** On an export with terrain: (x, y) on the sheet -> is it water? (null = no terrain known). */
let AI_WATER = null;

/** The export's traced water, projected onto the sheet, as a point test. */
function aiWaterTester(terrain, project) {
	const shapes = terrain && terrain.shapes && terrain.shapes.water;
	if (!shapes || !shapes.length) return null;
	const ring = (r) => {
		const pts = r.map((p) => project(p[0], p[1]));
		return { pts, bb: bboxOf(pts) };
	};
	const polys = shapes.map((sh) => ({ outer: ring(sh.outer), holes: sh.holes.map(ring) }));
	const inside = (rg, x, y) => {
		if (x < rg.bb[0] || x > rg.bb[2] || y < rg.bb[1] || y > rg.bb[3]) return false;
		let c = false;
		const p = rg.pts;
		for (let i = 0, j = p.length - 1; i < p.length; j = i++) {
			if ((p[i][1] > y) !== (p[j][1] > y) && x < (p[j][0] - p[i][0]) * (y - p[i][1]) / (p[j][1] - p[i][1]) + p[i][0]) c = !c;
		}
		return c;
	};
	return (x, y) => polys.some((pl) => inside(pl.outer, x, y) && !pl.holes.some((h) => inside(h, x, y)));
}

/**
 * Place lettering, after the Baker Metro PDF: neighbourhoods in tiny heavy CONDENSED blue
 * capitals ("UPPER ATLANTIC"), parks and landmarks in blue SERIF capitals on two lines
 * ("LUTHER COURT", "NATURAL MUSEUM"), water in white spaced serif italics ("Lake Murphy"),
 * street names small, upright and light grey ("Parsons Blvd"). `rel` is the size against a
 * station name; `track` extra letter space in ems.
 */
const PLACE_TYPE = {
	area: { face: "cond", weight: 900, caps: true, track: 0.03, rel: 0.5, ink: "areaInk" },
	city: { face: "cond", weight: 900, caps: true, track: 0.22, rel: 0.78, ink: "areaInk" },
	park: { face: "serif", weight: 400, caps: true, track: 0.01, rel: 0.56, ink: "areaInk", lines: 2 },
	water: { face: "serif", weight: 400, italic: true, caps: false, track: 0.14, rel: 1.1, ink: "waterInk" },
	street: { face: "sans", weight: 400, caps: false, track: 0.02, rel: 0.4, ink: "streetInk" },
};

/** The lettering a /place or a City Builder Tools area gets. */
function placeTypeOf(kind, category) {
	if (kind === "city") return "city";
	if (kind === "park") return "park";
	if (kind === "district" || category === "district") return "area";
	if (category === "water") return "water";
	return "park";        // landmarks, museums, civic places: the PDF's serif capitals
}

/** Sets g's font + letter spacing for a place type at `size` px; returns the text as drawn. */
function setPlaceFont(g, type, size, text) {
	const t = PLACE_TYPE[type] || PLACE_TYPE.park;
	const css = window.AiExport && window.AiExport.cssFont ? window.AiExport.cssFont(size, t.weight, t.face, t.italic)
		: (t.italic ? "italic " : "") + (t.face === "cond" ? "condensed " : "") + t.weight + " " + size + "px "
			+ (t.face === "serif" ? "Times, 'Times New Roman', serif" : FONT);
	g.font = css;
	g.letterSpacing = (t.track * size).toFixed(2) + "px";
	return t.caps ? String(text).toUpperCase() : String(text);
}

function placeInk(type) {
	const t = PLACE_TYPE[type] || PLACE_TYPE.park;
	return PALETTE[t.ink] || (t.ink === "waterInk" ? "#ffffff" : t.ink === "streetInk" ? "#9b978c" : "#2f62b4");
}

/** A serif name on two lines when it is long (the PDF breaks "PARADE / GROUNDS"). */
function placeLines(type, text) {
	const t = PLACE_TYPE[type] || PLACE_TYPE.park;
	if (t.lines !== 2 || text.length < 10 || !text.includes(" ")) return [text];
	let cut = -1;
	for (let i = 0; i < text.length; i++) if (text[i] === " " && (cut < 0 || Math.abs(i - text.length / 2) < Math.abs(cut - text.length / 2))) cut = i;
	return [text.slice(0, cut), text.slice(cut + 1)];
}

/**
 * Places one place name on an export sheet near (sx, sy), off the lines, labels and dots;
 * false when there is no room (then it is left off — the hand map leaves names off too).
 */
function aiPlaceText(g, busy, W, H, sx, sy, name, type, size, layer) {
	const hit = (a, b) => a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1];
	const text = setPlaceFont(g, type, size, name);
	const lines = placeLines(type, text);
	const tw = Math.max(...lines.map((t) => g.measureText(t).width));
	const lh = size * (PLACE_TYPE[type] && PLACE_TYPE[type].face === "serif" ? 0.98 : 1.04), th = lh * lines.length;
	let best = null;
	// a water name must lie wholly on its water (the PDF never lets "Lake Murphy" touch the
	// shore): it may slide further, in a ring of spots around the place, to find open water
	const water = type === "water" && AI_WATER;
	const spots = [[0, 0], [0, -1.2], [0, 1.2], [1, 0], [-1, 0], [0, -2.3], [0, 2.3], [1.1, -1.2], [-1.1, 1.2]];
	if (water) for (let r = 1; r <= 4; r++) for (let k = 0; k < 12; k++) {
		const a = k / 12 * Math.PI * 2;
		spots.push([Math.cos(a) * r * 0.6, Math.sin(a) * r * 1.6]);
	}
	const wet = (box) => {
		for (const fx of [0, 0.25, 0.5, 0.75, 1]) for (const fy of [0.2, 0.5, 0.85]) {
			if (!AI_WATER(box[0] + (box[2] - box[0]) * fx, box[1] + (box[3] - box[1]) * fy)) return false;
		}
		return true;
	};
	for (const [dx, dy] of spots) {
		const cx = sx + dx * (tw / 2 + 5), cy = sy + dy * th;
		const box = [cx - tw / 2 - 2, cy - th / 2 - 1.5, cx + tw / 2 + 2, cy + th / 2 + 1.5];
		if (box[0] < 6 || box[1] < 6 || box[2] > W - 6 || box[3] > H - 6) continue;
		if (water && !wet(box)) continue;
		if (busy.placed.some((q) => hit(box, q)) || busy.dots.some((q) => hit(box, q)) || busy.lineHits(box) > 0) continue;
		best = { cx, cy, box };
		break;
	}
	if (!best) { g.letterSpacing = "0px"; return false; }
	busy.placed.push(best.box);
	if (g.ai) g.ai.to([layer], name);
	g.fillStyle = placeInk(type);
	g.textAlign = "center";
	g.textBaseline = "alphabetic";
	// cap height ≈ 0.72 em: centre the block of capitals on the box
	lines.forEach((t, i) => g.fillText(t, best.cx, best.cy - th / 2 + lh * i + size * 0.86));
	g.letterSpacing = "0px";
	return true;
}

/** /place names on the Hertz sheet, lettered like the PDF (no pins). */
function aiDrawPlaceNames(g, look, W, H, busy) {
	const s = uiScale() * (look.labelScale || 1);
	const station = 14.5 * s;
	const order = state.places.slice().sort((a, b) => (b.radius || 0) - (a.radius || 0));
	// a place named like a station or stop beside it is already on the sheet (the stop's label)
	const key = (n) => String(n || "").toLowerCase().replace(/\b(station|stop)\b/g, "").replace(/[^a-z0-9]+/g, "");
	const stationNear = (p) => {
		const k = key(p.name);
		if (!k) return false;
		for (const st of state.stations.values()) {
			if (key(st.name && st.name.split("|")[0]) !== k || !Array.isArray(st.bounds) || st.bounds.length < 6) continue;
			const b = st.bounds;
			const dx = Math.max(b[0] - p.x, 0, p.x - b[3]), dz = Math.max(b[2] - p.z, 0, p.z - b[5]);
			if (Math.hypot(dx, dz) <= Math.max(200, p.radius || 0)) return true;
		}
		return false;
	};
	g.save();
	for (const p of order) {
		if (stationNear(p)) continue;
		const [sx, sy] = worldToScreen(...schemPt(p.x, p.z));
		if (sx < 0 || sy < 0 || sx > W || sy > H) continue;
		const type = placeTypeOf(null, p.category);
		// a lake or bay is lettered by its size (the PDF's "Lake Murphy" is twice a station name)
		const rel = type === "water" ? clamp((p.radius || 60) / 120, 0.8, 2.2) : PLACE_TYPE[type].rel;
		if (type !== "water") { aiPlaceText(g, busy, W, H, sx, sy, p.name, type, station * rel, "Place names"); continue; }
		// a narrow lake or river takes a smaller name rather than none ("Erie Canal" on the PDF)
		for (let f = rel; f >= 0.55; f *= 0.8) if (aiPlaceText(g, busy, W, H, sx, sy, p.name, type, station * f, "Water names")) break;
	}
	g.restore();
}

/** Neighbourhood and city names on the live map: the PDF's lettering over their area. */
function drawAreaNames(g, vp, sel) {
	if (!state.areas.length) return;
	const scale = state.view.scale;
	const s = uiScale();
	g.save();
	g.textAlign = "center";
	g.textBaseline = "middle";
	for (const ar of state.areas) {
		const type = placeTypeOf(ar.kind);
		const city = type === "city";
		// a city names itself from afar, a neighbourhood only once you are close
		if (city ? scale > 0.6 : scale < 0.18) continue;
		if (ar.x < vp.l || ar.x > vp.r || ar.z < vp.t || ar.z > vp.b) continue;
		const [sx, sy] = worldToScreen(...schemPt(ar.x, ar.z));
		const size = city ? clamp(ar.size * scale * 0.1, 13 * s, 22 * s) : clamp(ar.size * scale * 0.09, 9 * s, 14 * s);
		const text = setPlaceFont(g, type, size, ar.name);
		const lines = placeLines(type, text);
		const lh = size * 1.02;
		g.globalAlpha = sel ? 0.25 : city ? 0.75 : 0.9;
		g.lineWidth = 3 * s;
		g.lineJoin = "round";
		g.strokeStyle = PALETTE.paper;
		g.fillStyle = placeInk(type);
		if (g.ai) g.ai.to(["Neighbourhoods"], ar.name);
		lines.forEach((t, i) => {
			const y = sy + (i - (lines.length - 1) / 2) * lh;
			g.strokeText(t, sx, y);
			g.fillText(t, sx, y);
		});
	}
	g.letterSpacing = "0px";
	g.restore();
}

/** Neighbourhood, park and city names on the Hertz sheet, lettered like the PDF. */
function aiDrawAreaNames(g, look, W, H, busy) {
	if (!state.areas.length) return;
	const s = uiScale() * (look.labelScale || 1);
	const station = 14.5 * s;
	g.save();
	for (const ar of state.areas) {
		const [sx, sy] = worldToScreen(...schemPt(ar.x, ar.z));
		if (sx < 0 || sy < 0 || sx > W || sy > H) continue;
		const type = placeTypeOf(ar.kind);
		g.globalAlpha = type === "city" ? 0.8 : 1;
		aiPlaceText(g, busy, W, H, sx, sy, ar.name, type, station * PLACE_TYPE[type].rel, "Neighbourhoods");
		g.globalAlpha = 1;
	}
	g.restore();
}

/* ---- streets + neighbourhoods (City Builder Tools roads / districts, named streets) ---- */

/** Area kinds that read as green space on a printed map. */
const PARK_TYPES = new Set(["PARK", "GREAT_PARK", "GREENBELT", "CEMETERY", "GOLF_COURSE", "FARMLAND"]);
/** Street names appear from this zoom up on the live map. */
const STREET_NAME_ZOOM = 0.9;
/** Streets themselves appear from this zoom up on the live map. */
const STREET_ZOOM = 0.12;

/**
 * mapdata.areas -> one label per NAME: the pieces of "Chinatown" (several districts)
 * become one name at their area-weighted centre, unless they lie far apart (then each
 * cluster gets its own). Unnamed areas (City Builder Tools' automatic type names) are
 * dropped. A city keeps its whole extent for its size.
 */
function buildAreaNames(list) {
	const out = [];
	const ring = (poly) => {
		let a = 0, cx = 0, cz = 0;
		for (let i = 0; i < poly.length; i++) {
			const p = poly[i], q = poly[(i + 1) % poly.length];
			const c = p[0] * q[1] - q[0] * p[1];
			a += c; cx += (p[0] + q[0]) * c; cz += (p[1] + q[1]) * c;
		}
		a /= 2;
		if (Math.abs(a) < 1e-6) {
			const n = poly.length || 1;
			return { a: 0, x: poly.reduce((s, p) => s + p[0], 0) / n, z: poly.reduce((s, p) => s + p[1], 0) / n };
		}
		return { a: Math.abs(a), x: cx / (6 * a), z: cz / (6 * a) };
	};
	for (const ar of list) {
		const name = String((ar && ar.name) || "").trim();
		if (!name || !Array.isArray(ar.polys)) continue;
		const kind = ar.kind === "city" ? "city" : PARK_TYPES.has(String(ar.type || "")) ? "park" : "district";
		for (const poly of ar.polys) {
			if (!Array.isArray(poly) || poly.length < 3) continue;
			const c = ring(poly.map((p) => [+p[0], +p[1]]));
			// same name, same kind, near: one label
			const near = out.find((o) => o.name.toLowerCase() === name.toLowerCase() && o.kind === kind
				&& Math.hypot(o.x - c.x, o.z - c.z) < 900);
			if (near) {
				const w = near.a + c.a || 1;
				near.x = (near.x * near.a + c.x * c.a) / w;
				near.z = (near.z * near.a + c.z * c.a) / w;
				near.a += c.a;
			} else out.push({ name, kind, x: c.x, z: c.z, a: c.a });
		}
	}
	for (const o of out) o.size = Math.sqrt(o.a);
	// the biggest first: they claim space before the small ones
	return out.sort((p, q) => (q.kind === "city") - (p.kind === "city") || q.a - p.a);
}

/** World width of a street's paved band (lanes + sidewalks), blocks. */
function streetWidth(st) {
	const k = st.kind;
	if (k === "alley" || k === "path") return 5;
	const lanes = Math.max(1, st.lanes || 2);
	return lanes * 3 + (k === "parkway" || k === "highway" ? 6 : 4);
}

function streetIsMajor(st) {
	return st.kind === "parkway" || st.kind === "highway" || st.kind === "avenue" || (st.lanes || 2) >= 4;
}

/**
 * Streets as a printed city map draws them: white bands on a pale casing, under the
 * lines. Live, at the world width (never thinner than a hairline); on an export, in
 * fixed sheet widths (the hand map's thin white roads).
 */
function drawStreets(g, vp, alpha, look) {
	if (!state.streets.length) return;
	const s = uiScale();
	if (!look && state.view.scale < STREET_ZOOM) return;
	const width = (st) => look
		? (st.kind === "alley" || st.kind === "path" ? 1.1 : streetIsMajor(st) ? 2.8 : 1.9) * s * (look.labelScale || 1)
		: Math.max(1.2 * s, streetWidth(st) * state.view.scale);
	const visible = state.streets.filter((st) => !(st.bbox[2] < vp.l || st.bbox[0] > vp.r || st.bbox[3] < vp.t || st.bbox[1] > vp.b));
	if (!visible.length) return;
	// fade them in over the first zoom steps on the live map
	const fade = look ? 1 : clamp((state.view.scale - STREET_ZOOM) / STREET_ZOOM, 0, 1);
	g.save();
	g.lineCap = "round";
	g.lineJoin = "round";
	g.globalAlpha = alpha * fade;
	const path = (st) => st.pts.map((p) => worldToScreen(...schemPt(p[0], p[1])));
	const paths = visible.map((st) => [st, path(st)]);
	// casing first for all, then the fills, so crossings join instead of overlapping
	// the hand map's streets are plain white on the cream ground: casing only on screen
	for (const [st, sp] of look ? [] : paths) {
		if (g.ai) g.ai.to(["Streets", "Casing"], st.name || "Street");
		g.strokeStyle = PALETTE.streetEdge || "#ddd6c8";
		g.lineWidth = width(st) + Math.max(1, 0.9 * s);
		strokePath(g, sp);
	}
	for (const major of [false, true]) {
		for (const [st, sp] of paths) {
			if (streetIsMajor(st) !== major) continue;
			if (g.ai) g.ai.to(["Streets"], st.name || "Street");
			g.strokeStyle = major ? (PALETTE.streetMajor || "#fffaf0") : (PALETTE.street || "#ffffff");
			g.lineWidth = width(st);
			strokePath(g, sp);
		}
	}
	g.restore();
}

/**
 * Street names along their streets: small grey italics on the longest straight stretch,
 * turned to read left to right; one per name per neighbourhood. `obstacles` are boxes
 * already taken (station labels, dots); `ex` = {look, W, H, lineHits} on an export.
 */
function drawStreetNames(g, vp, obstacles, ex) {
	if (!state.streets.length) return;
	if (!ex && state.view.scale < STREET_NAME_ZOOM) return;
	const s = uiScale() * (ex ? (ex.look.labelScale || 1) : 1);
	const W = ex ? ex.W : canvas.clientWidth, H = ex ? ex.H : canvas.clientHeight;
	const size = (ex ? 14.5 * PLACE_TYPE.street.rel : 10) * s;
	const placed = obstacles || [];
	const done = [];                       // [name, x, y]
	const spacing = ex ? Math.max(W, H) * 0.08 : 420 * uiScale();
	g.save();
	setPlaceFont(g, "street", +size.toFixed(1), "");
	g.textAlign = "center";
	g.textBaseline = "middle";
	const list = state.streets.filter((st) => st.name).sort((a, b) => streetIsMajor(b) - streetIsMajor(a) || b.len - a.len);
	for (const st of list) {
		if (st.bbox[2] < vp.l || st.bbox[0] > vp.r || st.bbox[3] < vp.t || st.bbox[1] > vp.b) continue;
		const sp = st.pts.map((p) => worldToScreen(...schemPt(p[0], p[1])));
		const tw = g.measureText(st.name).width;
		// straight runs of the screen path long enough for the name
		let best = null;
		const on = (p) => p[0] > 4 && p[1] > 4 && p[0] < W - 4 && p[1] < H - 4;
		for (let i = 0; i < sp.length - 1; i++) {
			if (!on(sp[i])) continue;      // only the part of the street that is on screen
			let len = 0, j = i;
			const a0 = Math.atan2(sp[i + 1][1] - sp[i][1], sp[i + 1][0] - sp[i][0]);
			while (j < sp.length - 1) {
				const a = Math.atan2(sp[j + 1][1] - sp[j][1], sp[j + 1][0] - sp[j][0]);
				let d = Math.abs(a - a0); if (d > Math.PI) d = 2 * Math.PI - d;
				if (d > 0.18 || !on(sp[j + 1])) break;
				len += Math.hypot(sp[j + 1][0] - sp[j][0], sp[j + 1][1] - sp[j][1]);
				j++;
			}
			if (len >= tw + 8 * s && (!best || len > best.len)) best = { i, j, len, a: a0 };
		}
		if (!best) continue;
		// the middle of the run
		let half = best.len / 2, k = best.i, mx = sp[k][0], my = sp[k][1];
		for (; k < best.j; k++) {
			const l = Math.hypot(sp[k + 1][0] - sp[k][0], sp[k + 1][1] - sp[k][1]);
			if (half <= l) { const f = half / (l || 1); mx = sp[k][0] + (sp[k + 1][0] - sp[k][0]) * f; my = sp[k][1] + (sp[k + 1][1] - sp[k][1]) * f; break; }
			half -= l;
		}
		if (mx < 8 || my < 8 || mx > W - 8 || my > H - 8) continue;
		if (done.some((d) => d[0] === st.name && Math.hypot(d[1] - mx, d[2] - my) < spacing)) continue;
		let ang = best.a;
		if (ang > Math.PI / 2) ang -= Math.PI; else if (ang < -Math.PI / 2) ang += Math.PI;
		// the rotated text's bounding box
		const c = Math.abs(Math.cos(ang)), sn = Math.abs(Math.sin(ang));
		const hw = (tw * c + size * sn) / 2 + 1, hh = (tw * sn + size * c) / 2 + 1;
		const box = [mx - hw, my - hh, mx + hw, my + hh];
		if (placed.some((q) => box[0] < q[2] && box[2] > q[0] && box[1] < q[3] && box[3] > q[1])) continue;
		// on a sheet a name must not sit on a transit line
		if (ex && ex.lineHits && ex.lineHits(box) > 0) continue;
		placed.push(box);
		done.push([st.name, mx, my]);
		if (g.ai) g.ai.to(["Street names"], st.name);
		g.save();
		g.translate(mx, my);
		g.rotate(ang);
		if (!ex) { g.lineWidth = 3 * s; g.strokeStyle = PALETTE.paper; g.lineJoin = "round"; g.strokeText(st.name, 0, 0); }
		g.fillStyle = placeInk("street");
		g.fillText(st.name, 0, 0);
		g.restore();
	}
	g.restore();
}



/* ---- selected-journey overlay ---- */

function drawJourneyOverlay(g, vp) {
	const sel = state.selection;
	const s = uiScale();
	const w = ribbonWidth();
	const gap = Math.max(0.6, w * 0.16);

	// soft under-glow, then the crisp ribbon on top (Transit-app treatment)
	g.lineCap = "round";
	g.lineJoin = "round";
	for (const pass of [0, 1]) {
		for (const rb of state.ribbons) {
			if (!sel.ribbonKeys.has(rb.id)) continue;
			const line = ribbonScreenPath(rb, w + gap);
			if (line.length < 2) continue;
			if (pass === 0) {
				g.save();
				g.globalAlpha = 0.3;
				g.shadowColor = rb.hex;
				g.shadowBlur = 16 * s;
				g.strokeStyle = rb.hex;
				g.lineWidth = w * 2.4;
				strokePath(g, line);
				g.restore();
			} else {
				g.globalAlpha = 1;
				g.strokeStyle = rb.hex;
				g.lineWidth = rb.mode === "boat" ? w * 0.72 : w;
				g.setLineDash(rb.mode === "boat" ? [1.5, w * 1.9] : []);
				strokePath(g, line);
				g.setLineDash([]);
			}
		}
	}

	// ride legs with no schematic segment at all (a stop pair the network never joins,
	// e.g. a route whose mapdata dropped a leg): the straight dashed fallback
	for (const fb of sel.fallbacks || []) {
		const a = worldToScreen(fb.ax, fb.az), b = worldToScreen(fb.bx, fb.bz);
		g.strokeStyle = fb.hex;
		g.lineWidth = w * 0.8;
		g.setLineDash([w * 1.4, w * 1.4]);
		g.beginPath(); g.moveTo(a[0], a[1]); g.lineTo(b[0], b[1]); g.stroke();
		g.setLineDash([]);
	}

	// journey walks (part-to-part links used by the itinerary)
	for (const wk of sel.walks) {
		const a = worldToScreen(wk.ax, wk.az), b = worldToScreen(wk.bx, wk.bz);
		g.strokeStyle = PALETTE.ink2;
		g.lineWidth = 3 * s;
		g.setLineDash([1.5, 7]);
		g.beginPath(); g.moveTo(a[0], a[1]); g.lineTo(b[0], b[1]); g.stroke();
		g.setLineDash([]);
		if (!wk.noChip) drawWalkChip(g, (a[0] + b[0]) / 2, (a[1] + b[1]) / 2, fmtMeters(wk.dist));
	}
	// the exits those walks pass, back on top of the dotted lines (feature 11)
	if (sel.exitsUsed && sel.exitsUsed.size) drawExitPins(g, vp, sel, true);

	// journey stations at full strength
	for (const gl of state.glyphs) {
		if (!sel.partIds.has(gl.partId)) continue;
		drawGlyph(g, gl, s, w);
	}

	// origin ring
	if (sel.origin) {
		const [ox, oy] = worldToScreen(sel.origin[0], sel.origin[1]);
		g.beginPath();
		g.arc(ox, oy, 13 * s, 0, Math.PI * 2);
		g.strokeStyle = PALETTE.accent;
		g.globalAlpha = 0.55;
		g.lineWidth = 2 * s;
		g.stroke();
		g.globalAlpha = 1;
	}
	// destination pin
	if (sel.dest) {
		const [dx, dy] = worldToScreen(sel.dest[0], sel.dest[1]);
		labelObstacles.push([dx - 15 * s, dy - 31 * s, dx + 15 * s, dy + 4 * s]);
		g.save();
		g.shadowColor = PALETTE.chipShadow;
		g.shadowBlur = 6; g.shadowOffsetY = 2;
		g.translate(dx, dy);
		g.scale(s, s);
		g.fillStyle = PALETTE.pin;
		g.fill(P_PIN);
		g.shadowColor = "transparent";
		g.fillStyle = "#fff";
		g.beginPath(); g.arc(0, -19.5, 5, 0, Math.PI * 2); g.fill();
		g.restore();
	}
}

/* ============================================================================
 * 8. render loop (dynamic layer: live trains, callouts, hover)
 * ========================================================================== */

function frame() {
	if (!canvas.clientWidth || !canvas.clientHeight) { requestAnimationFrame(frame); return; }
	const dpr = resize();

	// pan/zoom fast path: reuse the cached static layer with an offset/scale blit and
	// cap full redraws at ~10/s (the 25 % cull margin keeps the edges filled)
	let blitStale = false;
	if (staticDirty) {
		if (staticRenderedView && performance.now() - staticRenderedView.at < 100) {
			blitStale = true;
		} else {
			drawStatic(dpr);
			staticRenderedView = { x: state.view.x, z: state.view.z, scale: state.view.scale, at: performance.now() };
			staticDirty = false;
		}
	}
	ctx.setTransform(1, 0, 0, 1, 0, 0);
	ctx.clearRect(0, 0, canvas.width, canvas.height);
	if (blitStale && staticRenderedView) {
		const sv = staticRenderedView;
		const f = state.view.scale / sv.scale;
		const cx = canvas.width / 2, cy = canvas.height / 2;
		ctx.save();
		ctx.fillStyle = PALETTE.paper;
		ctx.fillRect(0, 0, canvas.width, canvas.height);
		ctx.translate(cx + (sv.x - state.view.x) * state.view.scale * dpr,
			cy + (sv.z - state.view.z) * state.view.scale * dpr);
		ctx.scale(f, f);
		ctx.drawImage(staticCanvas, -cx, -cy);
		ctx.restore();
	} else {
		ctx.drawImage(staticCanvas, 0, 0);
	}
	ctx.setTransform(dpr, 0, 0, dpr, 0, 0);

	followCamera();          // recentre BEFORE the pucks are drawn at this view
	trackCamera();           // …and while tracking a journey, ride the rider's own dot
	drawPlayers();           // under the trains: a puck a rider tapped must stay on top
	drawVehicles();
	positionTrainCard();     // the card rides its puck, so it moves every frame

	if (!DEMO && state.lastEventAt && now() - state.lastEventAt > 5000) setStatus("connecting");
	requestAnimationFrame(frame);
}

/** Interpolation instant: one measured stream interval behind the wall clock. */
function interpTime() {
	const delay = state.emaInterval
		? clamp(state.emaInterval * 1.25 + 120, 250, 2000)
		: state.updateMillis * 1.5;
	return now() - delay;
}

/**
 * LIVE PLAYERS (feature 3).
 *
 * "Me" is the Google-Maps blue dot: a soft accuracy halo, a white ring and a solid
 * blue core that pulses. Everybody else is a small neutral dot — this is a transit map,
 * not a player tracker — and their names only appear once the view is zoomed in enough
 * that a crowd cannot turn into a wall of text.
 *
 * Positions are interpolated between the feed's 4 Hz samples and then smoothed
 * exponentially, exactly like the train pucks, so walking reads as walking.
 */
function drawPlayers() {
	if (!state.prefs.showPlayers || !state.players.size) return;
	const s = uiScale();
	const renderTime = interpTime();
	const frameNow = now();
	const smoothing = 1 - Math.exp(-Math.min(0.1, (frameNow - (state.lastFrameAt || frameNow - 16)) / 1000) / 0.12);
	const labels = [];
	for (const [name, rec] of state.players) {
		// "Hide other players": the self dot is the rider's own position and always stays
		if (state.prefs.hideOtherPlayers && name !== state.selfPlayer) { rec.screen = null; continue; }
		const p = playerPos(rec, renderTime);
		if (!p) { rec.screen = null; continue; }
		if (!rec.disp || Math.hypot(p.x - rec.disp.x, p.z - rec.disp.z) > 48) rec.disp = { x: p.x, z: p.z };
		else {
			rec.disp.x += (p.x - rec.disp.x) * smoothing;
			rec.disp.z += (p.z - rec.disp.z) * smoothing;
		}
		const [sx, sy] = worldToScreen(...schemPt(rec.disp.x, rec.disp.z));
		rec.screen = [sx, sy];
		if (sx < -40 || sy < -40 || sx > canvas.clientWidth + 40 || sy > canvas.clientHeight + 40) continue;
		const me = name === state.selfPlayer;
		if (me) {
			const r = 7.5 * s;
			ctx.fillStyle = PALETTE.playerHalo;
			ctx.beginPath(); ctx.arc(sx, sy, r * 3.4, 0, Math.PI * 2); ctx.fill();
			ctx.globalAlpha = 0.55 + 0.45 * Math.sin(frameNow / 520);
			ctx.beginPath(); ctx.arc(sx, sy, r * 2.1, 0, Math.PI * 2); ctx.fill();
			ctx.globalAlpha = 1;
			ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2);
			ctx.fillStyle = PALETTE.player; ctx.fill();
			ctx.lineWidth = 2.6 * s; ctx.strokeStyle = "#ffffff"; ctx.stroke();
		} else {
			ctx.beginPath(); ctx.arc(sx, sy, 4.2 * s, 0, Math.PI * 2);
			ctx.fillStyle = PALETTE.playerOther; ctx.fill();
			ctx.lineWidth = 1.6 * s; ctx.strokeStyle = PALETTE.chip; ctx.stroke();
			if (state.view.scale > PLAYER_LABEL_SCALE) labels.push({ sx, sy, name });
		}
	}
	if (!labels.length) return;
	ctx.font = "600 " + (11 * s).toFixed(1) + "px " + FONT;
	ctx.textAlign = "center";
	ctx.lineJoin = "round";
	ctx.miterLimit = 2;
	ctx.lineWidth = 3.5 * s;
	for (const l of labels) {
		ctx.strokeStyle = PALETTE.paper;
		ctx.strokeText(l.name, l.sx, l.sy - 8 * s);
		ctx.fillStyle = PALETTE.ink2;
		ctx.fillText(l.name, l.sx, l.sy - 8 * s);
	}
	ctx.textAlign = "left";
}

function drawVehicles() {
	// "Hide live trains" is a rendering layer only: the planner's live departures and the
	// station panel still read state.vehicles, they just no longer appear on the map.
	if (state.prefs.hideTrains) {
		for (const rec of state.vehicles.values()) rec.screen = null;
		state.lastFrameAt = now();
		return;
	}
	const s = uiScale();
	const sel = state.selection;
	// interpolation delay from the measured stream cadence (app.js's rule)
	const renderTime = interpTime();
	const frameNow = now();
	const dtSec = state.lastFrameAt ? Math.min(0.1, (frameNow - state.lastFrameAt) / 1000) : 0.016;
	state.lastFrameAt = frameNow;
	const smoothing = 1 - Math.exp(-dtSec / 0.12);

	const callouts = [];
	for (const [id, rec] of state.vehicles) {
		if (!modeVisible(rec.mode || "train")) { rec.screen = null; continue; }
		// while a journey is selected the map shows ONLY that journey's lines running
		// (section 10a): a dimmed puck on an unrelated line still reads as traffic
		if (!vehiclePassesSelection(rec, sel)) { rec.screen = null; continue; }
		const p = vehiclePos(rec, renderTime);
		if (!p) { rec.screen = null; continue; }
		if (!rec.disp || Math.hypot(p.x - rec.disp.x, p.z - rec.disp.z) > 64) rec.disp = { x: p.x, z: p.z };
		else {
			rec.disp.x += (p.x - rec.disp.x) * smoothing;
			rec.disp.z += (p.z - rec.disp.z) * smoothing;
		}
		// interpolation runs on the REAL rails, so where the tracks spread the train
		// sits beside the schematic line: pull the puck onto its own line's nearest
		// drawn segment, but only when one is genuinely close (a depot move keeps its
		// true position rather than being yanked onto the nearest passenger line).
		const ride = snapToLine(vehicleLineHex(rec), rec.disp.x, rec.disp.z, VEHICLE_SNAP);
		rec.screen = ride ? worldToScreen(ride[0], ride[1]) : worldToScreen(...schemPt(rec.disp.x, rec.disp.z));
		const [sx, sy] = rec.screen;
		if (sx < -60 || sy < -60 || sx > canvas.clientWidth + 60 || sy > canvas.clientHeight + 60) continue;

		const color = vehicleLineHex(rec) || PALETTE.ink2;
		const followed = !!(state.follow && state.follow.vehicleId === id);
		const carded = state.trainCard === id;

		// Zoomed out, a train is a small dot in its line colour riding the line — fifty
		// routes' worth of icon pucks buried every station of the overview. The puck
		// with the mode icon comes back once the lines are far enough apart to read.
		const dots = state.view.scale < TRAIN_ICON_ZOOM;
		const r = (dots ? 4 : 11) * s;
		if (dots) {
			ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2);
			ctx.fillStyle = color; ctx.fill();
			ctx.lineWidth = 1.5 * s;
			ctx.strokeStyle = PALETTE.chip;
			ctx.stroke();
		} else {
			ctx.save();
			ctx.shadowColor = PALETTE.chipShadow;
			ctx.shadowBlur = 6; ctx.shadowOffsetY = 2;
			ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2);
			ctx.fillStyle = PALETTE.chip; ctx.fill();
			ctx.restore();
			ctx.lineWidth = 3.2 * s;
			ctx.strokeStyle = color;
			ctx.beginPath(); ctx.arc(sx, sy, r, 0, Math.PI * 2); ctx.stroke();
			drawIcon(ctx, rec.mode === "boat" ? P_BOAT : P_TRAIN, sx, sy, 14 * s, color);
		}
		// the puck the card is anchored to (or the camera is riding) wears a halo ring,
		// so a rider never loses which train they picked
		if (followed || carded) {
			ctx.lineWidth = 2 * s;
			ctx.strokeStyle = color;
			ctx.globalAlpha = followed ? 0.55 + 0.35 * Math.sin(now() / 320) : 0.5;
			ctx.beginPath(); ctx.arc(sx, sy, r + 5 * s, 0, Math.PI * 2); ctx.stroke();
		}
		ctx.globalAlpha = 1;

		// "due in N min" callout when this train is the one the journey boards
		if (sel && sel.boardPlatform && rec.data.nPlat === sel.boardPlatform) {
			const lbl = rec.route ? routeServiceLabel({
				number: rec.route.number, display: routeBase(rec.route.name), name: rec.route.name,
			}) : "";
			callouts.push({ sx, sy, color, text: (lbl || "Train") + " · due in " + etaMinutes(rec, sel.boardPlatform) + " min" });
		}
	}

	for (const c of callouts) drawCallout(ctx, c.sx + 21 * s, c.sy - 13 * s, c.text);
}

/**
 * The LINE colour of a streamed route object. The stream carries the route's raw colour,
 * which may be one of two drifted shades the map has merged into one line, so the loaded
 * route record wins whenever we have it.
 */
function lineHexOfRoute(r) {
	if (!r) return null;
	const known = r.id ? state.routes.get(r.id) : null;
	return known ? known.hex : colorHex(r.color);
}
function vehicleLineHex(rec) { return rec && rec.route ? lineHexOfRoute(rec.route) : null; }

/**
 * Nearest point of `hex`'s nearest drawn segment, or null when nothing of that colour
 * is within `maxDist` blocks.
 */
function snapToLine(hex, x, z, maxDist) {
	if (!hex) return null;
	const segs = state.segsByColor.get(hex);
	if (!segs || !segs.length) return null;
	let best = null, bestD = maxDist;
	for (const s of segs) {
		const bb = (s.octi || s.schem) ? s.rawBbox : (s.drawBbox || s.bbox);
		if (x < bb[0] - maxDist || x > bb[2] + maxDist || z < bb[1] - maxDist || z > bb[3] + maxDist) continue;
		if ((s.octi || s.schem) && s.rawDraw && s.octMap) {
			// straightened: the train is found on the line as it really runs, then carried
			// to the same progress along the drawn one
			const r = nearestOnPolylineAt([x, z], s.rawDraw);
			if (r.point && r.dist < bestD) {
				bestD = r.dist;
				const m = s.octMap.map, j = Math.min(Math.floor(r.index), m.length - 2);
				best = pointAtArc(s.drawPts, s.octMap.cum, m[j] + (m[j + 1] - m[j]) * (r.index - j));
			}
			continue;
		}
		const r = nearestOnPolyline([x, z], s.drawPts || s.pts);
		if (r.point && r.dist < bestD) { bestD = r.dist; best = r.point; }
	}
	return best;
}

/** nearestOnPolyline, plus where along the vertices it is (index + fraction). */
function nearestOnPolylineAt(p, pts) {
	let best = null, bestD = Infinity, index = 0;
	for (let i = 1; i < pts.length; i++) {
		const a = pts[i - 1], b = pts[i];
		const vx = b[0] - a[0], vz = b[1] - a[1];
		const l2 = vx * vx + vz * vz;
		const t = l2 <= 1e-12 ? 0 : clamp(((p[0] - a[0]) * vx + (p[1] - a[1]) * vz) / l2, 0, 1);
		const q = [a[0] + vx * t, a[1] + vz * t];
		const d = Math.hypot(p[0] - q[0], p[1] - q[1]);
		if (d < bestD) { bestD = d; best = q; index = i - 1 + t; }
	}
	return { point: best, dist: bestD, index };
}

/** Rough ETA: straight-line distance to the platform at the train's current speed. */
function etaMinutes(rec, platformId) {
	const pl = state.platforms.get(platformId);
	if (!pl || !rec.disp) return 1;
	const d = Math.hypot(pl.xz[0] - rec.disp.x, pl.xz[1] - rec.disp.z);
	const mps = Math.max(2, (rec.data.kmh || 0) / 3.6);
	return clamp(Math.round(d / mps / 60), 1, 30);
}

function drawCallout(g, x, y, text) {
	const s = uiScale();
	const h = 27 * s, fs = 13 * s;
	g.font = "600 " + fs.toFixed(1) + "px " + FONT;
	const tw = g.measureText(text).width;
	const w = 25 * s + tw + 12 * s;
	chipRect(g, x, y, w, h, h / 2);
	const pulse = 0.55 + 0.45 * Math.sin(now() / 320);
	g.globalAlpha = pulse;
	g.fillStyle = PALETTE.live;
	g.beginPath(); g.arc(x + 14 * s, y + h / 2, 4 * s, 0, Math.PI * 2); g.fill();
	g.globalAlpha = 1;
	g.fillStyle = PALETTE.ink;
	g.textAlign = "left";
	g.textBaseline = "middle";
	g.fillText(text, x + 25 * s, y + h / 2 + 0.5);
	g.textBaseline = "alphabetic";
}

/* ============================================================================
 * 9. live stream (SSE) + interpolation
 * ========================================================================== */

function openStream() {
	setStatus("connecting");
	const es = new EventSource(`${API}/stream?dimension=${state.dim}`);
	state.es = es;
	es.addEventListener("full", (ev) => handleFrame(JSON.parse(ev.data), true));
	es.addEventListener("delta", (ev) => handleFrame(JSON.parse(ev.data), false));
	es.onopen = () => hideBanner();
	es.onerror = () => {
		setStatus("offline");
		// A network drop is retried by the browser, but an HTTP error (503 while the
		// world is still starting or already stopping) CLOSES the EventSource for good —
		// a tab left open across a game restart then sat on OFFLINE until reloaded.
		if (es.readyState !== EventSource.CLOSED) return;
		setTimeout(() => {
			if (state.es !== es) return;   // a dimension switch already replaced it
			refetchNetwork();              // the world may have changed while we were away
			openStream();
		}, 3000);
	};
}

function handleFrame(f, isFull) {
	if (f.dimension !== undefined && f.dimension !== state.dim && !DEMO) return;
	state.lastEventAt = now();
	setStatus("live");

	if (state.lastServerTime) {
		const d = f.serverTime - state.lastServerTime;
		if (d > 0 && d < 10000) state.emaInterval = state.emaInterval ? state.emaInterval * 0.8 + d * 0.2 : d;
	}
	state.lastServerTime = f.serverTime;

	if (isFull) {
		for (const id of [...state.vehicles.keys()]) {
			if (!(f.vehicles || []).some((v) => v.id === id)) state.vehicles.delete(id);
		}
	}
	(f.removed || []).forEach((id) => state.vehicles.delete(id));

	for (const v of f.vehicles || []) {
		let rec = state.vehicles.get(v.id);
		if (!rec) rec = { samples: [], route: null, consist: null, data: {} };
		if (v.route) rec.route = v.route;
		if (v.consist) rec.consist = v.consist;
		rec.data = { ...rec.data, ...v };
		const rail = v.rail ? state.rails.get(v.rail) : null;
		rec.mode = rail ? rail.mode : rec.mode;

		// railT measures progress along the PATH segment; the rail polyline has its own
		// canonical direction. If the mirrored parameter lands closer to the reported
		// world position, this rail runs opposite to the path — flip it (app.js's fix
		// for "glides the wrong way then jumps").
		let railT = v.railT;
		if (v.rail && railT !== undefined && railT >= 0) {
			const a = railPoint(v.rail, railT), b = railPoint(v.rail, 1 - railT);
			if (a && b && Math.hypot(b[0] - v.x, b[1] - v.z) + 0.5 < Math.hypot(a[0] - v.x, a[1] - v.z)) railT = 1 - railT;
		}
		rec.samples.push({ t: f.serverTime, x: v.x, z: v.z, rail: v.rail, railT });
		if (rec.samples.length > 4) rec.samples.shift();
		state.vehicles.set(v.id, rec);
	}

	// players ride BOTH frame kinds (full and delta) as the whole current set for this
	// dimension, so an absent name means "gone", not "unchanged"
	if (Array.isArray(f.players)) applyPlayers(f.players, f.serverTime);
}

/* ---- live player GPS (feature 3) ---- */

/**
 * Which streamed name is "me"? `?player=` (and the settings "I am" row) are matched
 * CASE-INSENSITIVELY against the names the feed actually carries, and the FEED's spelling
 * is what comes back — Minecraft usernames are case-preserving but riders type them
 * however they like, and the URL is written by an in-game button we do not control.
 *
 * Pure: the harness drives it directly.
 */
function matchSelfPlayer(names, wanted) {
	const want = String(wanted == null ? "" : wanted).trim().toLowerCase();
	if (!want) return "";
	for (const n of names || []) {
		if (String(n == null ? "" : n).trim().toLowerCase() === want) return n;
	}
	return "";
}

/** Merge one frame's player list; drop anybody who has stopped arriving. */
function applyPlayers(list, serverTime) {
	const t = Number.isFinite(serverTime) ? serverTime : now();
	const seen = new Set();
	for (const p of list) {
		if (!p || !p.name) continue;
		seen.add(p.name);
		let rec = state.players.get(p.name);
		if (!rec) { rec = { name: p.name, samples: [], disp: null, y: p.y || 0, screen: null }; state.players.set(p.name, rec); }
		rec.y = Number.isFinite(p.y) ? p.y : rec.y;
		rec.lastSeen = t;
		rec.samples.push({ t, x: p.x, y: p.y, z: p.z });
		if (rec.samples.length > PLAYER_SAMPLES) rec.samples.shift();
	}
	for (const [name, rec] of state.players) {
		if (!seen.has(name) && t - (rec.lastSeen || 0) > PLAYER_STALE_MS) state.players.delete(name);
	}
	resolveSelfPlayer();
	// the settings "I am" list only needs rebuilding when the roster itself changes
	const sig = [...state.players.keys()].sort().join("");
	if (sig !== playerRosterKey) { playerRosterKey = sig; syncSelfUi(); }
}
let playerRosterKey = "";

/**
 * Re-resolve "me" against the current name set. The URL parameter WINS over the stored
 * preference and rewrites it, so opening the map from the in-game button re-points the
 * dot at whoever pressed it; the settings row is the fallback for a bare URL.
 */
function resolveSelfPlayer() {
	const names = [...state.players.keys()];
	// the URL wins at load; an explicit pick in the settings row takes it back
	const wanted = (state.selfManual ? state.prefs.selfPlayer : (PLAYER_PARAM || state.prefs.selfPlayer)) || "";
	const found = matchSelfPlayer(names, wanted);
	const changed = found !== state.selfPlayer;
	state.selfPlayer = found;
	if (found && PLAYER_PARAM && state.prefs.selfPlayer !== found) {
		state.prefs.selfPlayer = found;
		savePrefs();
	}
	if (changed) { syncSelfUi(); renderOptions(); }
	return found;
}

/** The self player's live world position, or null. */
function selfPlayerPos() {
	const rec = state.selfPlayer ? state.players.get(state.selfPlayer) : null;
	if (!rec || !rec.samples.length) return null;
	const s = rec.samples[rec.samples.length - 1];
	return { x: s.x, y: Number.isFinite(s.y) ? s.y : rec.y || 0, z: s.z };
}

/** Same two-sample interpolation the vehicles use, without the rail curve. */
function playerPos(rec, renderTime) {
	const s = rec.samples;
	if (!s.length) return null;
	if (s.length === 1) return { x: s[0].x, z: s[0].z };
	const last = s[s.length - 1], prev = s[s.length - 2];
	if (renderTime > last.t) {
		const dt = Math.min(renderTime - last.t, 600);
		const span = last.t - prev.t || 1;
		return { x: last.x + (last.x - prev.x) / span * dt, z: last.z + (last.z - prev.z) / span * dt };
	}
	let a = s[0], b = s[s.length - 1];
	for (let i = 1; i < s.length; i++) {
		a = s[i - 1]; b = s[i];
		if (s[i].t >= renderTime) break;
	}
	const span = b.t - a.t || 1;
	const f = clamp((renderTime - a.t) / span, 0, 1);
	return { x: a.x + (b.x - a.x) * f, z: a.z + (b.z - a.z) * f };
}

function railPoint(railId, t) {
	const r = state.rails.get(railId);
	if (!r || r.pts.length < 2) return null;
	const target = t * r.cum[r.cum.length - 1];
	let i = 1;
	while (i < r.cum.length - 1 && r.cum[i] < target) i++;
	const seg = r.cum[i] - r.cum[i - 1] || 1;
	const f = (target - r.cum[i - 1]) / seg;
	const a = r.pts[i - 1], b = r.pts[i];
	return [a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f];
}

function vehiclePos(rec, renderTime) {
	const s = rec.samples;
	if (!s.length) return null;
	if (s.length === 1) return { x: s[0].x, z: s[0].z };
	const last = s[s.length - 1], prev = s[s.length - 2];
	if (renderTime > last.t) {
		// past the newest sample: extrapolate briefly instead of freezing
		const dt = Math.min(renderTime - last.t, 1000);
		const span = last.t - prev.t || 1;
		return { x: last.x + (last.x - prev.x) / span * dt, z: last.z + (last.z - prev.z) / span * dt };
	}
	let a = s[0], b = s[s.length - 1];
	for (let i = 1; i < s.length; i++) {
		a = s[i - 1]; b = s[i];
		if (s[i].t >= renderTime) break;
	}
	const span = b.t - a.t || 1;
	const f = clamp((renderTime - a.t) / span, 0, 1);
	// same rail on both samples → slide along the real curve
	if (a.rail && a.rail === b.rail && a.railT !== undefined && b.railT !== undefined) {
		const p = railPoint(a.rail, a.railT + (b.railT - a.railT) * f);
		if (p) return { x: p[0], z: p[1] };
	}
	return { x: a.x + (b.x - a.x) * f, z: a.z + (b.z - a.z) * f };
}

/* ============================================================================
 * 10. interaction
 * ========================================================================== */

/**
 * The rider drove the camera themselves. Both automatic cameras let go on exactly the
 * same gestures: a followed train (section 10a) and the tracked journey's self dot
 * (10d). Neither ever comes back on its own — the rider re-arms it.
 */
function cameraTakenBack() {
	stopFollow("input");
	releaseTrackCamera();
}

function initUi() {
	// every deliberate camera control also lets go of a followed train: the rider took
	// the wheel back (follow keeps the zoom it was handed, it never drives it)
	$("zIn").onclick = () => { cameraTakenBack(); zoomAt(canvas.clientWidth / 2, canvas.clientHeight / 2, 1.4); };
	$("zOut").onclick = () => { cameraTakenBack(); zoomAt(canvas.clientWidth / 2, canvas.clientHeight / 2, 1 / 1.4); };
	// LOCATE (feature 3): with a live self player this recentres on the rider; without
	// one it stays the fit-the-network button it has always been.
	$("zHome").onclick = () => { cameraTakenBack(); locateOrFit(); };
	syncSelfUi();

	let drag = null;
	let pressTimer = 0;
	const cancelPress = () => { if (pressTimer) { clearTimeout(pressTimer); pressTimer = 0; } };
	canvas.addEventListener("pointerdown", (e) => {
		drag = { x: e.clientX, y: e.clientY, moved: false };
		canvas.setPointerCapture(e.pointerId);
		canvas.classList.add("dragging");
		// LONG-PRESS drops a pin (the touch equivalent of the right-click below)
		const rect = canvas.getBoundingClientRect();
		const sx = e.clientX - rect.left, sy = e.clientY - rect.top;
		cancelPress();
		pressTimer = setTimeout(() => {
			pressTimer = 0;
			if (drag && !drag.moved) { drag.moved = true; dropMapPoint(pointTarget(), sx, sy); }
		}, 520);
	});
	canvas.addEventListener("pointermove", (e) => {
		const rect = canvas.getBoundingClientRect();
		if (!drag) { hoverAt(e.clientX - rect.left, e.clientY - rect.top); return; }
		const dx = e.clientX - drag.x, dy = e.clientY - drag.y;
		if (Math.abs(dx) + Math.abs(dy) > 3) { drag.moved = true; cancelPress(); cameraTakenBack(); }   // 3 px click threshold
		state.view.x -= dx / state.view.scale;
		state.view.z -= dy / state.view.scale;
		drag.x = e.clientX; drag.y = e.clientY;
		$("mapTip").classList.add("hidden");
		invalidateStatic();
	});
	canvas.addEventListener("pointerup", (e) => {
		canvas.classList.remove("dragging");
		cancelPress();
		const rect = canvas.getBoundingClientRect();
		if (drag && !drag.moved) clickAt(e.clientX - rect.left, e.clientY - rect.top);
		drag = null;
	});
	// RIGHT-CLICK drops a pin straight onto the map, with no arming step
	canvas.addEventListener("contextmenu", (e) => {
		e.preventDefault();
		const rect = canvas.getBoundingClientRect();
		dropMapPoint(pointTarget(), e.clientX - rect.left, e.clientY - rect.top);
	});
	canvas.addEventListener("pointerleave", () => $("mapTip").classList.add("hidden"));
	canvas.addEventListener("wheel", (e) => {
		e.preventDefault();
		cameraTakenBack();
		const rect = canvas.getBoundingClientRect();
		zoomAt(e.clientX - rect.left, e.clientY - rect.top, Math.exp(-e.deltaY * 0.0015));
	}, { passive: false });

	document.addEventListener("keydown", (e) => {
		const tag = (e.target.tagName || "").toLowerCase();
		if (tag === "input" || tag === "select" || tag === "textarea") return;
		if (e.key === "Escape") escapePressed();
		else if (e.key.toLowerCase() === "f") { cameraTakenBack(); fitView(); }
		else if (e.key.toLowerCase() === "h") {
			// the only way to reach the show-hidden pref (deliberately not a visible
			// control — hidden routes are depot moves riders never board)
			state.prefs.showHidden = !state.prefs.showHidden;
			savePrefs();
			prepareGeometry();
		}
	});
	window.addEventListener("resize", () => invalidateStatic());
}

function zoomAt(sx, sy, factor) {
	const v = state.view;
	const mx = sx - canvas.clientWidth / 2, my = sy - canvas.clientHeight / 2;
	const wx = v.x + mx / v.scale, wz = v.z + my / v.scale;
	v.scale = clamp(v.scale * factor, 0.02, 20);
	v.x = wx - mx / v.scale;
	v.z = wz - my / v.scale;
	invalidateStatic();
}

function glyphAt(sx, sy) {
	let best = null, bestD = 16 * uiScale();
	for (const gl of state.glyphs) {
		const [x, y] = worldToScreen(gl.x, gl.z);
		const d = Math.hypot(x - sx, y - sy);
		if (d < bestD) { best = gl; bestD = d; }
	}
	return best;
}
function trainAt(sx, sy) {
	if (state.prefs.hideTrains) return null;      // hidden implies untouchable
	let best = null, bestD = (state.view.scale < TRAIN_ICON_ZOOM ? 9 : 16) * uiScale();
	for (const [id, rec] of state.vehicles) {
		if (!rec.screen) continue;
		const d = Math.hypot(rec.screen[0] - sx, rec.screen[1] - sy);
		if (d < bestD) { best = { id, rec }; bestD = d; }
	}
	return best;
}

function hoverAt(sx, sy) {
	const tip = $("mapTip");
	const t = trainAt(sx, sy);
	const gl = t ? null : glyphAt(sx, sy);
	// a line under the pointer is a click target too (feature 4)
	const ex = t || gl ? null : exitAt(sx, sy);
	const pl = t || gl || ex ? null : placeAt(sx, sy);
	const rb = t || gl || ex || pl ? null : (chipAt(sx, sy) || ribbonAt(sx, sy));
	canvas.classList.toggle("pointing", !!(t || gl || ex || pl || rb));
	if (ex || pl) {
		const st = ex ? state.stations.get(ex.stationId) : null;
		tip.innerHTML = ex
			? `<span class="swatch" style="background:${EXIT_GREEN}"></span>${esc(ex.exit.name)}${st ? ' <span style="color:#8a929c">· ' + esc(st.display) + "</span>" : ""}${
				ex.exit.destinations.length ? ' <span style="color:#8a929c">· ' + esc(ex.exit.destinations.join(", ")) + "</span>" : ""}`
			: `<span class="swatch" style="background:${pl.place.color}"></span>${esc(pl.place.name)} <span style="color:#8a929c">· ${esc(PLACE_CATEGORY_LABELS[pl.place.category] || "Place")}</span>`;
		tip.classList.remove("hidden");
		tip.style.left = (sx + 16) + "px";
		tip.style.top = (sy - 12) + "px";
		return;
	}
	if (!t && !gl) {
		if (!rb) { tip.classList.add("hidden"); return; }
		const labels = lineLabels(rb.hex);
		const line = state.lines.get(rb.hex);
		const names = [];
		for (const id of (line && line.routeIds) || []) {
			const n = routeBase((state.routes.get(id) || {}).name);
			if (n && !names.includes(n)) names.push(n);
		}
		tip.innerHTML = labels.map((l) => bulletHtml(l, rb.hex, "sm")).join("")
			+ `<span>${esc(names[0] || "Line")}</span>`;
		tip.classList.remove("hidden");
		tip.style.left = (sx + 16) + "px";
		tip.style.top = (sy - 12) + "px";
		return;
	}
	let html;
	if (t) {
		const r = t.rec.route;
		const color = (r && lineHexOfRoute(r)) || PALETTE.ink2;
		const lbl = r ? routeServiceLabel({ number: r.number, display: routeBase(r.name), name: r.name }) : "";
		const label = r ? (lbl ? lbl + " · " : "") + (routeBase(r.name) || "Train") : "Train";
		const dest = r && (r.dest || routeDest(r.name));
		html = `<span class="swatch" style="background:${color}"></span>${esc(label)}${dest ? ' <span style="color:#8a929c">to ' + esc(firstLang(dest)) + "</span>" : ""}`;
	} else {
		const st = state.stations.get(gl.stationId);
		html = `${esc(gl.label)}${gl.sub ? ' <span style="color:#8a929c">· ' + esc(gl.sub) + "</span>" : ""}`
			+ (st && st.accessible ? " " + stationBadge(st) : "");
	}
	tip.innerHTML = html;
	tip.classList.remove("hidden");
	tip.style.left = (sx + 16) + "px";
	tip.style.top = (sy - 12) + "px";
}

/**
 * A station NAME is a click target too — the glyph is 11 px of dot and the label beside
 * it is what a rider actually aims at. drawLabels records the boxes it placed in world
 * units (they survive a stale blit); this walks them back to front.
 */
function labelAt(sx, sy) {
	const [wx, wz] = screenToWorld(sx, sy);
	for (let i = state.labelHits.length - 1; i >= 0; i--) {
		const h = state.labelHits[i];
		if (wx >= h.box[0] && wx <= h.box[2] && wz >= h.box[1] && wz <= h.box[3]) return h;
	}
	return null;
}

/** A place icon, district or place name under the pointer (world boxes, feature 11). */
function placeAt(sx, sy) {
	const [wx, wz] = screenToWorld(sx, sy);
	for (let i = state.placeHits.length - 1; i >= 0; i--) {
		const h = state.placeHits[i];
		if (wx >= h.box[0] && wx <= h.box[2] && wz >= h.box[1] && wz <= h.box[3]) return h;
	}
	return null;
}

/** An Exit Marker badge under the pointer (feature 11). */
function exitAt(sx, sy) {
	const [wx, wz] = screenToWorld(sx, sy);
	for (let i = state.exitHits.length - 1; i >= 0; i--) {
		const h = state.exitHits[i];
		if (wx >= h.box[0] && wx <= h.box[2] && wz >= h.box[1] && wz <= h.box[3]) return h;
	}
	return null;
}

/** A service bullet after a station name (world boxes, recorded by drawLabels). */
function chipAt(sx, sy) {
	const [wx, wz] = screenToWorld(sx, sy);
	for (let i = state.chipHits.length - 1; i >= 0; i--) {
		const h = state.chipHits[i];
		if (wx >= h.box[0] && wx <= h.box[2] && wz >= h.box[1] && wz <= h.box[3]) return h;
	}
	return null;
}

/**
 * The drawn line under the pointer (feature 4). Tolerance is the ribbon's own stroke plus
 * however far its bundle is offset from the shared centreline, so clicking the visible
 * stroke of an offset colour finds THAT colour rather than the corridor's centre.
 */
function ribbonAt(sx, sy) {
	if (!state.ribbons.length) return null;
	const [wx, wz] = screenToWorld(sx, sy);
	const w = ribbonWidth();
	const gap = Math.max(0.6, w * 0.16);
	let best = null, bestD = Infinity;
	for (const rb of state.ribbons) {
		const spread = Math.max(0, (rb.slotMax || rb.count) - 1) / 2 * (w + gap);
		const tol = (w / 2 + spread + 4) / Math.max(1e-6, state.view.scale);
		const bb = rb.drawBbox || rb.bbox;
		if (wx < bb[0] - tol || wx > bb[2] + tol || wz < bb[1] - tol || wz > bb[3] + tol) continue;
		const d = pointPolylineDist([wx, wz], rb.drawPts || rb.pts);
		if (d <= tol && d < bestD) { bestD = d; best = rb; }
	}
	return best;
}

/**
 * CLICK PRIORITY, as one pure decision (the harness drives it directly):
 *   train -> station glyph -> station label -> exit pin -> place -> line chip -> line ribbon
 *   -> map point / clear.
 * A line is deliberately BELOW every station target: a rider aiming at a stop on a line
 * must never get the line instead.
 */
const HIT_ORDER = ["train", "glyph", "label", "exit", "place", "chip", "ribbon", "pick"];
function pickHit(hits) {
	for (const k of HIT_ORDER) if (hits && hits[k]) return k;
	return "clear";
}

/**
 * Click priority matches the hover tooltip: train, then station glyph, then station
 * label. A click on bare paper closes whatever is open and drops the journey selection.
 * Note a plain station click no longer FILLS the planner fields — the panel's
 * "Plan from here" / "Plan to here" buttons do that now (they call pickStation).
 */
function clickAt(sx, sy) {
	const hits = {
		train: trainAt(sx, sy),
		glyph: glyphAt(sx, sy) || labelAt(sx, sy),
		label: null,                                   // folded into `glyph` above
		exit: exitAt(sx, sy),
		place: placeAt(sx, sy),
		chip: chipAt(sx, sy),
		ribbon: ribbonAt(sx, sy),
		pick: state.mapPick ? { which: state.mapPick } : null,
	};
	switch (pickHit(hits)) {
		case "train": openTrainCard(hits.train.id); return;
		case "glyph": openStationPanel(hits.glyph.stationId, hits.glyph.partId); return;
		case "exit": openStationPanel(hits.exit.stationId, null); return;
		case "place":
			// armed to pick a point: the place IS the point; otherwise show what it is
			if (state.mapPick) planToPlace(state.mapPick, hits.place.place);
			else openPlacePanel(hits.place.place.id);
			return;
		case "chip": selectLine(hits.chip.hex); return;
		case "ribbon": selectLine(hits.ribbon.hex); return;
		case "pick": dropMapPoint(hits.pick.which, sx, sy); return;
		default:
			closeTrainCard();
			closeStationPanel();
			clearSelection();
	}
}

/* ---- map point picking (feature 2) ---- */

/** Arm "click the map": crosshair cursor + a hint pill saying what the click will do. */
function armMapPick(which) {
	state.mapPick = which === "to" ? "to" : "from";
	if (canvas.classList) canvas.classList.add("picking");
	const el = $("mapHint");
	if (el) {
		el.textContent = state.mapPick === "to"
			? "Click the map to set your destination — Esc to cancel"
			: "Click the map to set your start — Esc to cancel";
		if (el.classList) el.classList.remove("hidden");
	}
	return state.mapPick;
}

function disarmMapPick() {
	state.mapPick = null;
	if (canvas.classList) canvas.classList.remove("picking");
	const el = $("mapHint");
	if (el && el.classList) el.classList.add("hidden");
}

/** Which field a bare right-click / long-press fills: the armed one, else the empty one. */
function pointTarget() {
	if (state.mapPick) return state.mapPick;
	return state.plan.from ? "to" : "from";
}

/** Put an arbitrary world point into the planner. `live` = it follows the player. */
function setPlanPoint(which, x, z, y, label, live, placeId) {
	const key = which === "to" ? "to" : "from";
	state.plan[key] = {
		stationId: null, partId: null, point: [x, z],
		y: Number.isFinite(y) ? y : undefined,
		label: label || (key === "to" ? "Dropped pin (dest)" : "Dropped pin"),
		live: !!live,
		placeId: placeId || null,
	};
	disarmMapPick();
	syncFields();
	replan();
	return state.plan[key];
}

/** A place (feature 11) as a journey end: a map point that carries the place's name. */
function planToPlace(which, place) {
	if (!place) return null;
	closeStationPanel();
	return setPlanPoint(which === "to" ? "to" : "from", place.x, place.z, place.y, place.name, false, place.id);
}

function dropMapPoint(which, sx, sy) {
	const [wx, wz] = screenToWorld(sx, sy);
	return setPlanPoint(which, wx, wz, undefined, null, false);
}

/** "Plan from my location" — the live position, re-planned as the rider walks. */
function planFromMyLocation() {
	const p = selfPlayerPos();
	if (!p) return null;
	return setPlanPoint("from", p.x, p.z, p.y, "My location", true);
}

/** Clearing a field drops whatever it held (station or pin) and disarms the map. */
function clearPlanField(which) {
	const key = which === "to" ? "to" : "from";
	if (state.mapPick === key) disarmMapPick();
	if (!state.plan[key]) return;
	state.plan[key] = null;
	replan();
}

/** Esc unwinds the overlays one keystroke at a time, then the selection. */
function escapePressed() {
	let handled = false;
	// the pairing card is modal: while it is up Esc means "close it", nothing else
	if (state.nav.modal) { closeNavModal(); return; }
	// an armed map pick is the most transient thing on screen: it goes first
	if (state.mapPick) { disarmMapPick(); handled = true; }
	// the re-plan question is next: Esc means "keep what I am on"
	if (state.tracking && state.tracking.offer) { refuseTrackOffer(); return; }
	if (state.follow) { stopFollow("escape"); handled = true; }
	if (state.trainCard) { closeTrainCard(); handled = true; }
	if (state.stationPanel) { closeStationPanel(); handled = true; }
	// tracking is the last thing to give up: an open card is what the rider meant
	if (!handled && state.tracking) { stopTracking("escape"); return; }
	if (!handled) clearSelection();
}

/**
 * The locate button. With a live self player it parks the camera on the rider at the
 * current zoom; without one it falls back to fitView(), which is what the button has
 * always done. The tooltip follows, so it never promises something it cannot do.
 */
function locateOrFit() {
	const p = selfPlayerPos();
	if (!p) { fitView(); return false; }
	state.view.x = p.x;
	state.view.z = p.z;
	if (state.view.scale < 0.6) state.view.scale = 0.9;      // "where am I" wants street zoom
	invalidateStatic();
	return true;
}

/** Keep the locate tooltip, the "I am" select and the From dropdown honest. */
function syncSelfUi() {
	const btn = $("zHome");
	if (btn) btn.title = state.selfPlayer ? "Centre on " + state.selfPlayer : "Recenter";
	const sel = $("selfSel");
	if (sel) {
		const names = [...state.players.keys()].sort();
		const html = ['<option value="">Nobody</option>']
			.concat(names.map((n) => `<option value="${esc(n)}"${n === state.selfPlayer ? " selected" : ""}>${esc(n)}</option>`))
			.join("");
		if (sel.innerHTML !== html) sel.innerHTML = html;
		sel.value = state.selfPlayer || "";
	}
	const row = $("selfRow");
	if (row && row.classList) row.classList.toggle("hidden", state.players.size === 0);
}

/* ============================================================================
 * 10a. train card + follow mode
 * ==========================================================================
 * Clicking a puck opens a small floating card beside it (line bullet, destination,
 * consist length, next stop, speed) with a Follow button. Follow parks the camera on
 * the vehicle's interpolated position every frame at the rider's own zoom, and lets go
 * the moment the rider pans, zooms, presses Esc, taps the pill, selects a journey that
 * hides the line, or the vehicle stops arriving in the feed.
 */

/** The stop a vehicle is running to: `nPlat` resolved to a station, else the feed's own
 *  `route.nextStation` string, else nothing (never a guess). */
function vehicleNextStop(rec) {
	const d = (rec && rec.data) || {};
	const pl = d.nPlat ? state.platforms.get(d.nPlat) : null;
	if (pl) {
		const st = state.stations.get(pl.stationId);
		if (st) return { name: st.display, platform: pl.name || "", stationId: st.id, source: "platform" };
	}
	const named = rec && rec.route && rec.route.nextStation;
	if (named) return { name: firstLang(named), platform: "", stationId: null, source: "route" };
	return null;
}

/** Everything the card (and the follow pill) shows about one vehicle. */
function trainCardData(id) {
	const rec = state.vehicles.get(id);
	if (!rec) return null;
	const rt = rec.route || null;
	// the mapdata route carries the Line style bullet; the feed's copy does not
	const full = rt && rt.id ? state.routes.get(String(rt.id)) : null;
	const cars = rec.consist && (rec.consist.cars || rec.consist.carLengths);
	const d = rec.data || {};
	const kmh = Number.isFinite(d.kmh) ? Math.round(d.kmh) : null;
	const hex = full ? full.hex : rt ? colorHex(rt.color) : PALETTE.ink2;
	return {
		id,
		hex,
		label: full ? routeServiceLabel(full)
			: rt ? routeServiceLabel({ number: rt.number, display: routeBase(rt.name), name: rt.name }) : "",
		routeName: rt ? (routeBase(rt.name) || "Train") : "Train",
		dest: rt ? firstLang(rt.dest || routeDest(rt.name)) : "",
		cars: Array.isArray(cars) ? cars.length : 0,
		depot: rec.consist && rec.consist.depot ? firstLang(rec.consist.depot) : "",
		kmh,
		doors: !!d.doors,
		manual: !!d.manual,
		lateMin: Number.isFinite(d.devMs) ? Math.round(d.devMs / 60000) : 0,
		atStop: !!d.doors || (kmh === 0 && (d.dwellMs || 0) > 0),
		here: vehicleCurrentStop(rec),
		nextStop: vehicleNextStop(rec),
		upcoming: vehicleUpcoming(rec, full, hex),
	};
}

/** The stop a vehicle is standing at (its previous platform), when it is standing. */
function vehicleCurrentStop(rec) {
	const pl = rec && rec.data && rec.data.pPlat ? state.platforms.get(rec.data.pPlat) : null;
	const st = pl ? state.stations.get(pl.stationId) : null;
	return st ? { name: st.display, platform: pl.name || "", stationId: st.id } : null;
}

/**
 * The next few stops of a vehicle's run (up to 4): name, minutes after the NEXT stop
 * (from the route's leg durations — "+3 min"), and the other lines a rider can change
 * to there, as bullets.
 */
function vehicleUpcoming(rec, full, ownHex) {
	if (!full || !Array.isArray(full.platforms) || !full.platforms.length) return [];
	const d = (rec && rec.data) || {};
	const plats = full.platforms;
	let i = d.nPlat ? plats.indexOf(String(d.nPlat)) : -1;
	if (i < 0 && Number.isFinite(d.stop)) i = d.stop + 1;
	if (i < 0 || i >= plats.length) return [];
	const out = [];
	let secs = 0;
	for (let k = i; k < plats.length && out.length < 4; k++) {
		if (k > i) {
			const leg = full.durations && full.durations[k - 1];
			secs += Number.isFinite(leg) ? leg / 1000 : 0;
		}
		const pl = state.platforms.get(plats[k]);
		const st = pl ? state.stations.get(pl.stationId) : null;
		if (!st) continue;
		out.push({ name: st.display, after: k === i ? null
			: secs < 90 ? Math.max(10, Math.round(secs / 10) * 10) + " s" : Math.round(secs / 60) + " min",
			transfers: stationTransfers(st.id, ownHex), last: k === plats.length - 1 });
	}
	return out;
}

/** The bullets of every OTHER line calling at a station (by colour, in map order). */
function stationTransfers(stationId, ownHex) {
	const hexes = new Set();
	for (const r of visibleRoutes()) {
		if (r.hex === ownHex) continue;
		for (const pid of r.platforms || []) {
			const pl = state.platforms.get(pid);
			if (pl && pl.stationId === stationId) { hexes.add(r.hex); break; }
		}
	}
	const out = [];
	const colorInt = (h) => { const l = state.lines.get(h); return l ? l.colorInt : 0; };
	for (const h of [...hexes].sort((a, b) => colorInt(a) - colorInt(b))) {
		for (const label of lineLabels(h)) out.push({ hex: h, label });
	}
	return out.slice(0, 6);
}

/**
 * Where a floating card anchored to a point goes. Right of the point by default; it
 * flips to the left when the card would run off the right edge (and stays right when
 * neither side fits, then clamps), and its top is clamped into the viewport — so a card
 * is never clipped, whatever corner its train is in.
 */
function anchorFloatCard(sx, sy, w, h, vw, vh, gap) {
	const g = gap === undefined ? CARD_GAP : gap;
	const fitsRight = sx + g + w <= vw - 8;
	const fitsLeft = sx - g - w >= 8;
	const side = fitsRight || !fitsLeft ? "right" : "left";
	const left = clamp(side === "right" ? sx + g : sx - g - w, 8, Math.max(8, vw - w - 8));
	const top = clamp(sy - h / 2, 8, Math.max(8, vh - h - 8));
	return { left, top, side };
}

function openTrainCard(id) {
	state.trainCard = id;
	renderTrainCard();
}

function closeTrainCard() {
	if (!state.trainCard) return;
	state.trainCard = null;
	trainCardKey = "";
	const el = $("trainCard");
	if (el && el.classList) el.classList.add("hidden");
}

function trainCardHtml(d, following) {
	const bullet = d.label
		? bulletHtml(d.label, d.hex, "md")
		: `<span class="fc-swatch" style="background:${d.hex}"></span>`;
	// status: where it is now, in one line a rider reads first
	let status;
	if (d.atStop && d.here) {
		status = `<span class="fc-k">At</span> <b>${esc(d.here.name)}</b>${d.doors ? ' <span class="fc-tag">doors open</span>' : ""}`;
	} else if (d.nextStop) {
		status = `<span class="fc-k">Next</span> <b>${esc(d.nextStop.name)}</b>`;
	} else {
		status = `<span class="fc-k">${d.kmh ? "Running" : "Stopped"}</span>`;
	}
	const late = d.lateMin >= 1 ? `<span class="fc-late">${d.lateMin} min late</span>`
		: d.lateMin <= -1 ? `<span class="fc-early">${-d.lateMin} min early</span>`
		: `<span class="fc-ontime">On time</span>`;
	const strip = d.upcoming.length ? `<ol class="fc-strip" style="--lc:${d.hex}">${d.upcoming.map((u, k) => `
			<li class="${k === 0 ? "first" : ""}${u.last ? " last" : ""}">
				<span class="fc-dot"></span>
				<span class="fc-stop">${esc(u.name)}</span>
				<span class="fc-xfer">${u.transfers.map((t) => bulletHtml(t.label, t.hex, "xs")).join("")}</span>
				<span class="fc-eta">${u.after === null ? (d.atStop && d.here ? "" : "next") : "+" + u.after}</span>
			</li>`).join("")}</ol>` : "";
	const facts = [];
	if (d.cars) facts.push(`${d.cars} car${d.cars === 1 ? "" : "s"}`);
	if (d.kmh !== null && !d.atStop) facts.push(d.kmh + " km/h");
	if (d.manual) facts.push("driven by a player");
	if (d.depot) facts.push(d.depot);
	return `
		<div class="fc-head">
			${bullet}
			<div class="fc-title">
				<div class="fc-dest">${d.dest ? "to " + esc(d.dest) : esc(d.routeName)}</div>
				<div class="fc-line">${esc(d.routeName)}</div>
			</div>
			<button class="fc-close" type="button" title="Close" aria-label="Close">×</button>
		</div>
		<div class="fc-status">${status}<span class="fc-sp"></span>${late}</div>
		${strip}
		${facts.length ? `<div class="fc-facts">${facts.map((f) => esc(f)).join(" · ")}</div>` : ""}
		<button class="fc-follow${following ? " on" : ""}" type="button">${following ? "Following — stop" : "Follow this train"}</button>`;
}

let trainCardKey = "";
function renderTrainCard() {
	const el = $("trainCard");
	if (!el) return;
	if (!state.trainCard) { trainCardKey = ""; if (el.classList) el.classList.add("hidden"); return; }
	const d = trainCardData(state.trainCard);
	if (!d) { closeTrainCard(); return; }
	const html = trainCardHtml(d, !!(state.follow && state.follow.vehicleId === d.id));
	// the live ticker re-renders this every second: only touch the DOM when something a
	// rider can see actually changed, so a hovered button never blinks out under them
	// (keyed by vehicle too — two trains of one service can render identical markup)
	const key = d.id + "|" + html;
	if (key === trainCardKey) { positionTrainCard(); return; }
	trainCardKey = key;
	el.innerHTML = html;
	if (el.classList) el.classList.remove("hidden");
	const close = el.querySelector ? el.querySelector(".fc-close") : null;
	if (close) close.onclick = (e) => { if (e && e.stopPropagation) e.stopPropagation(); closeTrainCard(); };
	const follow = el.querySelector ? el.querySelector(".fc-follow") : null;
	if (follow) {
		follow.onclick = (e) => {
			if (e && e.stopPropagation) e.stopPropagation();
			if (state.follow && state.follow.vehicleId === d.id) stopFollow("user");
			else startFollow(d.id);
		};
	}
	positionTrainCard();
}

function positionTrainCard() {
	const el = $("trainCard");
	if (!el || !state.trainCard || !el.style) return;
	const rec = state.vehicles.get(state.trainCard);
	if (!rec || !rec.screen) { if (el.classList) el.classList.add("hidden"); return; }
	if (el.classList) el.classList.remove("hidden");
	const w = el.offsetWidth || 232, h = el.offsetHeight || 132;
	const a = anchorFloatCard(rec.screen[0], rec.screen[1], w, h,
		canvas.clientWidth || 1280, canvas.clientHeight || 800);
	el.style.left = Math.round(a.left) + "px";
	el.style.top = Math.round(a.top) + "px";
	if (el.classList) { el.classList.toggle("flip", a.side === "left"); }
}

/* ---- follow state machine (pure: the harness drives it directly) ---- */

/**
 * @param follow  current follow state or null
 * @param ev      {type, id, at, present}
 *                start     begin following `id` at `at`
 *                tick      one animation frame; `present` = the vehicle is in the feed
 *                          AND currently drawable (mode layer on, not filtered out)
 *                input | escape | user | filtered | stop   let go
 * @returns the next follow state, or null when follow has ended.
 */
function followReduce(follow, ev) {
	const at = ev && Number.isFinite(ev.at) ? ev.at : 0;
	switch (ev && ev.type) {
		case "start":
			return { vehicleId: ev.id, since: at, lastSeenAt: at, fading: false };
		case "tick":
			if (!follow) return null;
			if (ev.present) return follow.fading ? { ...follow, lastSeenAt: at, fading: false } : { ...follow, lastSeenAt: at };
			// gone from the feed: the pill fades while we wait, then follow lets go
			if (at - follow.lastSeenAt > FOLLOW_LOST_MS) return null;
			return follow.fading ? follow : { ...follow, fading: true };
		case "input": case "escape": case "user": case "filtered": case "stop":
			return null;
		default:
			return follow;
	}
}

function startFollow(id) {
	if (!state.vehicles.has(id)) return;
	state.follow = followReduce(state.follow, { type: "start", id, at: now() });
	renderFollowPill();
	renderTrainCard();
}

function stopFollow(reason) {
	if (!state.follow) return;
	state.follow = followReduce(state.follow, { type: reason || "stop", at: now() });
	renderFollowPill();
	if (state.trainCard) renderTrainCard();
}

/** Is the followed vehicle currently drawable? (feed + layer + journey filter) */
function followTargetVisible() {
	const f = state.follow;
	if (!f) return false;
	const rec = state.vehicles.get(f.vehicleId);
	return !!(rec && rec.disp && !state.prefs.hideTrains && modeVisible(rec.mode || "train")
		&& vehiclePassesSelection(rec, state.selection));
}

/** One frame of follow: advance the state machine, then park the camera. */
function followCamera() {
	const f = state.follow;
	if (!f) return;
	const present = followTargetVisible();
	const next = followReduce(f, { type: "tick", at: now(), present });
	const changed = next !== f;
	state.follow = next;
	if (!next) { renderFollowPill(); if (state.trainCard) renderTrainCard(); return; }
	if (present) {
		const rec = state.vehicles.get(next.vehicleId);
		if (Math.abs(state.view.x - rec.disp.x) > 0.01 || Math.abs(state.view.z - rec.disp.z) > 0.01) {
			state.view.x = rec.disp.x;
			state.view.z = rec.disp.z;
			invalidateStatic();
		}
	}
	if (changed && next.fading !== f.fading) renderFollowPill();
}

function followPillText(d) {
	if (!d) return "Following this train · tap to stop";
	const who = (d.label ? d.label + " " : "") + (d.dest ? "→ " + d.dest : d.routeName);
	return "Following " + who.trim() + " · tap to stop";
}

let followPillKey = "";
function renderFollowPill() {
	const el = $("followPill");
	if (!el) return;
	const f = state.follow;
	if (!f) {
		followPillKey = "";
		if (el.classList) { el.classList.add("hidden"); el.classList.remove("fading"); }
		return;
	}
	const d = trainCardData(f.vehicleId);
	const key = f.vehicleId + "|" + followPillText(d);
	if (key !== followPillKey) {
		followPillKey = key;
		el.innerHTML = `<span class="fp-dot" style="background:${d ? d.hex : PALETTE.accent}"></span>${esc(followPillText(d))}`;
		el.onclick = () => stopFollow("user");
	}
	if (el.classList) {
		el.classList.remove("hidden");
		el.classList.toggle("fading", !!f.fading);
	}
}

/* ---- journey filter (feature 2) ---- */

/** The LINE colours a selected journey rides (its ride legs carry `#rrggbb`). */
function selectionLineHexes(selection) {
	const out = new Set();
	const legs = selection && selection.journey ? selection.journey.legs || [] : [];
	for (const leg of legs) {
		if (leg.kind !== "ride") continue;
		if (leg.color) out.add(String(leg.color).toLowerCase());
		// a through run can hand the rider to a different-coloured service without them
		// leaving their seat: that colour's trains must stay on the map too
		for (const c of leg.continuations || []) if (c.color) out.add(String(c.color).toLowerCase());
	}
	return out;
}

/**
 * Should this vehicle be drawn under the current selection? No selection: yes (the mode
 * layers still apply upstream). A selection: only vehicles whose route's LINE colour is
 * one of the journey's — the rider asked about those trains, everything else is noise.
 * A selection that somehow rides no coloured line hides nothing.
 */
function vehiclePassesSelection(rec, selection) {
	if (!selection) return true;
	const hexes = selection.lineHexes instanceof Set ? selection.lineHexes : selectionLineHexes(selection);
	if (!hexes.size) return true;
	if (!rec || !rec.route) return false;
	return hexes.has((vehicleLineHex(rec) || "").toLowerCase());
}

/* ============================================================================
 * 10d. LIVE JOURNEY TRACKING (feature 6)
 * ==========================================================================
 * "Start" on the selected option hands the rider turn-by-turn guidance: a banner at the
 * top of the map saying what to do next, driven by their own GPS dot and by the live
 * vehicle feed.
 *
 * The whole lifecycle is a PURE REDUCER, `trackReduce(tracking, event)`, exactly like
 * followReduce — every decision is taken from a snapshot of derived facts (`ctx`) rather
 * than by reaching into state, so the harness can drive start -> walk -> wait -> board ->
 * ride -> alight -> transfer -> arrive, and every failure branch, with no DOM and no map.
 *
 * The impure half is `trackContext()`, which measures those facts: how far the rider is
 * from the leg's end, whether a live vehicle on the leg's route is within
 * TRACK_VEHICLE_MATCH blocks of them (the correlation), how many stops that vehicle has
 * left before the alighting platform, and whether they have wandered off the plan.
 *
 * Nothing here ever switches the rider's journey on its own. Going off course sets
 * `needsReplan`; the driver re-runs the planner from the CURRENT position and, only if
 * the answer is meaningfully better (or the current plan is dead), raises an `offer`
 * which the rider accepts or refuses in a popup.
 * ------------------------------------------------------------------------- */

/** What the rider is doing during leg `i`: walking to it, waiting for it, or riding it. */
function trackLegPhase(journey, i) {
	const legs = (journey && journey.legs) || [];
	const leg = legs[i];
	if (!leg) return "arrived";
	if (leg.kind === "ride") return "wait";
	const prev = legs[i - 1], next = legs[i + 1];
	// a walk sandwiched between two rides is an interchange, not a stroll
	return prev && prev.kind === "ride" && next && next.kind === "ride" ? "transfer" : "walk";
}

/** Return `t` unchanged when the patch says nothing new — the banner never re-renders. */
function trackSettle(t, patch) {
	let changed = false;
	for (const k in patch) if (t[k] !== patch[k]) { changed = true; break; }
	return changed ? { ...t, ...patch } : t;
}

function trackFresh(journey, at, geom) {
	return {
		journey, geom: geom || null, stepIndex: 0, phase: trackLegPhase(journey, 0),
		startedAt: at, lastGoodAt: at, updatedAt: at,
		vehicleId: null, pendingVehicleId: null, stopsLeft: null, alert: null, offer: null,
		needsReplan: false, missed: false, offRouteSince: 0, lostSince: 0, arrivedAt: 0, degraded: false,
	};
}

/**
 * @param tracking current tracking state or null
 * @param ev  {type, at, …}
 *            start   {journey, geom}   begin tracking
 *            tick    {ctx}             one second of guidance (ctx from trackContext)
 *            offer   {journey, reason} a re-plan is available — ASK, never switch
 *            switch                    the rider accepted the offer
 *            keep                      the rider refused it (a dead plan degrades)
 *            clearReplan               the driver looked and found nothing better
 *            stop | escape | user      end tracking
 * @returns the next tracking state, or null when tracking has ended.
 */
function trackReduce(tracking, ev) {
	const at = ev && Number.isFinite(ev.at) ? ev.at : 0;
	const type = ev && ev.type;
	if (type === "start") {
		if (!ev.journey || !((ev.journey.legs || []).length)) return null;
		return trackFresh(ev.journey, at, ev.geom);
	}
	if (!tracking) return null;
	switch (type) {
		case "stop": case "escape": case "user": case "dimension":
			return null;
		case "offer": {
			if (!ev.journey && ev.reason !== "invalid") return trackSettle(tracking, { needsReplan: false });
			return { ...tracking, needsReplan: false, offer: {
				journey: ev.journey || null, reason: ev.reason === "invalid" ? "invalid" : "faster",
				at, arriveMs: ev.journey ? ev.journey.arriveMs : 0, savedMs: Number(ev.savedMs) || 0,
			} };
		}
		case "switch": {
			const j = (tracking.offer && tracking.offer.journey) || ev.journey || null;
			if (!j) return trackSettle(tracking, { offer: null, needsReplan: false });
			return trackFresh(j, at, ev.geom);
		}
		case "keep":
			return { ...tracking, offer: null, needsReplan: false, offRouteSince: 0,
				degraded: tracking.degraded || !!(tracking.offer && tracking.offer.reason === "invalid") };
		case "clearReplan":
			return trackSettle(tracking, { needsReplan: false, offRouteSince: 0 });
		case "tick":
			return trackTick(tracking, ev.ctx || {}, at);
		default:
			return tracking;
	}
}

function trackTick(t, c, at) {
	// ARRIVED lingers so the rider can read it, then tracking ends itself
	if (t.phase === "arrived") {
		return at - (t.arrivedAt || t.updatedAt) >= TRACK_ARRIVED_LINGER_MS ? null : t;
	}
	// GPS: the banner says so first, and only a full 30 s of silence ends tracking
	if (!c.hasSelf) {
		const since = t.lostSince || at;
		if (at - since >= TRACK_GPS_LOST_MS) return null;
		return trackSettle(t, { lostSince: since, alert: "gps", updatedAt: at });
	}

	const legs = t.journey.legs || [];
	let i = t.stepIndex;
	let phase = t.phase;
	let vehicleId = t.vehicleId;
	let pendingVehicleId = t.pendingVehicleId || null;
	let stopsLeft = t.stopsLeft;
	let arrivedAt = t.arrivedAt;
	let alert = null;

	const advance = () => {
		i += 1;
		if (i >= legs.length) { phase = "arrived"; arrivedAt = at; i = legs.length - 1; }
		else phase = trackLegPhase(t.journey, i);
		vehicleId = null;
		pendingVehicleId = null;
		stopsLeft = null;
	};

	if (phase === "walk" || phase === "transfer") {
		if (c.atLegEnd) advance();
	} else if (phase === "wait") {
		/* Boarding needs the SAME train two ticks running. A service that merely passes
		 * through the platform is inside the match radius for about a second, and a rider
		 * waiting on that platform must not be declared aboard it; a train they actually
		 * board dwells there. A motion-only match (moving at line speed along the
		 * corridor, with no puck to match) is already unambiguous and counts at once. */
		if (c.aboard && (!c.vehicleId || pendingVehicleId === c.vehicleId)) {
			phase = "ride";
			vehicleId = c.vehicleId || null;
			stopsLeft = Number.isFinite(c.stopsLeft) ? c.stopsLeft : null;
			pendingVehicleId = null;
		} else if (c.aboard && c.vehicleId) {
			pendingVehicleId = c.vehicleId;
			if (Number.isFinite(c.departsInMs) && c.departsInMs <= TRACK_IMMINENT_MS) alert = "boarding";
		} else {
			pendingVehicleId = null;
			if (Number.isFinite(c.departsInMs) && c.departsInMs <= TRACK_IMMINENT_MS) alert = "boarding";
		}
	} else if (phase === "ride") {
		if (c.aboard) {
			vehicleId = c.vehicleId || vehicleId;
			if (Number.isFinite(c.stopsLeft)) stopsLeft = c.stopsLeft;
			if (c.nextStopIsAlight || stopsLeft === 1) alert = "alight";
		} else if (c.atLegEnd) {
			advance();
		}
	}

	/* OFF COURSE. Two ways to fall off a plan: the train left without the rider (the
	 * planned departure is past and nothing has picked them up), or their dot has been
	 * well away from this leg's own geometry for a while. Either one asks the driver for
	 * a fresh plan; neither one changes anything by itself. */
	let offRouteSince = t.offRouteSince;
	let needsReplan = t.needsReplan;
	const missed = phase === "wait" && !c.aboard && !!c.departPassed;
	if (c.offRoute) {
		if (!offRouteSince) offRouteSince = at;
		if (at - offRouteSince >= TRACK_OFF_ROUTE_MS) needsReplan = true;
	} else {
		// back on the plan: the question is withdrawn before it is ever asked
		offRouteSince = 0;
		if (!missed) needsReplan = false;
	}
	if (missed) needsReplan = true;
	if (t.offer) needsReplan = false;          // one question at a time

	return trackSettle(t, {
		stepIndex: i, phase, vehicleId, pendingVehicleId, stopsLeft, arrivedAt, alert,
		offRouteSince, needsReplan, missed, lostSince: 0, lastGoodAt: at, updatedAt: at,
	});
}

/* ---- the impure half: measuring what the rider is actually doing ---- */

/** Blocks per second between the two newest GPS samples (0 with nothing to measure). */
function playerSpeed(rec) {
	const s = (rec && rec.samples) || [];
	if (s.length < 2) return 0;
	const a = s[s.length - 2], b = s[s.length - 1];
	const dt = (b.t - a.t) / 1000;
	if (!(dt > 0)) return 0;
	return Math.hypot(b.x - a.x, b.z - a.z) / dt;
}

/** A platform's (or a plan point's) world position. */
function trackPointOf(platformId) {
	const pl = state.platforms.get(platformId);
	if (pl) return [pl.xz[0], pl.xz[1]];
	const pt = state.pointNodes.get(platformId);
	if (pt) return [pt.xz[0], pt.xz[1]];
	for (const key of ["from", "to"]) {
		const sel = state.plan[key];
		if (sel && sel.point && ((key === "from" && platformId === POINT_FROM) || (key === "to" && platformId === POINT_TO))) {
			return [sel.point[0], sel.point[1]];
		}
	}
	return null;
}

/**
 * Snapshot the geometry of every leg at the moment tracking starts: leg ends, the
 * polyline the rider should be near, and each intermediate stop's position. Taken ONCE,
 * because the plan's point nodes are rewritten by every later query.
 */
function trackGeometry(journey) {
	return (journey.legs || []).map((leg) => {
		const from = trackPointOf(leg.fromPlatform), to = trackPointOf(leg.toPlatform);
		let pts = [];
		if (leg.kind === "ride") {
			const spans = leg.spans && leg.spans.length
				? leg.spans
				: [{ routeId: leg.routeId, fromPlatform: leg.fromPlatform, toPlatform: leg.toPlatform }];
			for (const sp of spans) {
				const rt = state.routes.get(sp.routeId);
				if (!rt) continue;
				const plats = rt.platforms || [];
				const a = plats.indexOf(sp.fromPlatform), b = plats.indexOf(sp.toPlatform);
				if (a < 0 || b < 0) continue;
				for (let k = Math.min(a, b); k < Math.max(a, b); k++) {
					const lg = state.legs.get(rt.id + "|" + k);
					if (lg && lg.pts) for (const p of lg.pts) pts.push([p[0], p[1]]);
				}
			}
		}
		if (pts.length < 2) pts = from && to ? [from, to] : [];
		return { from, to, pts, stops: (leg.stops || []).map(trackPointOf) };
	});
}

/**
 * VEHICLE CORRELATION. The rider is aboard a specific train, and that train's own
 * pPlat/nPlat is a far better countdown than any dead reckoning — so find it: a streamed
 * vehicle whose route is one this leg is aboard for (the boarded route OR any route a
 * through run hands it on to) sitting within TRACK_VEHICLE_MATCH blocks of the rider.
 * The already-matched vehicle keeps the match out to twice that, so a puck drifting a
 * few blocks while its samples interpolate does not hand the rider to the train behind.
 */
function trackMatchVehicle(leg, pos, preferId) {
	const routes = legRouteIds(leg);
	let best = null;
	for (const [id, rec] of state.vehicles) {
		if (!rec.route || !routes.includes(rec.route.id)) continue;
		const p = rec.disp || (rec.data && Number.isFinite(rec.data.x) ? { x: rec.data.x, z: rec.data.z } : null);
		if (!p) continue;
		const d = Math.hypot(p.x - pos.x, p.z - pos.z);
		const limit = id === preferId ? TRACK_VEHICLE_MATCH * 2 : TRACK_VEHICLE_MATCH;
		if (d > limit) continue;
		const score = id === preferId ? d - TRACK_VEHICLE_MATCH : d;   // hysteresis
		if (!best || score < best.score) best = { id, rec, dist: d, score };
	}
	return best;
}

/**
 * Stops still to go before the rider gets off, read from the matched vehicle: 1 means
 * "the next stop is yours". Falls back to the stop it just left when nPlat is missing,
 * and returns null when the train is not on this leg's stop list at all.
 */
function trackStopsLeft(leg, rec) {
	const stops = leg.stops || [];
	if (stops.length < 2) return null;
	const last = stops.length - 1;
	const d = (rec && rec.data) || {};
	let idx = d.nPlat ? stops.indexOf(d.nPlat) : -1;
	if (idx < 0 && d.pPlat) {
		const p = stops.indexOf(d.pPlat);
		if (p >= 0) idx = p + 1;
	}
	if (idx < 0 || idx > last) return null;
	return Math.max(0, last - idx + 1);
}

/** Same count, estimated from the rider's own position when no puck matched. */
function trackStopsLeftByPosition(geom, leg, pos) {
	const pts = (geom && geom.stops) || [];
	const stops = leg.stops || [];
	if (pts.length !== stops.length || stops.length < 2) return null;
	let nearest = 0, bestD = Infinity;
	for (let i = 0; i < pts.length; i++) {
		if (!pts[i]) continue;
		const d = Math.hypot(pts[i][0] - pos.x, pts[i][1] - pos.z);
		if (d < bestD) { bestD = d; nearest = i; }
	}
	return Math.max(1, stops.length - 1 - nearest);
}

/** Everything trackReduce needs to know about the world right now. */
function trackContext(tracking, at) {
	const legs = (tracking && tracking.journey && tracking.journey.legs) || [];
	const leg = legs[tracking.stepIndex] || null;
	const geom = tracking.geom ? tracking.geom[tracking.stepIndex] : null;
	const rec = state.selfPlayer ? state.players.get(state.selfPlayer) : null;
	const pos = selfPlayerPos();
	const ctx = {
		hasSelf: !!(rec && pos), pos, speed: 0, atLegEnd: false, distanceToEnd: null,
		aboard: false, vehicleId: null, stopsLeft: null, nextStopIsAlight: false,
		offRoute: false, departPassed: false, departsInMs: null,
	};
	if (!ctx.hasSelf || !leg) return ctx;
	ctx.speed = playerSpeed(rec);
	if (geom && geom.to) {
		ctx.distanceToEnd = Math.hypot(pos.x - geom.to[0], pos.z - geom.to[1]);
		ctx.atLegEnd = ctx.distanceToEnd <= TRACK_NEAR_PLATFORM;
	}
	const corridor = geom && geom.pts && geom.pts.length >= 2
		? pointPolylineDist([pos.x, pos.z], geom.pts) : 0;
	ctx.offRoute = corridor > TRACK_OFF_ROUTE_DIST;

	if (leg.kind === "ride") {
		ctx.departsInMs = leg.depMs - at;
		ctx.departPassed = at > leg.depMs + 15000;
		const m = trackMatchVehicle(leg, pos, tracking.vehicleId);
		if (m) {
			ctx.vehicleId = m.id;
			ctx.aboard = true;
			const sl = trackStopsLeft(leg, m.rec);
			if (Number.isFinite(sl)) ctx.stopsLeft = sl;
		} else if (ctx.speed >= TRACK_RIDE_SPEED && corridor <= TRACK_CORRIDOR) {
			ctx.aboard = true;                       // moving like a train, no puck to match
		}
		if (ctx.aboard && !Number.isFinite(ctx.stopsLeft)) {
			const est = trackStopsLeftByPosition(geom, leg, pos);
			if (Number.isFinite(est)) ctx.stopsLeft = est;
		}
		ctx.nextStopIsAlight = ctx.stopsLeft === 1 || ctx.stopsLeft === 0;
		// standing still at the alighting platform IS getting off, however well the puck
		// still matches — the train dwells there with the rider stepping out of it
		if (ctx.aboard && ctx.atLegEnd && ctx.speed < 2) ctx.aboard = false;
	}
	return ctx;
}

/* ---- what the banner says ---- */

/**
 * The banner's content as plain values (pure — the harness asserts `text` directly).
 * `bullet`/`hex` let the DOM draw a real line bullet where the text has its label.
 */
function trackBannerText(tracking, ctx) {
	const c = ctx || {};
	const legs = (tracking && tracking.journey && tracking.journey.legs) || [];
	const leg = legs[tracking.stepIndex] || null;
	const out = { phase: tracking ? tracking.phase : "", alert: (tracking && tracking.alert) || null,
		pre: "", bullet: "", hex: "", post: "", detail: "", text: "" };
	const finish = () => {
		const head = out.pre + out.bullet + out.post;
		out.text = out.detail ? head + " · " + out.detail : head;
		return out;
	};
	if (!tracking) return finish();
	if (tracking.phase === "arrived") {
		out.pre = "Arrived";
		out.detail = tracking.journey.toPoint
			? (tracking.journey.toName || "your destination")
			: stationLabel(tracking.journey.toStation, tracking.journey.toPart);
		return finish();
	}
	if (tracking.alert === "gps") {
		out.pre = "GPS lost — waiting for your position";
		return finish();
	}
	if (!leg) return finish();

	const endName = leg.toPoint ? (leg.toName || "your destination") : stationLabel(leg.toStation, leg.toPart);
	if (tracking.phase === "walk") {
		out.pre = "Walk to " + endName;
		out.detail = fmtMeters(Number.isFinite(c.distanceToEnd) ? c.distanceToEnd : leg.meters || 0);
		return finish();
	}
	if (tracking.phase === "transfer") {
		out.pre = "Transfer: " + (leg.note || "change platforms") + ", " + fmtMeters(leg.meters || 0);
		return finish();
	}
	if (tracking.phase === "wait") {
		const mins = Number.isFinite(c.departsInMs) ? Math.round(c.departsInMs / 60000) : leg.departsInMin;
		out.pre = "Board the ";
		out.bullet = legLabel(leg) || leg.routeName || "train";
		out.hex = leg.color || "";
		out.post = leg.headsign ? " toward " + firstLang(leg.headsign) : "";
		out.detail = !Number.isFinite(mins) ? "" : mins <= 0 ? "departing now" : "departs in " + mins + " min";
		return finish();
	}
	if (tracking.phase === "ride") {
		if (tracking.alert === "alight") {
			out.pre = "Get off at the NEXT stop";
			out.detail = endName;
			return finish();
		}
		const left = Number.isFinite(tracking.stopsLeft) ? tracking.stopsLeft : leg.stopCount;
		out.pre = "On the ";
		out.bullet = legLabel(leg) || leg.routeName || "train";
		out.hex = leg.color || "";
		out.detail = Number.isFinite(left)
			? left + " stop" + (left === 1 ? "" : "s") + " to " + endName
			: "to " + endName;
		return finish();
	}
	return finish();
}

/* ---- driver: start / stop / tick / the re-plan offer ---- */

/** The station parts of the journey being tracked (labels stay on while it runs). */
function trackedPartIds() {
	const t = state.tracking;
	if (!t || !t.journey) return null;
	if (t.partIds) return t.partIds;
	const set = new Set();
	for (const leg of t.journey.legs || []) {
		for (const pid of leg.stops || [leg.fromPlatform, leg.toPlatform]) {
			const pl = state.platforms.get(pid);
			if (pl && pl.partId) set.add(pl.partId);
		}
		if (leg.fromPart) set.add(leg.fromPart);
		if (leg.toPart) set.add(leg.toPart);
	}
	t.partIds = set;
	return set;
}

function startTracking(journey) {
	if (!journey || !((journey.legs || []).length)) return null;
	state.tracking = trackReduce(null, { type: "start", journey, at: now(), geom: trackGeometry(journey) });
	state.trackCam = true;
	selectJourney(journey);
	renderTrackBanner();
	renderTrackOffer();
	renderOptions();
	return state.tracking;
}

function stopTracking(reason) {
	if (!state.tracking) return null;
	state.tracking = trackReduce(state.tracking, { type: reason || "stop", at: now() });
	state.trackCam = false;
	renderTrackBanner();
	renderTrackOffer();
	renderOptions();
	return state.tracking;
}

/** The rider took the camera back (any deliberate pan/zoom), exactly like follow. */
function releaseTrackCamera() { state.trackCam = false; }

/** Where the tracked journey ends, as a planner endpoint. */
function trackDestination(journey) {
	const last = (journey.legs || [])[(journey.legs || []).length - 1];
	if (!last) return null;
	if (last.toPoint) {
		const p = trackPointOf(last.toPoint);
		return p ? { point: [p[0], p[1]], label: last.toName || "Destination" } : null;
	}
	if (!last.toStation) return null;
	return { stationId: last.toStation, partId: last.toPart || null };
}

/** When the rider now expects to arrive on the plan they are following. */
function trackProjectedArrival(tracking, at) {
	const legs = (tracking.journey.legs || []);
	const leg = legs[tracking.stepIndex];
	// running late on the current leg pushes the whole tail of the journey back
	const behind = leg && tracking.phase === "wait" ? Math.max(0, at - leg.depMs) : 0;
	return tracking.journey.arriveMs + behind;
}

/**
 * The rider has fallen off the plan. Re-run the planner FROM WHERE THEY ARE and, if the
 * answer is worth it, ask. This never switches anything: the popup does, and only when
 * the rider presses Switch.
 */
function trackOfferReplan(at) {
	const t = state.tracking;
	if (!t) return null;
	const pos = selfPlayerPos();
	const dest = trackDestination(t.journey);
	const viable = !t.missed;
	if (!pos || !dest) {
		state.tracking = trackReduce(t, { type: "clearReplan", at });
		return null;
	}
	if (!state.plan.graph) state.plan.graph = buildGraph();
	// planEndpoints rewrites state.pointNodes for its own query — the tracked journey's
	// anchors must not be collateral damage
	const keepPoints = state.pointNodes;
	let cand = null;
	try {
		const res = planEndpoints(state.plan.graph,
			{ point: [pos.x, pos.z], y: pos.y, label: "My location", live: true }, dest, state.plan.prefs, at);
		cand = (res.journeys || [])[0] || null;
	} catch (e) {
		cand = null;
	}
	state.pointNodes = keepPoints;
	const projected = trackProjectedArrival(t, at);
	const better = cand && cand.arriveMs < projected - TRACK_BETTER_MS;
	if (cand && (better || !viable)) {
		state.tracking = trackReduce(t, {
			type: "offer", at, journey: cand, reason: viable ? "faster" : "invalid",
			savedMs: Math.max(0, projected - cand.arriveMs),
		});
	} else if (!viable) {
		state.tracking = trackReduce(t, { type: "offer", at, journey: null, reason: "invalid" });
	} else {
		state.tracking = trackReduce(t, { type: "clearReplan", at });
	}
	renderTrackOffer();
	renderTrackBanner();
	return state.tracking;
}

/** One second of guidance. Called from tickLive, which runs whether or not SSE is alive. */
function tickTracking() {
	const t = state.tracking;
	if (!t) return null;
	const at = now();
	const ctx = trackContext(t, at);
	const next = trackReduce(t, { type: "tick", at, ctx });
	const changed = next !== t;
	state.tracking = next;
	if (!next) {
		state.trackCam = false;
		renderTrackBanner();
		renderTrackOffer();
		renderOptions();
		return null;
	}
	// the map keeps the journey's fade for as long as the rider is on it
	if (!state.selection) selectJourney(next.journey);
	if (next.needsReplan && !next.offer) trackOfferReplan(at);
	renderTrackBanner(ctx);
	if (changed && next.phase !== t.phase) renderOptions();
	return state.tracking;
}

/** Ride the self dot while aboard, on the same terms follow rides a train. */
function trackCamera() {
	const t = state.tracking;
	if (!t || !state.trackCam || t.phase !== "ride" || state.follow) return false;
	const p = selfPlayerPos();
	if (!p) return false;
	const rec = state.players.get(state.selfPlayer);
	const at = (rec && rec.disp) || p;
	if (Math.abs(state.view.x - at.x) > 0.01 || Math.abs(state.view.z - at.z) > 0.01) {
		state.view.x = at.x;
		state.view.z = at.z;
		invalidateStatic();
	}
	return true;
}

/* ---- the banner + the offer popup ---- */

let trackBannerKey = "";
function renderTrackBanner(ctx) {
	const el = $("trackBanner");
	if (!el) return;
	const t = state.tracking;
	if (!t) {
		trackBannerKey = "";
		if (el.classList) { el.classList.add("hidden"); el.classList.remove("alert"); }
		return;
	}
	const d = trackBannerText(t, ctx || null);
	const loud = t.alert === "alight" || t.alert === "boarding";
	const html = `<span class="tb-body">${esc(d.pre)}${
		d.bullet ? bulletHtml(d.bullet, d.hex || PALETTE.accent, "sm") : ""
	}${esc(d.post)}${d.detail ? `<span class="tb-detail">${esc(d.detail)}</span>` : ""}</span>`
		+ `<button class="tb-close" type="button" title="Stop tracking" aria-label="Stop tracking">×</button>`;
	const key = t.phase + "|" + (t.alert || "") + "|" + html;
	if (key !== trackBannerKey) {
		trackBannerKey = key;
		el.innerHTML = html;
		const close = el.querySelector ? el.querySelector(".tb-close") : null;
		if (close) close.onclick = (e) => { if (e && e.stopPropagation) e.stopPropagation(); stopTracking("user"); };
	}
	if (el.classList) {
		el.classList.remove("hidden");
		el.classList.toggle("alert", loud);
		el.classList.toggle("degraded", !!t.degraded);
	}
}

/** The popup. A rider is ASKED; a route is never swapped under them. */
function trackOfferHtml(offer) {
	const invalid = offer.reason === "invalid";
	const saved = offer.savedMs > 60000 ? Math.round(offer.savedMs / 60000) + " min earlier" : "";
	const title = invalid
		? (offer.journey ? "This journey is no longer valid" : "This journey is no longer valid")
		: "A faster route is available";
	const body = offer.journey
		? (invalid
			? "You missed the connection. A replacement gets you there at " + fmtTime(offer.journey.arriveMs) + "."
			: "Switching gets you in at " + fmtTime(offer.journey.arriveMs) + (saved ? " — " + saved + "." : "."))
		: "There is no other way there right now — keep going and the map will follow your progress.";
	return `
		<div class="to-card">
			<div class="to-title">${esc(title)}</div>
			<div class="to-body">${esc(body)}</div>
			<div class="to-actions">
				${offer.journey ? '<button class="to-switch" type="button">Switch</button>' : ""}
				<button class="to-keep" type="button">Keep current</button>
			</div>
		</div>`;
}

let trackOfferKey = "";
function renderTrackOffer() {
	const el = $("trackOffer");
	if (!el) return;
	const offer = state.tracking && state.tracking.offer;
	if (!offer) {
		trackOfferKey = "";
		if (el.classList) el.classList.add("hidden");
		return;
	}
	const html = trackOfferHtml(offer);
	if (html !== trackOfferKey) {
		trackOfferKey = html;
		el.innerHTML = html;
		const sw = el.querySelector ? el.querySelector(".to-switch") : null;
		if (sw) sw.onclick = () => acceptTrackOffer();
		const keep = el.querySelector ? el.querySelector(".to-keep") : null;
		if (keep) keep.onclick = () => refuseTrackOffer();
	}
	if (el.classList) el.classList.remove("hidden");
}

function acceptTrackOffer() {
	const t = state.tracking;
	if (!t || !t.offer || !t.offer.journey) return null;
	const j = t.offer.journey;
	state.tracking = trackReduce(t, { type: "switch", at: now(), journey: j, geom: trackGeometry(j) });
	state.trackCam = true;
	selectJourney(j);
	renderTrackBanner();
	renderTrackOffer();
	renderOptions();
	return state.tracking;
}

function refuseTrackOffer() {
	if (!state.tracking || !state.tracking.offer) return null;
	state.tracking = trackReduce(state.tracking, { type: "keep", at: now() });
	renderTrackBanner();
	renderTrackOffer();
	return state.tracking;
}

/* ============================================================================
 * 10e. send to game — pairing + navigate
 * ==========================================================================
 * The rider plans on the map and pushes the result into the game: the selected option
 * card grows a "Send to game" button, and the in-game HUD walks them through it.
 *
 * The browser has no idea who the player is, so it PAIRS first: the player runs
 * `/navpair` in game (its own root, NOT a `/dispatch` subcommand — brigadier's same-root
 * merge keeps the first registration's permission predicate, which would have made
 * pairing op-only), the server prints a six-character code, and this page trades
 * that code for a token it keeps in the same prefs blob as everything else. Nothing but
 * {token, player, label} is stored — the token IS the identity, so a stale one is
 * dropped silently the moment api/navstatus says it is unknown.
 *
 *   POST api/pair       {code, label}      -> {ok, token, player} | {ok:false, error}
 *   GET  api/navstatus  ?token=            -> {ok, player, online} | {ok:false, error}
 *   POST api/navigate   {token, journey}   -> {ok} | {ok:false, error}
 *
 * The journey wire shape is deliberately NOT this file's Journey object: the HUD needs
 * ids and metres, not display strings, so journeyPayload() flattens it (see there for
 * the leg-by-leg mapping and the caps the server enforces).
 *
 * The whole section is stubbed in ?demo=1 (demoNav), so the modal, a successful pairing
 * with the code DEMO23, the send flow and the toast are all exercisable with no server.
 * ------------------------------------------------------------------------- */

/**
 * The unambiguous code alphabet — A–Z without I or O, plus 2–9 (no 0 or 1 either).
 *
 * This MIRRORS `NavStore.CODE_ALPHABET` on the server, which is what actually generates
 * the codes: a sanitiser narrower than the generator would silently eat characters out of
 * a perfectly good code, so if that constant ever changes, change this one with it.
 */
const PAIR_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
const PAIR_CODE_LEN = 6;
/** Caps the server enforces — mirrored here so a body is never sent that it will reject. */
const NAV_MAX_LEGS = 24;
const NAV_MAX_VIA = 4;
const NAV_DEST_MAX = 64;
/** Station/headsign names, route names and bullet labels sent alongside the ids. */
const NAV_NAME_MAX = 64;
const NAV_ROUTE_NAME_MAX = 48;
const NAV_ROUTE_LABEL_MAX = 8;
/** Intermediate stops per ride, so the HUD counts down beyond MTR's synced area. */
const NAV_MAX_STOP_LIST = 48;
/** 64 KB, not 16: the names and stop lists that keep the HUD readable are what fill it. */
const NAV_MAX_BODY = 64 * 1024;
/** The server allows one send per 3 s; the button holds the same line locally. */
const NAV_SEND_COOLDOWN_MS = 3000;
const NAV_TOAST_MS = 4200;
/** A walk endpoint with no y anywhere to borrow: sea level, the same default the HUD uses. */
const NAV_DEFAULT_Y = 64;
/**
 * ?demo=1 fixtures. The demo code spells a word, so it contains an O — a letter the real
 * alphabet deliberately excludes. Demo mode therefore widens the ACCEPTED set by exactly
 * the two excluded letters so the code can be typed; the production sanitiser
 * (sanitiseWithAlphabet over PAIR_ALPHABET) is untouched.
 */
const DEMO_PAIR_CODE = "DEMO23";
const DEMO_NAV_TOKEN = "deadbeefdeadbeefdeadbeefdeadbeef";
const codeAlphabet = () => (DEMO ? PAIR_ALPHABET + "IO" : PAIR_ALPHABET);

const round2 = (v) => Math.round((Number(v) || 0) * 100) / 100;

/* ---- code + token hygiene (pure) ---- */

/**
 * Paste-friendly code sanitiser: upper-cases, throws away everything outside the
 * alphabet (spaces, dashes, the "code:" a rider pastes with it, and the ambiguous
 * letters the alphabet deliberately excludes) and stops at six characters.
 */
function sanitiseWithAlphabet(alphabet, raw) {
	const s = String(raw == null ? "" : raw).toUpperCase();
	let out = "";
	for (const ch of s) {
		if (alphabet.indexOf(ch) >= 0) out += ch;
		if (out.length === PAIR_CODE_LEN) break;
	}
	return out;
}

function sanitisePairCode(raw) { return sanitiseWithAlphabet(codeAlphabet(), raw); }

function pairCodeValid(code) {
	return sanitisePairCode(code).length === PAIR_CODE_LEN
		&& String(code || "").toUpperCase().replace(/[^A-Z0-9]/g, "").length === PAIR_CODE_LEN;
}

/** A token is only worth storing if it looks like the 32 hex the server hands out. */
function navTokenValid(token) {
	return /^[0-9a-f]{32}$/i.test(String(token || ""));
}

/** Best-effort name for this browser, for the player's "paired devices" list. */
function browserLabel() {
	let ua = "";
	try { ua = String((typeof navigator !== "undefined" && navigator.userAgent) || ""); } catch (e) { /* no DOM */ }
	const browser = /Edg\//.test(ua) ? "Edge" : /OPR\/|Opera/.test(ua) ? "Opera"
		: /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome"
			: /Safari\//.test(ua) ? "Safari" : "Browser";
	const os = /Mac OS X|Macintosh/.test(ua) ? "Mac" : /Windows/.test(ua) ? "Windows"
		: /Android/.test(ua) ? "Android" : /iPhone|iPad|iPod/.test(ua) ? "iOS"
			: /Linux/.test(ua) ? "Linux" : "";
	return os ? browser + " on " + os : browser;
}

/* ---- journey -> wire payload (pure) ---- */

/**
 * A walk leg is a TRANSFER when both its ends are real platforms of the SAME station —
 * exactly the walks the itinerary folds into the next boarding row as a transfer chip.
 * A walk between two different stations is still a walk (it happens on the street), and
 * so is anything touching a dropped pin or the live GPS origin.
 */
function navIsTransferLeg(leg) {
	return !!(leg && leg.kind === "walk" && !leg.fromPoint && !leg.toPoint
		&& leg.fromStation && leg.fromStation === leg.toStation);
}

/** Where a virtual point node actually is — the live plan first, the selection as backup. */
function navPointOf(pointId) {
	const pt = state.pointNodes.get(pointId);
	if (pt && pt.xz) return { xz: pt.xz, y: pt.y };
	const sel = pointId === POINT_TO ? state.plan.to : state.plan.from;
	if (sel && sel.point) return { xz: sel.point, y: sel.y };
	return null;
}

/**
 * The station a platform belongs to, and where it is in the world.
 *
 * BOTH travel on the wire, because the game client can only resolve a platform id that
 * MTR has synced to it — everything outside the player's synced area came out as
 * "Unknown stop", and the in-world waypoint had no position to point at. The client
 * still prefers its own live lookup; these are the fallback.
 */
function navPlatformInfo(platformId) {
	const p = state.platforms.get(platformId);
	if (!p) return null;
	const name = stationLabel(p.stationId, p.partId) || p.name || "";
	const xz = p.xz || [0, 0];
	return { name: String(name).slice(0, NAV_NAME_MAX), pos: [round2(xz[0]),
		round2(Number.isFinite(p.y) ? p.y : NAV_DEFAULT_Y), round2(xz[1])] };
}

/**
 * One end of a walk leg on the wire: `{platform:id}` for a real platform, world
 * coordinates for a dropped pin / the live GPS origin. A point carries no height of its
 * own unless it came from a player, so the y is borrowed from the platform at the OTHER
 * end of the same walk, and only then falls back to 64. Either shape may carry `name`,
 * and a platform end also carries `pos` (see navPlatformInfo).
 */
function navEndpoint(leg, which) {
	const point = which === "to" ? leg.toPoint : leg.fromPoint;
	const id = which === "to" ? leg.toPlatform : leg.fromPlatform;
	const label = String((which === "to" ? leg.toName : leg.fromName) || "").slice(0, NAV_NAME_MAX);
	if (!point) {
		const info = navPlatformInfo(id);
		const out = { platform: String(id) };
		const name = label || (info && info.name) || "";
		if (name) out.name = name;
		if (info) out.pos = info.pos;
		return out;
	}
	const pt = navPointOf(point) || navPointOf(id);
	const xz = (pt && pt.xz) || [0, 0];
	const other = state.platforms.get(which === "to" ? leg.fromPlatform : leg.toPlatform);
	const y = pt && Number.isFinite(pt.y) ? pt.y
		: other && Number.isFinite(other.y) ? other.y : NAV_DEFAULT_Y;
	const out = { x: round2(xz[0]), y: round2(y), z: round2(xz[1]) };
	if (label) out.name = label;
	return out;
}

/** One leg on the wire. Ride / transfer / walk — the only three shapes the HUD reads. */
function navLegPayload(leg) {
	if (!leg) return null;
	if (leg.kind === "ride") {
		const board = navPlatformInfo(leg.fromPlatform), alight = navPlatformInfo(leg.toPlatform);
		const out = {
			type: "ride", route: String(leg.routeId),
			board: String(leg.fromPlatform), alight: String(leg.toPlatform),
			stops: Math.max(0, Math.round(leg.stopCount || 0)),
			// Everything below is what the game client cannot look up beyond MTR's synced
			// area; it falls back to these rather than printing "Unknown stop" / "?".
			routeName: String(leg.routeName || "").slice(0, NAV_ROUTE_NAME_MAX),
			routeLabel: String(legLabel(leg) || "").slice(0, NAV_ROUTE_LABEL_MAX),
			routeColor: leg.color || "",
			headsign: String(firstLang(leg.headsign || "")).slice(0, NAV_NAME_MAX),
			boardName: String(leg.fromName || (board && board.name) || "").slice(0, NAV_NAME_MAX),
			alightName: String(leg.toName || (alight && alight.name) || "").slice(0, NAV_NAME_MAX),
		};
		if (board) out.boardPos = board.pos;
		if (alight) out.alightPos = alight.pos;
		// The stops the rider passes, so the HUD can count down out of sync range.
		const stopList = (leg.stops || []).slice(0, NAV_MAX_STOP_LIST)
			.map((id) => navPlatformInfo(id)).filter(Boolean)
			.map((info) => ({ name: info.name, pos: info.pos }));
		if (stopList.length) out.stopList = stopList;
		// a through run is the same train changing route under the rider: the HUD needs
		// to know so it does not tell them to get off (capped at the server's 4)
		const via = (leg.continuations || []).slice(0, NAV_MAX_VIA).map((c) => {
			const rt = state.routes.get(c.routeId);
			return {
				route: String(c.routeId), at: String(c.platform),
				routeName: String(c.routeName || (rt && rt.display) || "").slice(0, NAV_ROUTE_NAME_MAX),
				routeLabel: String(c.number || (rt && rt.number) || "").slice(0, NAV_ROUTE_LABEL_MAX),
				routeColor: c.color || (rt && rt.hex) || "",
				headsign: String(firstLang(c.headsign || (rt && rt.dest) || "")).slice(0, NAV_NAME_MAX),
			};
		});
		if (via.length) out.via = via;
		return out;
	}
	const meters = Math.max(0, Math.round(leg.meters || 0));
	if (navIsTransferLeg(leg)) {
		const from = navPlatformInfo(leg.fromPlatform), to = navPlatformInfo(leg.toPlatform);
		const out = { type: "transfer", from: String(leg.fromPlatform), to: String(leg.toPlatform), meters };
		const fromName = String(leg.fromName || (from && from.name) || "").slice(0, NAV_NAME_MAX);
		const toName = String(leg.toName || (to && to.name) || "").slice(0, NAV_NAME_MAX);
		if (fromName) out.fromName = fromName;
		if (toName) out.toName = toName;
		if (from) out.fromPos = from.pos;
		if (to) out.toPos = to.pos;
		return out;
	}
	return { type: "walk", from: navEndpoint(leg, "from"), to: navEndpoint(leg, "to"), meters };
}

/** What the HUD calls the destination — the same string the itinerary's pin row shows. */
function navDestinationLabel(journey) {
	let s = journey && journey.toPoint
		? (journey.toName || "Dropped pin")
		: stationLabel(journey && journey.toStation, journey && journey.toPart);
	s = String(s == null ? "" : s).trim() || "Destination";
	if (s.length > NAV_DEST_MAX) s = s.slice(0, NAV_DEST_MAX - 1) + "…";
	return s;
}

/**
 * Flatten a Journey into the wire shape.
 *
 * @returns {{payload, notes:string[]}|null} `notes` records what had to give to fit the
 *          server's 24-leg cap: the LEADING walk goes first (a rider standing at their
 *          own start does not need to be told to walk out of their front door), and only
 *          if that is still not enough is the tail truncated — which the caller says out
 *          loud rather than pretending the whole journey went.
 */
function journeyPayload(journey) {
	if (!journey || !journey.legs || !journey.legs.length) return null;
	let legs = journey.legs.map(navLegPayload).filter(Boolean);
	if (!legs.length) return null;
	const notes = [];
	while (legs.length > NAV_MAX_LEGS && legs[0].type === "walk") {
		legs = legs.slice(1);
		notes.push("dropped-lead-walk");
	}
	if (legs.length > NAV_MAX_LEGS) {
		legs = legs.slice(0, NAV_MAX_LEGS);
		notes.push("truncated");
	}
	return {
		payload: {
			destination: navDestinationLabel(journey),
			plannedArriveMs: Math.round(journey.arriveMs) || 0,
			legs,
		},
		notes,
	};
}

/** The line the toast adds when the payload had to be trimmed. */
function navNoticeText(notes) {
	if (!notes || !notes.length) return "";
	if (notes.indexOf("truncated") >= 0) return "Too long for the HUD — only the first " + NAV_MAX_LEGS + " steps were sent.";
	if (notes.indexOf("dropped-lead-walk") >= 0) return "The opening walk was dropped to fit the HUD.";
	return "";
}

/* ---- transport ---- */

/** ?demo=1 has no server: these three stubs stand in for it, errors and all. */
function demoNav(path, init) {
	let body = {};
	try { body = init && init.body ? JSON.parse(init.body) : {}; } catch (e) { body = {}; }
	if (path.indexOf("pair") === 0) {
		return Promise.resolve(sanitisePairCode(body.code) === DEMO_PAIR_CODE
			? { ok: true, token: DEMO_NAV_TOKEN, player: "Demo" }
			: { ok: false, error: "invalid or expired code" });
	}
	if (path.indexOf("navstatus") === 0) {
		const token = (String(path).split("token=")[1] || "").split("&")[0];
		return Promise.resolve(token === DEMO_NAV_TOKEN
			? { ok: true, player: "Demo", online: !state.nav.demoOffline }
			: { ok: false, error: "unknown token" });
	}
	if (path.indexOf("navigate") === 0) {
		if (body.token !== DEMO_NAV_TOKEN) return Promise.resolve({ ok: false, error: "unknown token" });
		if (state.nav.demoOffline) return Promise.resolve({ ok: false, error: "player offline" });
		const j = body.journey;
		if (!j || !Array.isArray(j.legs) || !j.legs.length || j.legs.length > NAV_MAX_LEGS) {
			return Promise.resolve({ ok: false, error: "malformed journey" });
		}
		if (now() - (state.nav.demoLastAt || 0) < NAV_SEND_COOLDOWN_MS) {
			return Promise.resolve({ ok: false, error: "rate limited — wait a moment" });
		}
		state.nav.demoLastAt = now();
		return Promise.resolve({ ok: true });
	}
	return Promise.resolve({ ok: false, error: "unknown endpoint" });
}

/**
 * One request. Never throws: a backend that has not shipped this feature (404, HTML,
 * connection refused) comes back as a normal {ok:false, error} the modal can render.
 */
async function navHttp(path, init) {
	try {
		if (DEMO) return await demoNav(path, init);
		const res = await fetch(`${API}/${path}`, init || undefined);
		const body = await res.json();
		const out = body && body.data ? body.data : body;
		if (!out || typeof out !== "object") return { ok: false, error: "Unexpected reply from the server." };
		return out;
	} catch (e) {
		return { ok: false, error: "Could not reach the dispatch server." };
	}
}

const navJson = (obj) => ({
	method: "POST",
	headers: { "Content-Type": "application/json" },
	body: JSON.stringify(obj),
});

/* ---- token lifecycle ---- */

function navSetToken(token, player, label) {
	state.nav.token = String(token || "");
	state.nav.player = String(player || "");
	state.nav.label = String(label || state.nav.label || "");
	savePrefs();
	return state.nav;
}

/** Forget the pairing. Called by Unpair AND by any server reply that disowns the token. */
function navClearToken() {
	state.nav.token = "";
	state.nav.player = "";
	state.nav.online = null;
	state.nav.sentSig = "";
	savePrefs();
	return state.nav;
}

/**
 * Fold an api/navstatus reply into state.
 * @returns {"paired"|"offline"|"unknown"|"unreachable"}
 */
function navApplyStatus(res) {
	if (!res || typeof res !== "object") return "unreachable";
	if (res.ok === true) {
		if (res.player) state.nav.player = String(res.player);
		// `stale` means the server thread could not be asked in time — that is "we do not
		// know", not "logged out", and the rider must not be told the wrong thing
		if (res.stale) { state.nav.online = null; return "unknown-online"; }
		state.nav.online = res.online !== false;
		return state.nav.online ? "paired" : "offline";
	}
	// "unknown token" is the ONE error that means the pairing is gone: anything else
	// (offline server, rate limit, a stray 500) leaves the token alone
	if (/unknown token|invalid token|expired/i.test(String(res.error || ""))) {
		navClearToken();
		return "unknown";
	}
	return "unreachable";
}

/** Re-validate the stored token. Silent by design — it runs on every boot. */
async function navCheckStatus() {
	if (!state.nav.token) return "unpaired";
	state.nav.checking = true;
	const res = await navHttp("navstatus?token=" + encodeURIComponent(state.nav.token));
	state.nav.checking = false;
	const outcome = navApplyStatus(res);
	renderPairRow();
	renderNavModal();
	renderOptions();
	return outcome;
}

/** Trade a code for a token. Errors come back as strings for the modal, never thrown. */
async function navPair(code) {
	const clean = sanitisePairCode(code);
	if (clean.length !== PAIR_CODE_LEN) return { ok: false, error: "Enter the six-character code the game showed you." };
	const label = browserLabel();
	const res = await navHttp("pair", navJson({ code: clean, label }));
	if (res && res.ok === true && navTokenValid(res.token)) {
		navSetToken(res.token, res.player, label);
		state.nav.online = true;
		return { ok: true, player: state.nav.player };
	}
	if (res && res.ok === true) return { ok: false, error: "The server sent back an unusable token." };
	return { ok: false, error: String((res && res.error) || "Pairing failed.") };
}

/* ---- sending ---- */

/**
 * Push the selected journey at the paired player's HUD.
 * @returns {{ok:boolean, error?:string, notice?:string}}
 */
async function navSend(journey) {
	if (!journey) return { ok: false, error: "Nothing to send." };
	if (!state.nav.token) return { ok: false, error: "unpaired" };
	if (state.nav.sending) return { ok: false, error: "Already sending." };
	const built = journeyPayload(journey);
	if (!built) return { ok: false, error: "That journey has no steps to send." };
	const since = now() - (state.nav.lastSendAt || 0);
	if (state.nav.lastSendAt && since < NAV_SEND_COOLDOWN_MS) {
		return { ok: false, error: "One send every " + (NAV_SEND_COOLDOWN_MS / 1000) + " seconds — try again in a moment." };
	}
	const init = navJson({ token: state.nav.token, journey: built.payload });
	if (init.body.length > NAV_MAX_BODY) return { ok: false, error: "That journey is too large to send." };

	state.nav.sending = true;
	renderOptions();
	const res = await navHttp("navigate", init);
	state.nav.sending = false;

	if (res && res.ok === true) {
		state.nav.lastSendAt = now();
		state.nav.online = true;
		state.nav.sentSig = journey.signature || "";
		const notice = navNoticeText(built.notes);
		navShowToast("Sent to " + (state.nav.player || "your") + "’s HUD" + (notice ? " · " + notice : ""), "ok");
		renderOptions();
		renderPairRow();
		return { ok: true, notice };
	}
	const error = String((res && res.error) || "The game did not accept the journey.");
	if (/unknown token|invalid token|expired/i.test(error)) navClearToken();
	if (/offline/i.test(error)) state.nav.online = false;
	navShowToast(error, "err");
	renderOptions();
	renderPairRow();
	return { ok: false, error };
}

/** The button's click: pair first if we have to, otherwise send. */
function navSendPressed(journey) {
	if (!state.nav.token) { openNavModal(journey); return null; }
	return navSend(journey);
}

/* ---- toast ---- */

let navToastTimer = 0;
function navShowToast(text, kind) {
	state.nav.toast = { text: String(text || ""), kind: kind === "err" ? "err" : "ok", at: now() };
	renderNavToast();
	if (navToastTimer) clearTimeout(navToastTimer);
	navToastTimer = setTimeout(() => {
		state.nav.toast = null;
		navToastTimer = 0;
		renderNavToast();
	}, NAV_TOAST_MS);
	return state.nav.toast;
}

let navToastKey = "";
function renderNavToast() {
	const el = $("navToast");
	if (!el) return;
	const t = state.nav.toast;
	if (!t) {
		navToastKey = "";
		if (el.classList) el.classList.add("hidden");
		return;
	}
	const html = `<svg class="icon sm"><use href="#${t.kind === "err" ? "i-alert" : "i-send"}"/></svg><span>${esc(t.text)}</span>`;
	if (html !== navToastKey) { navToastKey = html; el.innerHTML = html; }
	if (el.classList) {
		el.classList.remove("hidden");
		el.classList.toggle("err", t.kind === "err");
	}
}

/* ---- the pairing modal ---- */

function openNavModal(pending) {
	state.nav.modal = { code: "", error: "", busy: false, pending: pending || null };
	const set = $("settings");
	if (set && set.classList) set.classList.add("hidden");
	if (state.nav.token) navCheckStatus();
	renderNavModal();
	const input = $("navCode");
	if (input && input.focus) input.focus();
	return state.nav.modal;
}

function closeNavModal() {
	state.nav.modal = null;
	renderNavModal();
	return null;
}

function navModalHtml(m) {
	const paired = !!state.nav.token;
	if (paired) {
		const who = state.nav.player || "your player";
		const status = state.nav.online === false
			? esc(who) + " is offline right now — the directions will be refused until they log back in."
			: state.nav.online === null
				? "Checking the game connection…"
				: "Directions you send land on their in-game HUD straight away.";
		return `
			<div class="nm-card" role="dialog" aria-modal="true" aria-label="Game pairing">
				<div class="nm-title">Paired as ${esc(who)}</div>
				<div class="nm-body">${esc(status)}</div>
				${state.nav.label ? `<div class="nm-meta">This browser: ${esc(state.nav.label)}</div>` : ""}
				${m.error ? `<div class="nm-error">${esc(m.error)}</div>` : ""}
				<div class="nm-actions">
					<button class="nm-unpair" type="button">Unpair</button>
					<button class="nm-done" type="button">Done</button>
				</div>
			</div>`;
	}
	return `
		<div class="nm-card" role="dialog" aria-modal="true" aria-label="Pair with the game">
			<div class="nm-title">Send directions to your game</div>
			<div class="nm-body">In Minecraft, run <b>/navpair</b>. The game answers with a six-character code — type it here and this browser can push journeys straight to your HUD. In game, <b>/navpair list</b> shows your paired browsers and <b>/navpair revoke &lt;n&gt;</b> removes one.</div>
			${DEMO ? `<div class="nm-meta">Demo mode — there is no server; the code is <b>${DEMO_PAIR_CODE}</b>.</div>` : ""}
			<input id="navCode" class="nm-code" type="text" maxlength="${PAIR_CODE_LEN}" placeholder="ABC234"
				autocomplete="off" autocapitalize="characters" spellcheck="false" aria-label="Pairing code"
				value="${esc(m.code || "")}">
			${m.error ? `<div class="nm-error">${esc(m.error)}</div>` : ""}
			<div class="nm-actions">
				<button class="nm-cancel" type="button">Cancel</button>
				<button class="nm-pair" type="button"${m.busy || !pairCodeValid(m.code) ? " disabled" : ""}>${m.busy ? "Pairing…" : "Pair"}</button>
			</div>
		</div>`;
}

let navModalKey = "";
function renderNavModal() {
	const el = $("navModal");
	if (!el) return;
	const m = state.nav.modal;
	if (!m) {
		navModalKey = "";
		if (el.classList) el.classList.add("hidden");
		return;
	}
	const html = navModalHtml(m);
	if (html !== navModalKey) {
		navModalKey = html;
		el.innerHTML = html;
		wireNavModal(el);
	}
	if (el.classList) el.classList.remove("hidden");
}

function wireNavModal(el) {
	if (!el.querySelector) return;
	const q = (sel) => el.querySelector(sel);
	const cancel = q(".nm-cancel");
	if (cancel) cancel.onclick = () => closeNavModal();
	const done = q(".nm-done");
	if (done) done.onclick = () => closeNavModal();
	const unpair = q(".nm-unpair");
	if (unpair) unpair.onclick = () => {
		navClearToken();
		navModalKey = "";           // paired -> unpaired is a different card entirely
		renderNavModal();
		renderPairRow();
		renderOptions();
	};
	const pair = q(".nm-pair");
	if (pair) pair.onclick = () => navModalSubmit();
	const input = q("#navCode") || $("navCode");
	if (input && input.addEventListener) {
		input.addEventListener("input", () => {
			const clean = sanitisePairCode(input.value);
			input.value = clean;
			navModalSetCode(clean);
		});
		input.addEventListener("keydown", (e) => {
			if (!e) return;
			if (e.key === "Enter") { if (e.preventDefault) e.preventDefault(); navModalSubmit(); }
			else if (e.key === "Escape") { if (e.preventDefault) e.preventDefault(); closeNavModal(); }
		});
	}
}

/** Typing only re-renders the Pair button's enabled-ness, never the input under a caret. */
function navModalSetCode(code) {
	const m = state.nav.modal;
	if (!m) return null;
	m.code = code;
	m.error = "";
	const btn = $("navModal") && $("navModal").querySelector ? $("navModal").querySelector(".nm-pair") : null;
	if (btn) btn.disabled = m.busy || !pairCodeValid(code);
	const err = $("navModal") && $("navModal").querySelector ? $("navModal").querySelector(".nm-error") : null;
	if (err && err.classList) err.classList.add("hidden");
	return m;
}

async function navModalSubmit() {
	const m = state.nav.modal;
	if (!m || m.busy || state.nav.token) return null;
	if (!pairCodeValid(m.code)) {
		m.error = "Enter the six-character code the game showed you.";
		navModalKey = "";
		renderNavModal();
		return m;
	}
	m.busy = true;
	navModalKey = "";
	renderNavModal();
	const res = await navPair(m.code);
	const still = state.nav.modal;
	if (res.ok) {
		const pending = still && still.pending;
		if (still) { still.busy = false; still.error = ""; }
		navModalKey = "";
		renderNavModal();
		renderPairRow();
		renderOptions();
		navShowToast("Paired as " + (state.nav.player || "your player"), "ok");
		// the rider pressed "Send to game" and got a pairing card instead: finish the
		// job they actually asked for
		if (pending) { closeNavModal(); await navSend(pending); }
		return res;
	}
	if (still) { still.busy = false; still.error = res.error; }
	navModalKey = "";
	renderNavModal();
	return res;
}

/* ---- the settings row (Me > Game HUD) ---- */

function pairRowHtml() {
	if (!state.nav.token) {
		return `<button class="pair-btn" type="button" data-act="pair">Pair with game</button>`;
	}
	const dotClass = state.nav.online === false ? "off" : state.nav.online === null ? "unknown" : "";
	return `<span class="pair-who"><i class="pair-dot ${dotClass}"></i>${esc(state.nav.player || "Paired")}</span>`
		+ `<button class="pair-btn" type="button" data-act="unpair">Unpair</button>`;
}

let pairRowKey = "";
function renderPairRow() {
	const el = $("pairCtl");
	if (!el) return;
	const html = pairRowHtml();
	if (html === pairRowKey) return;
	pairRowKey = html;
	el.innerHTML = html;
	const btns = el.querySelectorAll ? el.querySelectorAll(".pair-btn") : [];
	for (const b of btns) {
		b.onclick = (e) => {
			if (e && e.stopPropagation) e.stopPropagation();
			if (b.dataset.act === "unpair") {
				navClearToken();
				renderPairRow();
				renderOptions();
			} else {
				openNavModal(null);
			}
		};
	}
}

/** Boot: paint the pairing controls and quietly re-validate whatever token we kept. */
function navBoot() {
	renderPairRow();
	renderNavToast();
	renderNavModal();
	// clicking the scrim (never the card on it) dismisses, the same as Esc
	const el = $("navModal");
	if (el && el.addEventListener) {
		el.addEventListener("click", (e) => { if (e && e.target === el) closeNavModal(); });
	}
	if (state.nav.token) navCheckStatus();
	return state.nav;
}

/* ============================================================================
 * 10b. station panel
 * ==========================================================================
 * Clicking a station glyph or its name opens the right-hand card: who serves it, when
 * the next trains go, where its exits come out, which platforms are step-free, and the
 * two buttons that put it into the planner.
 */

/** Distinct lines serving a station, with their normalised bullets. */
function stationLines(st) {
	const out = new Map();
	for (const pid of (st && st.platformIds) || []) {
		const pl = state.platforms.get(pid);
		if (!pl) continue;
		for (const rid of pl.routeIds || []) {
			const rt = state.routes.get(rid);
			if (!rt || (rt.hidden && !state.prefs.showHidden) || !modeVisible(rt.mode || "train")) continue;
			let e = out.get(rt.hex);
			if (!e) { e = { hex: rt.hex, labels: [] }; out.set(rt.hex, e); }
			const label = routeServiceLabel(rt);
			if (label && !e.labels.includes(label)) e.labels.push(label);
		}
	}
	return [...out.values()];
}

/** The destination a rider reads off a departure row. */
function routeHeadsign(rt) {
	if (!rt) return "";
	return firstLang(rt.dest || routeDest(rt.name) || "") || routeBase(rt.name) || "";
}

/**
 * LIVE DEPARTURES for one station, grouped by LINE and sorted soonest-first.
 *
 * Each (platform, route) contributes up to `perDest` departures through nextDeparture():
 * a streamed train inbound to that platform is `live: true`; otherwise the headway model
 * fills in and the row is flagged schedule-derived. A route with NEITHER (no live train
 * and no headway — nextDeparture's `estimated` tier) contributes NOTHING: a fabricated
 * "in 5 min" on a departure board is worse than an empty board. A platform that is the
 * route's LAST stop contributes nothing either — nobody departs from a terminus arrival.
 *
 * @returns [{hex, labels:[], routeIds:[], soonestMs, rows:[{destination, label, routeId,
 *           platformId, platformName, departMs, waitMs, live, vehicleId}]}]
 */
function buildDepartureGroups(graph, stationId, atMs, opts) {
	const st = state.stations.get(stationId);
	if (!st || !graph) return [];
	const perDest = (opts && opts.perDest) || DEPARTURES_PER_DEST;
	const horizon = (opts && opts.horizonMs) || DEPARTURE_HORIZON_MS;
	const at = Number.isFinite(atMs) ? atMs : now();
	const groups = new Map();

	for (const pid of st.platformIds || []) {
		const pl = state.platforms.get(pid);
		if (!pl) continue;
		for (const rid of pl.routeIds || []) {
			const rt = state.routes.get(rid);
			if (!rt || (rt.hidden && !state.prefs.showHidden) || !modeVisible(rt.mode || "train")) continue;
			const seq = routeSequence(graph, rid);
			const idx = seq ? seq.platformIndex.get(pid) : undefined;
			if (!seq || idx === undefined || idx >= seq.platforms.length - 1) continue;   // terminus arrival

			let g = groups.get(rt.hex);
			if (!g) { g = { hex: rt.hex, labels: [], routeIds: [], rows: [], soonestMs: Infinity }; groups.set(rt.hex, g); }
			const label = routeServiceLabel(rt);
			if (label && !g.labels.includes(label)) g.labels.push(label);
			if (!g.routeIds.includes(rid)) g.routeIds.push(rid);

			let prev = null;
			for (let k = 0; k < perDest; k++) {
				let d;
				if (!prev) d = nextDeparture(graph, pid, rid, at);
				else if (prev.live) d = nextDeparture(graph, pid, rid, prev.departMs + 1000);
				// a second SCHEDULED departure is simply one headway after the first —
				// re-asking nextDeparture would re-apply the phase and drift
				else if (rt.headwayMs > 0) d = { departMs: prev.departMs + rt.headwayMs, live: false, vehicleId: null, estimated: false };
				else break;
				if (!d || d.estimated || d.departMs - at > horizon) break;
				g.rows.push({
					routeId: rid, label, destination: routeHeadsign(rt),
					platformId: pid, platformName: pl.name || "",
					departMs: d.departMs, waitMs: Math.max(0, d.departMs - at),
					live: !!d.live, vehicleId: d.vehicleId || null,
				});
				prev = d;
			}
		}
	}

	const out = [];
	for (const g of groups.values()) {
		g.rows.sort((a, b) => a.departMs - b.departMs || String(a.destination).localeCompare(String(b.destination)));
		// two routes can share a destination (a local and an express to the same place):
		// the cap is per DESTINATION, which is what the rider is choosing between
		const seen = new Map();
		g.rows = g.rows.filter((r) => {
			const n = (seen.get(r.destination) || 0) + 1;
			seen.set(r.destination, n);
			return n <= perDest;
		});
		if (!g.rows.length) continue;
		g.labels.sort();
		g.soonestMs = g.rows[0].departMs;
		out.push(g);
	}
	out.sort((a, b) => a.soonestMs - b.soonestMs || a.hex.localeCompare(b.hex));
	return out;
}

/**
 * EXITS. mapdata may carry `exits: [{name, destinations:[…]}]`; older payloads have no
 * such field at all, which is why the panel omits the whole section rather than drawing
 * an empty one. Rows read "Exit A · Main St, Transit Museum".
 */
function stationExits(station) {
	const out = [];
	for (const e of (station && station.exits) || []) {
		if (!e) continue;
		const name = firstLang(String(e.name == null ? "" : e.name)).trim();
		const destinations = (e.destinations || [])
			.map((d) => firstLang(String(d == null ? "" : d)).trim())
			.filter(Boolean);
		if (!name && !destinations.length) continue;
		// MTR's own exit editor stores bare letters ("A", "B1"), so the word is ours to
		// add — but never twice, for a server that already spells it out
		const label = !name ? "Exit" : /exit/i.test(name) ? name : "Exit " + name;
		const pins = (Array.isArray(e.pins) ? e.pins : []).filter((p) => Array.isArray(p) && p.length >= 3);
		// what the layout scan says about this exit's markers (best of them): all > some > none
		let access = null, lift = false;
		const rank = { none: 0, some: 1, all: 2 };
		for (const pt of (station && station.exitPoints) || []) {
			if (pt.opening || pt.name !== label || !pt.access) continue;
			if (access === null || rank[pt.access] > rank[access]) { access = pt.access; lift = pt.lift; }
			else if (pt.access === access) lift = lift || pt.lift;
		}
		out.push({ name: label, destinations, pinned: pins.length > 0, pin: pins.length ? [pins[0][0], pins[0][2]] : null,
			text: destinations.length ? label + " · " + destinations.join(", ") : label, access, lift });
	}
	return out;
}

/**
 * ACCESSIBILITY. `accessiblePlatforms` is the server's explicit list; when the station
 * flag is set and that list is empty, EVERY platform is step-free and the panel says so
 * in one line instead of listing them. Otherwise each platform is listed with its mark.
 */
function stationAccessibility(station) {
	if (!station) return { stepFree: false, all: false, platforms: [] };
	const listed = Array.isArray(station.accessiblePlatforms) ? station.accessiblePlatforms : null;
	const platforms = (station.platformIds || []).map((id) => {
		const pl = state.platforms.get(id);
		return {
			id, name: (pl && pl.name) || id,
			accessible: !!((pl && pl.accessible) || (listed && listed.includes(id))),
		};
	});
	const all = !!station.accessible && !(listed && listed.length);
	return { stepFree: !!station.accessible || platforms.some((p) => p.accessible), all, platforms };
}

/** Everything the station panel renders, as plain values. */
function stationPanelData(stationId, partId, atMs) {
	const st = state.stations.get(stationId);
	if (!st) return null;
	if (!state.plan.graph) state.plan.graph = buildGraph();
	const part = partId ? st.parts.find((p) => p.id === partId) : null;
	return {
		stationId, partId: partId || null,
		name: st.display,
		partName: part ? (part.name || part.sub || "") : "",
		accessible: !!st.accessible,
		lines: stationLines(st),
		groups: buildDepartureGroups(state.plan.graph, stationId, Number.isFinite(atMs) ? atMs : now()),
		exits: stationExits(st),
		access: stationAccessibility(st),
		accessibleSource: st.accessibleSource || null,
	};
}

function departureWaitText(waitMs) {
	const m = Math.round(waitMs / 60000);
	return m <= 0 ? "now" : "in " + m + " min";
}

function departuresHtml(data) {
	if (!data.groups.length) {
		return '<div class="st-empty">No departures to show from here right now.</div>';
	}
	return data.groups.map((g) => `
		<div class="st-group">
			<div class="st-grouphead" style="--line:${g.hex}">
				${g.labels.map((l) => bulletHtml(l, g.hex, "sm")).join("")
					|| `<span class="fc-swatch" style="background:${g.hex}"></span>`}
			</div>
			${g.rows.map((r) => `
				<div class="st-dep${r.live ? " live" : " sched"}">
					<span class="st-dest">${esc(r.destination || "—")}</span>
					<span class="st-plat">${r.platformName ? "Plat " + esc(r.platformName) : ""}</span>
					<span class="st-when">${r.live ? '<span class="dot pulse"></span>' : ""}${esc(departureWaitText(r.waitMs))}</span>
				</div>`).join("")}
		</div>`).join("");
}

function stationPanelHtml(data) {
	// each bullet opens that line's view (feature 4)
	const bullets = data.lines.map((l) => (l.labels.length ? l.labels : [""])
		.map((lb) => bulletHtml(lb, l.hex, "sm line-bullet",
			`role="button" tabindex="0" title="Show this line" data-line="${esc(l.hex)}"`)).join("")).join("");
	const acc = data.access;
	const accNote = data.accessibleSource === "layout"
		? `<div class="st-accnote">Worked out from the station's layout scan.</div>` : "";
	const accBody = acc.all
		? `<div class="st-accline">${ACCESS_IMG}All platforms step-free</div>`
		: acc.platforms.length
			? `<div class="st-platlist">${acc.platforms.map((p) => `
				<div class="st-platrow${p.accessible ? " yes" : ""}">
					<span>Platform ${esc(p.name)}</span>
					${p.accessible ? ACCESS_IMG : '<span class="st-no">not step-free</span>'}
				</div>`).join("")}</div>`
			: `<div class="st-accline">No step-free information published.</div>`;
	return `
		<div class="st-head">
			<div class="st-title">
				<h2>${esc(data.name)}${data.accessible ? " " + (acc.all ? ACCESS_IMG : ACCESS_IMG_OUTLINE) : ""}</h2>
				${data.partName ? `<div class="st-part">${esc(data.partName)}</div>` : ""}
				<div class="st-bullets">${bullets}</div>
			</div>
			<button class="st-close" type="button" title="Close" aria-label="Close">×</button>
		</div>
		<div class="st-sec">
			<div class="st-sectitle">Live departures</div>
			<div class="st-departures">${departuresHtml(data)}</div>
		</div>
		${data.exits.length ? `
		<div class="st-sec">
			<div class="st-sectitle">Exits</div>
			${data.exits.map((e, i) => `<div class="st-exit${e.pinned ? " pinned" : ""}"${e.pinned ? ` role="button" tabindex="0" data-exit="${i}" title="Show on the map"` : ""}>${
				e.pinned ? '<span class="exit-dot"></span>' : ""}<b>${esc(e.name)}</b>${exitAccessHtml(e)}${
				e.destinations.length ? ' <span class="st-exitdest">· ' + esc(e.destinations.join(", ")) + "</span>" : ""}</div>`).join("")}
		</div>` : ""}
		<div class="st-sec">
			<div class="st-sectitle">Accessibility</div>
			${accBody}${accNote}
		</div>
		<div class="st-actions">
			<button class="st-btn" type="button" data-plan="from">Plan from here</button>
			<button class="st-btn" type="button" data-plan="to">Plan to here</button>
		</div>`;
}

function openStationPanel(stationId, partId) {
	if (!state.stations.has(stationId)) return;
	state.placePanel = null;
	state.stationPanel = { stationId, partId: partId || null, openedAt: now() };
	renderStationPanel();
}

function openPlacePanel(placeId) {
	if (!state.places.some((p) => p.id === placeId)) return;
	state.stationPanel = null;
	state.placePanel = { placeId, openedAt: now() };
	renderStationPanel();
}

function closeStationPanel() {
	if (!state.stationPanel && !state.placePanel) return;
	state.stationPanel = null;
	state.placePanel = null;
	const el = $("stationPanel");
	if (el && el.classList) el.classList.add("hidden");
}

function renderStationPanel() {
	const el = $("stationPanel");
	if (!el) return;
	if (state.placePanel) { renderPlacePanel(el); return; }
	const sp = state.stationPanel;
	if (!sp) { if (el.classList) el.classList.add("hidden"); return; }
	const data = stationPanelData(sp.stationId, sp.partId, now());
	if (!data) { closeStationPanel(); return; }
	el.innerHTML = stationPanelHtml(data);
	if (el.classList) el.classList.remove("hidden");
	const close = el.querySelector ? el.querySelector(".st-close") : null;
	if (close) close.onclick = () => closeStationPanel();
	const buttons = el.querySelectorAll ? el.querySelectorAll("[data-plan]") : [];
	for (const b of buttons) {
		b.onclick = () => planFromPanel(b.dataset ? b.dataset.plan : "from");
	}
	for (const b of (el.querySelectorAll ? el.querySelectorAll(".line-bullet") : [])) {
		b.onclick = () => { if (b.dataset && b.dataset.line) selectLine(b.dataset.line); };
	}
	// a pinned exit centres the map on its Exit Marker, zoomed in far enough to show it
	for (const row of (el.querySelectorAll ? el.querySelectorAll("[data-exit]") : [])) {
		row.onclick = () => {
			const e = data.exits[parseInt(row.dataset.exit, 10)];
			if (!e || !e.pin) return;
			state.view.x = e.pin[0];
			state.view.z = e.pin[1];
			state.view.scale = Math.max(state.view.scale, EXIT_PIN_ZOOM * 2);
			invalidateStatic();
		};
	}
}

/* ---- place panel (feature 11): what a place is, and the stations you walk to it from ---- */

/** Everything the place panel renders, as plain values. */
function placePanelData(placeId) {
	const p = state.places.find((q) => q.id === placeId);
	if (!p) return null;
	if (!state.plan.graph) state.plan.graph = buildGraph();
	const point = { xz: [p.x, p.z], y: p.y };
	const near = stationsNearPoint(state.plan.graph, point).map((hit) => {
		const st = state.stations.get(hit.stationId);
		const via = hit.exit ? hit.exit : null;
		return {
			stationId: hit.stationId, name: st ? st.display : hit.stationId,
			meters: hit.meters, seconds: walkSeconds(hit.meters),
			exit: via ? { name: via.name, short: via.short } : null,
		};
	});
	return {
		id: p.id, name: p.name, category: p.category, categoryLabel: PLACE_CATEGORY_LABELS[p.category] || "Place",
		color: p.color, description: p.description, x: Math.floor(p.x), y: Math.round(p.y), z: Math.floor(p.z),
		near,
	};
}

function placePanelHtml(d) {
	return `
		<div class="st-head">
			<div class="st-title">
				<h2>${esc(d.name)}</h2>
				<div class="st-part"><span class="pl-chip" style="background:${d.color}">${esc(d.categoryLabel)}</span>
					<span class="pl-coords">${d.x} ${d.y} ${d.z}</span></div>
			</div>
			<button class="st-close" type="button" title="Close" aria-label="Close">×</button>
		</div>
		${d.description ? `<div class="st-sec"><div class="pl-desc">${esc(d.description)}</div></div>` : ""}
		<div class="st-sec">
			<div class="st-sectitle">Nearest stations</div>
			${d.near.length ? d.near.map((n) => `
				<div class="st-exit pl-near" role="button" tabindex="0" data-station="${esc(n.stationId)}">
					<b>${esc(n.name)}</b> <span class="st-exitdest">· ${esc(fmtMeters(n.meters))} · ${esc(fmtMin(n.seconds))} walk${
						n.exit ? ' · via <span class="exit-badge">' + esc(n.exit.short) + "</span>" : ""}</span>
				</div>`).join("") : '<div class="st-empty">No station within walking range.</div>'}
		</div>
		<div class="st-actions">
			<button class="st-btn" type="button" data-plan="from">Plan from here</button>
			<button class="st-btn" type="button" data-plan="to">Plan to here</button>
		</div>`;
}

function renderPlacePanel(el) {
	const data = placePanelData(state.placePanel.placeId);
	if (!data) { closeStationPanel(); return; }
	el.innerHTML = placePanelHtml(data);
	if (el.classList) el.classList.remove("hidden");
	const close = el.querySelector ? el.querySelector(".st-close") : null;
	if (close) close.onclick = () => closeStationPanel();
	const place = state.places.find((q) => q.id === data.id);
	for (const b of (el.querySelectorAll ? el.querySelectorAll("[data-plan]") : [])) {
		b.onclick = () => planToPlace(b.dataset ? b.dataset.plan : "to", place);
	}
	for (const row of (el.querySelectorAll ? el.querySelectorAll(".pl-near") : [])) {
		row.onclick = () => { if (row.dataset && row.dataset.station) openStationPanel(row.dataset.station, null); };
	}
}

/** The panel's two planner buttons — the only thing that fills the fields now. */
function planFromPanel(which) {
	const sp = state.stationPanel;
	if (!sp) return;
	pickStation(sp.stationId, sp.partId, which === "to" ? "to" : "from");
	// replan() clears the selection, which re-renders the panel's live rows honestly
	renderStationPanel();
}

/** Called by the live ticker: departures age out every second. */
function refreshStationDepartures() {
	const el = $("stationPanel");
	if (!el || !state.stationPanel) return;
	const box = el.querySelector ? el.querySelector(".st-departures") : null;
	if (!box) return;
	const data = stationPanelData(state.stationPanel.stationId, state.stationPanel.partId, now());
	if (data) box.innerHTML = departuresHtml(data);
}

/* ============================================================================
 * 11. planner panel (DOM)
 * ========================================================================== */

/** Flat search index over stations and — for split stations — their parts. */
let searchIndex = [];
function rebuildSearchIndex() {
	searchIndex = [];
	for (const st of state.stations.values()) {
		const colors = new Set();
		for (const pid of st.platformIds) {
			const pl = state.platforms.get(pid);
			if (!pl) continue;
			for (const rid of pl.routeIds) {
				const rt = state.routes.get(rid);
				if (rt && (!rt.hidden || state.prefs.showHidden)) colors.add(rt.hex);
			}
		}
		searchIndex.push({ label: st.display, sub: "", stationId: st.id, partId: null, colors: [...colors], accessible: !!st.accessible });
		if (st.parts.length > 1) {
			for (const part of st.parts) {
				searchIndex.push({
					label: st.display, sub: part.sub || part.name || ("Part " + (part.index + 1)),
					stationId: st.id, partId: part.id, colors: [...colors],
					accessible: !!st.accessible,
				});
			}
		}
	}
	// places (feature 11): a pick fills the field with the place as a map point
	for (const p of state.places) {
		searchIndex.push({ label: p.name, sub: PLACE_CATEGORY_LABELS[p.category] || "Place",
			stationId: null, partId: null, placeId: p.id, colors: [p.color], accessible: false });
	}
	searchIndex.sort((a, b) => a.label.localeCompare(b.label) || (a.partId ? 1 : -1));
}

function entryText(e) { return e.sub ? e.label + " · " + e.sub : e.label; }

function searchEntries(q) {
	const s = (q || "").trim().toLowerCase();
	if (!s) return searchIndex.slice(0, 8);
	const starts = [], has = [];
	for (const e of searchIndex) {
		const t = entryText(e).toLowerCase();
		if (t.startsWith(s)) starts.push(e);
		else if (t.includes(s)) has.push(e);
	}
	return starts.concat(has).slice(0, 8);
}

function initPlanner() {
	setupCombo("inFrom", "acFrom", "from");
	setupCombo("inTo", "acTo", "to");

	$("swapBtn").onclick = () => {
		const p = state.plan;
		[p.from, p.to] = [p.to, p.from];
		syncFields();
		replan();
	};

	// departure time
	const menu = $("whenMenu");
	const openMenu = (on) => menu.classList.toggle("hidden", !on);
	$("whenBtn").onclick = (e) => { e.stopPropagation(); openMenu(menu.classList.contains("hidden")); };
	$("atBtn").onclick = (e) => { e.stopPropagation(); openMenu(true); $("whenAt").focus(); };
	menu.querySelector('[data-when="now"]').onclick = () => {
		state.plan.when = { mode: "now", at: null };
		$("whenLabel").textContent = "Leave now";
		openMenu(false);
		replan();
	};
	$("whenAt").onchange = (e) => {
		if (!e.target.value) return;
		state.plan.when = { mode: "at", at: e.target.value };
		$("whenLabel").textContent = "Leave " + e.target.value;
		openMenu(false);
		replan();
	};
	document.addEventListener("click", (e) => {
		if (!menu.contains(e.target) && e.target !== $("whenBtn") && e.target !== $("atBtn")) openMenu(false);
	});

	// preference chips: the three routing goals are exclusive, step-free is independent
	for (const chip of document.querySelectorAll(".prefs .chip")) {
		chip.onclick = () => {
			const key = chip.dataset.pref;
			if (key === "stepfree") {
				state.plan.prefs.stepFree = !state.plan.prefs.stepFree;
				chip.classList.toggle("on", state.plan.prefs.stepFree);
			} else {
				state.plan.prefs.mode = key;
				for (const c of document.querySelectorAll(".prefs .chip")) {
					if (c.dataset.pref !== "stepfree") c.classList.toggle("on", c === chip);
				}
			}
			savePrefs();
			replan();
		};
	}
	applyPrefChips();
}

function setupCombo(inputId, listId, which) {
	const input = $(inputId), list = $(listId);
	let active = -1, entries = [];
	/** Standing actions above the station matches: pick on the map, use my location. */
	const actions = () => {
		const rows = [{ action: "map", text: which === "to" ? "Choose destination on the map" : "Choose start on the map", icon: "i-pin" }];
		if (which === "from" && state.selfPlayer && selfPlayerPos()) {
			rows.unshift({ action: "me", text: "Plan from my location", icon: "i-locate" });
		}
		return rows;
	};
	const render = () => {
		entries = searchEntries(input.value);
		const acts = actions();
		const head = acts.map((a) => `
			<div class="ac-row ac-action" data-action="${a.action}">
				<svg class="icon sm"><use href="#${a.icon}"/></svg><span>${esc(a.text)}</span>
			</div>`).join("");
		if (!entries.length) {
			list.innerHTML = head + '<div class="ac-empty">No matching station or place</div>';
		} else {
			list.innerHTML = head + entries.map((e, i) => `
				<div class="ac-row${i === active ? " active" : ""}" data-i="${i}">
					<span>${esc(e.label)}</span>
					${e.sub ? `<span class="sub">${esc(e.sub)}</span>` : ""}
					${e.accessible ? ACCESS_IMG : ""}
					<span class="dots">${e.colors.slice(0, 5).map((c) => `<i style="background:${c}"></i>`).join("")}</span>
				</div>`).join("");
		}
		for (const row of list.querySelectorAll(".ac-row")) {
			row.onmousedown = (ev) => {
				ev.preventDefault();
				const act = row.dataset ? row.dataset.action : "";
				if (act === "me") { list.classList.add("hidden"); planFromMyLocation(); return; }
				if (act === "map") { list.classList.add("hidden"); armMapPick(which); return; }
				choose(entries[parseInt(row.dataset.i, 10)]);
			};
		}
		list.classList.remove("hidden");
	};
	const choose = (e) => {
		if (!e) return;
		if (e.placeId) {
			const place = state.places.find((p) => p.id === e.placeId);
			list.classList.add("hidden");
			active = -1;
			if (place) planToPlace(which, place);
			return;
		}
		disarmMapPick();
		state.plan[which] = { stationId: e.stationId, partId: e.partId };
		input.value = entryText(e);
		list.classList.add("hidden");
		active = -1;
		replan();
	};
	// clicking the FIELD arms "click the map"; typing in it goes straight back to search
	input.addEventListener("focus", () => { armMapPick(which); render(); });
	input.addEventListener("input", () => {
		active = -1;
		if (state.mapPick === which) disarmMapPick();
		if (!input.value.trim()) clearPlanField(which);
		render();
	});
	input.addEventListener("blur", () => setTimeout(() => list.classList.add("hidden"), 120));
	input.addEventListener("keydown", (e) => {
		if (e.key === "ArrowDown" || e.key === "ArrowUp") {
			e.preventDefault();
			active = clamp(active + (e.key === "ArrowDown" ? 1 : -1), 0, entries.length - 1);
			render();
		} else if (e.key === "Enter") {
			choose(entries[active >= 0 ? active : 0]);
		} else if (e.key === "Escape") {
			list.classList.add("hidden");
		}
	});
}

/**
 * Put a station into the planner. `which` ("from" / "to") comes from the station panel's
 * two buttons; without it the original fill-the-empty-field-first rule applies (From
 * first, then To), which is what the station-panel buttons replaced on the map itself.
 */
function pickStation(stationId, partId, which) {
	const p = state.plan;
	disarmMapPick();
	if (which === "from") p.from = { stationId, partId };
	else if (which === "to") p.to = { stationId, partId };
	else if (!p.from) p.from = { stationId, partId };
	else p.to = { stationId, partId };
	syncFields();
	replan();
}

function syncFields() {
	const label = (sel) => {
		if (!sel) return "";
		if (sel.point) return sel.label || "Dropped pin";
		const st = state.stations.get(sel.stationId);
		if (!st) return "";
		if (!sel.partId) return st.display;
		const part = st.parts.find((p) => p.id === sel.partId);
		return part && (part.sub || part.name) ? st.display + " · " + (part.sub || part.name) : st.display;
	};
	$("inFrom").value = label(state.plan.from);
	$("inTo").value = label(state.plan.to);
}

function applyPrefChips() {
	for (const c of document.querySelectorAll(".prefs .chip")) {
		if (c.dataset.pref === "stepfree") c.classList.toggle("on", state.plan.prefs.stepFree);
		else c.classList.toggle("on", c.dataset.pref === state.plan.prefs.mode);
	}
}

/** Departure instant the planner should use. */
function departAtMs() {
	const w = state.plan.when;
	if (w.mode !== "at" || !w.at) return now();
	const [h, m] = w.at.split(":").map(Number);
	const d = new Date();
	d.setHours(h, m, 0, 0);
	if (d.getTime() < now() - 3600e3) d.setDate(d.getDate() + 1);   // past time = tomorrow
	return d.getTime();
}

/**
 * Re-run the planner. `keepSelection` is for the live ticker's minute-boundary replan:
 * when the option set comes back identical (same routes, same platforms) the rider's
 * expanded card stays expanded instead of snapping back to the first option.
 */
function replan(keepSelection) {
	const p = state.plan;
	const prevSig = p.journeys.map((j) => j.signature || "").join("~");
	const prevIndex = p.selectedIndex;
	p.journeys = [];
	p.selectedIndex = -1;
	p.planError = null;
	// a line view is not a journey selection and must survive a re-plan (the minute
	// ticker calls replan while the rider is reading a line)
	if (state.selection && state.selection.kind !== "line") clearSelection();
	if (p.from && p.to) {
		if (!p.graph) p.graph = buildGraph();
		const res = planEndpoints(p.graph, p.from, p.to, p.prefs, departAtMs());
		p.journeys = res.journeys;
		p.planError = res.error;
		// while a line is open the map belongs to that line: fill the option list but do
		// not steal the map back for a journey the rider did not just ask for
		if (p.journeys.length && !(state.selection && state.selection.kind === "line")) {
			const sig = p.journeys.map((j) => j.signature || "").join("~");
			const keep = keepSelection && sig === prevSig && prevIndex >= 0 && prevIndex < p.journeys.length;
			selectOption(keep ? prevIndex : 0);
		}
	}
	p.lastBucket = Math.floor(departAtMs() / 60000);
	p.updatedAt = now();
	renderOptions();
}

function renderOptions() {
	const p = state.plan;
	const box = $("options");
	// LINE VIEW (feature 4) takes the option list over while it is open; the planner is
	// still there underneath and comes straight back when the line is closed.
	if (state.selection && state.selection.kind === "line") { renderLineCard(); return; }
	$("liveOpts").textContent = p.journeys.length + " OPTION" + (p.journeys.length === 1 ? "" : "S");
	const hint = $("plannerHint");
	if (!p.from || !p.to) {
		box.innerHTML = "";
		hint.textContent = "Pick a start and a destination — or click a station on the map and use Plan from here.";
		hint.classList.remove("hidden");
		return;
	}
	if (!p.journeys.length) {
		box.innerHTML = "";
		hint.textContent = p.planError ? p.planError
			: p.prefs.stepFree
				? "No step-free journey found — try clearing the step-free filter."
				: "No journey found between these two points.";
		hint.classList.remove("hidden");
		return;
	}
	hint.classList.add("hidden");
	box.innerHTML = p.journeys.map((j, i) => optionCard(j, i === p.selectedIndex)).join("");
	for (const card of box.querySelectorAll(".opt")) {
		card.onclick = () => selectOption(parseInt(card.dataset.i, 10));
		const start = card.querySelector ? card.querySelector(".opt-start") : null;
		if (start) {
			start.onclick = (e) => {
				if (e && e.stopPropagation) e.stopPropagation();
				const j = p.journeys[parseInt(card.dataset.i, 10)];
				if (state.tracking && state.tracking.journey && j && state.tracking.journey.signature === j.signature) {
					stopTracking("user");
				} else if (j) {
					startTracking(j);
				}
			};
		}
		const send = card.querySelector ? card.querySelector(".opt-send") : null;
		if (send) {
			send.onclick = (e) => {
				if (e && e.stopPropagation) e.stopPropagation();
				const j = p.journeys[parseInt(card.dataset.i, 10)];
				if (j) navSendPressed(j);
			};
		}
	}
}

/** The bullet a planner row shows for a ride leg: normalised, direction stripped. */
function legLabel(leg) {
	return routeServiceLabel({ number: leg.number, display: leg.routeName, name: leg.routeName });
}

/** The same, for the service a through run hands the rider on to. */
function continuationLabel(c) {
	return routeServiceLabel({ number: c.number, display: c.routeName, name: c.routeName });
}

/**
 * The through-run note rows of one ride leg (feature 7): "Continues as ⑤ toward X",
 * drawn INSIDE the boarding row, because the rider does nothing at all here.
 */
function throughRowsHtml(leg) {
	return (leg.continuations || []).map((c) => `
		<div class="thru">
			<span class="thru-key">Continues as</span>
			${bulletHtml(continuationLabel(c), c.color, "sm")}
			<span class="thru-dest">${c.headsign ? "toward " + esc(firstLang(c.headsign)) : esc(c.routeName || "")}</span>
			${c.station ? `<span class="thru-at">at ${esc(c.station)}</span>` : ""}
		</div>`).join("");
}

function optionCard(j, selected) {
	const seq = [];
	for (const leg of j.legs) {
		if (leg.kind === "ride") {
			// a through run shows both bullets joined by a hairline "stays aboard" link,
			// never by the transfer chevron — the rider does not get off
			seq.push([bulletHtml(legLabel(leg), leg.color)]
				.concat((leg.continuations || []).map((c) =>
					`<span class="thru-join" title="stays aboard">·</span>${bulletHtml(continuationLabel(c), c.color)}`)).join(""));
		} else {
			const icon = leg.mode === "boat" ? "i-boat" : "i-walk";
			seq.push(`<span class="modechip"><svg class="icon sm"><use href="#${icon}"/></svg>${esc(fmtMeters(leg.meters))}</span>`);
		}
	}
	const chev = `<span class="sep"><svg class="icon sm"><use href="#i-chev"/></svg></span>`;
	const first = j.legs.find((l) => l.kind === "ride");
	const liveMin = first ? Math.max(0, Math.round((first.depMs - now()) / 60000)) : null;
	return `
	<div class="opt${selected ? " sel" : ""}" data-i="${j.index}">
		<div class="opt-head">
			<span class="opt-times">${fmtTime(j.departMs)} – ${fmtTime(j.arriveMs)}</span>
			<span class="opt-dur">${fmtMin(j.durationMs / 1000)}</span>
		</div>
		<div class="opt-route">${seq.join(chev)}</div>
		${first ? `<div class="opt-live"><span class="dot pulse"></span>${esc(legLabel(first) || first.routeName)} departs ${liveMin <= 0 ? "now" : "in " + liveMin + " min"}</div>` : ""}
		${j.tags && j.tags.length ? `<div class="opt-sub">${j.accessible ? ACCESS_IMG : ""}${esc(j.tags.join(" · "))}</div>` : ""}
		${sentMarkHtml(j)}
		${selected ? itineraryHtml(j) : ""}
		${selected ? optionActionsHtml(j) : ""}
	</div>`;
}

/**
 * The "in game" marker (section 10e). It rides the CARD, not the button, so it is still
 * there after the rider expands a different option — and it disappears on its own when
 * the plan changes, because a new plan has new signatures and none of them match.
 */
function sentMarkHtml(j) {
	if (!state.nav.sentSig || !j || j.signature !== state.nav.sentSig) return "";
	return `<div class="opt-ingame"><svg class="icon sm"><use href="#i-send"/></svg>In ${
		esc(state.nav.player ? state.nav.player + "’s" : "your")} game</div>`;
}

/**
 * "Start" turns the selected option into live guidance (feature 6). It only appears when
 * there is a self player to follow — without GPS there is nothing to track — and reads
 * "Stop" while this very journey is the one being tracked.
 */
function startButtonHtml(j) {
	if (!state.selfPlayer || !selfPlayerPos()) return "";
	const tracked = !!(state.tracking && state.tracking.journey
		&& state.tracking.journey.signature === j.signature);
	return `<button class="opt-start${tracked ? " on" : ""}" type="button">${
		tracked ? "Stop guidance" : "Start"}</button>`;
}

/**
 * "Send to game" (section 10e) sits BESIDE Start: tracking the journey on the map and
 * being walked through it in game are complementary, so both are always available.
 * Unpaired, the button opens the pairing card rather than hiding itself — the rider
 * should be able to find the feature before they have set it up.
 */
function sendButtonHtml(j) {
	const sent = !!state.nav.sentSig && j.signature === state.nav.sentSig;
	const busy = !!state.nav.sending;
	const label = busy ? "Sending…" : sent ? "Sent · send again" : "Send to game";
	return `<button class="opt-send${sent ? " sent" : ""}" type="button"${busy ? " disabled" : ""}
		title="${state.nav.token ? "Send these directions to " + esc(state.nav.player || "your game") : "Pair this browser with your game"}"
		aria-label="Send directions to my game"><svg class="icon sm"><use href="#i-send"/></svg>${label}</button>`;
}

/** The selected card's button row. */
function optionActionsHtml(j) {
	return `<div class="opt-actions">${startButtonHtml(j)}${sendButtonHtml(j)}</div>`;
}

/**
 * The expanded itinerary. A walk that sits BETWEEN two rides is folded into the next
 * boarding row as a transfer chip (the mock's Baker City Central row); a walk that ends
 * the journey gets its own row with the dotted rail.
 */
function itineraryHtml(j) {
	const rows = [];
	let pendingWalk = null;
	j.legs.forEach((leg, i) => {
		if (leg.kind === "ride") {
			const from = state.platforms.get(leg.fromPlatform);
			const badge = from && from.accessible ? ACCESS_IMG : "";
			const sub = pendingWalk
				? `<span class="livegreen">${esc(legLabel(leg) || leg.routeName)} departs ${fmtTime(leg.depMs)}</span>· Platform ${esc(from ? from.name || "—" : "—")} ${badge}`
				: `Board <b>${esc(legLabel(leg) || leg.routeName)}</b>${leg.headsign ? " toward " + esc(leg.headsign) : ""} · Platform ${esc(from ? from.name || "—" : "—")} ${badge}`;
			rows.push(`
				<div class="t">${fmtTime(leg.depMs)}</div>
				<div class="n"><span class="node" style="border-color:${leg.color}"></span><span class="rail" style="background:${leg.color}"></span></div>
				<div class="c">
					<div class="stop-name">${esc(legEndLabel(leg, "from"))}</div>
					${pendingWalk ? walkChipHtml(pendingWalk, true) + transferStepsHtml(pendingWalk) : ""}
					<div class="stop-sub">${sub}</div>
					${throughRowsHtml(leg)}
					<div class="ride">${leg.stopCount} stop${leg.stopCount === 1 ? "" : "s"} · ${fmtMin((leg.arrMs - leg.depMs) / 1000)}</div>
				</div>`);
			pendingWalk = null;
		} else {
			const next = j.legs[i + 1];
			// a walk BETWEEN two rides is a transfer and folds into the next boarding row;
			// the walk off a dropped pin is not a transfer — it is the rider leaving home,
			// and it keeps its own row and its own "Walk 166 m · 2 min to Riverside" chip
			if (next && next.kind === "ride" && !leg.fromPoint) { pendingWalk = leg; return; }
			rows.push(`
				<div class="t">${fmtTime(leg.depMs)}</div>
				<div class="n"><span class="node" style="border-color:${PALETTE.ink2}"></span><span class="rail walk"></span></div>
				<div class="c">
					<div class="stop-name">${esc(legEndLabel(leg, "from"))}</div>
					${walkChipHtml(leg, false)}
					${exitNoteHtml(leg)}
					${leg.note && !leg.fromPoint && !leg.toPoint ? `<div class="stop-sub">${esc(leg.note)}</div>` : ""}
				</div>`);
		}
	});
	rows.push(`
		<div class="t">${fmtTime(j.arriveMs)}</div>
		<div class="n"><span class="node pin"></span></div>
		<div class="c"><div class="stop-name">${esc(j.toPoint ? (j.toName || "Dropped pin") : stationLabel(j.toStation, j.toPart))}</div></div>`);
	return `<div class="itin">${rows.join("")}</div>`;
}

/** A leg end's display name — a station (with its part) or a map point (feature 2). */
function legEndLabel(leg, which) {
	const point = which === "to" ? leg.toPoint : leg.fromPoint;
	if (point) return (which === "to" ? leg.toName : leg.fromName) || "Dropped pin";
	return which === "to" ? stationLabel(leg.toStation, leg.toPart) : stationLabel(leg.fromStation, leg.fromPart);
}

/** The scan's verdict on one exit, after its name in the station panel: badge + "lift" / "stairs only". */
function exitAccessHtml(e) {
	if (!e || !e.access) return "";
	if (e.access === "none") return ' <span class="st-exitacc">stairs only</span>';
	const badge = e.access === "all" ? ACCESS_IMG : ACCESS_IMG_OUTLINE;
	const title = e.access === "all" ? "Step-free to every platform" : "Step-free to some platforms";
	return ` <span class="st-exitacc" title="${title}${e.lift ? ", by lift" : ""}">${badge}${e.lift ? "lift" : ""}</span>`;
}

/** "Leave by Exit A1 · Main St" under a street walk that passes an Exit Marker (feature 11). */
function exitNoteHtml(leg) {
	if (!leg || !leg.exit) return "";
	const steps = leg.exit.legs ? stepsText(leg.exit.legs) : "";
	const stepsRow = steps ? `<div class="stop-sub steps">${esc(steps)}</div>` : "";
	if (leg.exit.opening) {
		const text = leg.exit.fare
			? (leg.exit.role === "enter" ? "Enter through fare control" : "Out through fare control")
			: (leg.exit.role === "enter" ? "Enter from the street" : "Out to the street");
		return `<div class="stop-sub exit-note">${esc(text)}</div>${stepsRow}`;
	}
	const verb = leg.exit.role === "enter" ? "Enter by" : "Leave by";
	const dest = leg.exit.destinations.length ? " · " + leg.exit.destinations.join(", ") : "";
	const note = `<div class="stop-sub exit-note"><span class="exit-badge">${esc(leg.exit.short)}</span>${esc(verb + " " + leg.exit.name + dest)}</div>`;
	// entering: exit first, then the way down; leaving: the way up, then the exit
	return leg.exit.role === "enter" ? note + stepsRow : stepsRow + note;
}

/** The scanned steps of a transfer inside a station (feature 12), under its chip. */
function transferStepsHtml(leg) {
	const steps = leg && leg.steps ? stepsText(leg.steps) : "";
	return steps ? `<div class="stop-sub steps">${esc(steps)}</div>` : "";
}

function walkChipHtml(leg, transfer) {
	const icon = leg.mode === "boat" ? "i-boat" : "i-walk";
	// a walk that starts or ends at a map point names where it lands — "Walk 240 m ·
	// 3 min to Museum" is the whole point of the leading/trailing leg
	const dest = leg.fromPoint || leg.toPoint ? legEndLabel(leg, "to") : "";
	const label = transfer
		? `Transfer · ${fmtMeters(leg.meters)} · ${fmtMin(leg.seconds)}`
		: dest
			? `Walk ${fmtMeters(leg.meters)} · ${fmtMin(leg.seconds)} to ${dest}`
			: `Walk ${fmtMeters(leg.meters)} · ${fmtMin(leg.seconds)}${leg.note ? " · " + leg.note : ""}`;
	return `<div class="tchip"><svg class="icon"><use href="#${icon}"/></svg>${esc(label)}${leg.accessible ? ACCESS_IMG : ""}</div>`;
}

function stationLabel(stationId, partId) {
	const st = state.stations.get(stationId);
	if (!st) return stationId || "";
	if (!partId) return st.display;
	const part = st.parts.find((p) => p.id === partId);
	const sub = part && (part.name || part.sub);
	return sub ? st.display + " · " + sub : st.display;
}

function selectOption(i) {
	state.plan.selectedIndex = i;
	const j = state.plan.journeys[i];
	if (j) selectJourney(j); else clearSelection();
	renderOptions();
}

/**
 * Fade the network and light the journey. Collects the ribbon ids (key|colour) the
 * journey rides, the station parts it touches, and its origin/destination anchors.
 */
function selectJourney(journey) {
	const ribbonKeys = new Set();
	const partIds = new Set();
	const routeIds = new Set();
	const walks = [];
	const fallbacks = [];
	const exitsUsed = new Set();
	let origin = null, dest = null, boardPlatform = null;

	const partOf = (platformId) => {
		const pl = state.platforms.get(platformId);
		return pl ? pl.partId : null;
	};
	const posOf = (platformId, partId) => {
		const pt = state.pointNodes.get(platformId);
		if (pt) return pt.xz;
		const pl = state.platforms.get(platformId);
		if (pl) return pl.xz;
		for (const st of state.stations.values()) {
			const part = st.parts.find((p) => p.id === partId);
			if (part) return [part.x, part.z];
		}
		return null;
	};

	for (const leg of journey.legs) {
		if (leg.kind === "ride") {
			// a through-running leg is aboard several routes: all of them belong to the
			// selection, or the map would fade out the very train the rider is on
			for (const rid of legRouteIds(leg)) if (state.routes.get(rid)) routeIds.add(rid);
			if (!boardPlatform) boardPlatform = leg.fromPlatform;
			// every schematic segment the ride's legs traverse, in this line's colour
			const covered = legSegmentIds(leg);
			for (const key of covered.ids) ribbonKeys.add(key);
			for (const fb of covered.fallbacks) fallbacks.push(fb);
			for (const pid of leg.stops || [leg.fromPlatform, leg.toPlatform]) {
				const p = partOf(pid);
				if (p) partIds.add(p);
			}
		} else {
			const a = posOf(leg.fromPlatform, leg.fromPart), b = posOf(leg.toPlatform, leg.toPart);
			const pa = partOf(leg.fromPlatform) || leg.fromPart, pb = partOf(leg.toPlatform) || leg.toPart;
			if (pa) partIds.add(pa);
			if (pb) partIds.add(pb);
			// only concourse-scale walks get a connector on the map; a cross-platform
			// change inside one part would just stipple the station glyph (the
			// itinerary's transfer chip already tells the rider about it)
			if (leg.exit) {
				const e = leg.exit.xz;
				exitsUsed.add(leg.exit.stationId + "|" + leg.exit.short + "|" + e[0] + "," + e[1]);
			}
			if (leg.exit && a && b) {
				// a street walk through an Exit Marker: the street half straight, the inside
				// half along the SCANNED path when the station has one (feature 12)
				const e = leg.exit.xz;
				const street = leg.exit.role === "enter" ? [a, e] : [e, b];
				walks.push({ ax: street[0][0], az: street[0][1], bx: street[1][0], bz: street[1][1],
					dist: Math.hypot(street[0][0] - street[1][0], street[0][1] - street[1][1]) });
				const path = leg.exit.path;
				if (path && path.length >= 2) {
					let total = 0;
					for (let k = 1; k < path.length; k++) total += Math.hypot(path[k][0] - path[k - 1][0], path[k][2] - path[k - 1][2]);
					for (let k = 1; k < path.length; k++) {
						walks.push({ ax: path[k - 1][0], az: path[k - 1][2], bx: path[k][0], bz: path[k][2],
							dist: total, noChip: k !== Math.ceil((path.length - 1) / 2) });
					}
				} else {
					const inner = leg.exit.role === "enter" ? [e, b] : [a, e];
					walks.push({ ax: inner[0][0], az: inner[0][1], bx: inner[1][0], bz: inner[1][1],
						dist: Math.hypot(inner[0][0] - inner[1][0], inner[0][1] - inner[1][1]) });
				}
			} else if (a && b && pa !== pb && dist(a, b) > 0.5) {
				walks.push({ ax: a[0], az: a[1], bx: b[0], bz: b[1], dist: leg.meters });
			}
		}
	}
	const firstLeg = journey.legs[0], lastLeg = journey.legs[journey.legs.length - 1];
	if (firstLeg) origin = posOf(firstLeg.fromPlatform, firstLeg.fromPart);
	if (lastLeg) dest = posOf(lastLeg.toPlatform, lastLeg.toPart);

	// the LINE colours this journey rides: everything else's trains come off the map
	// (feature 2), which also means a followed train on another line is let go
	const lineHexes = selectionLineHexes({ journey });

	state.selection = { kind: "journey", journey, ribbonKeys, partIds, routeIds, walks, fallbacks, origin, dest, boardPlatform, lineHexes, exitsUsed };
	if (state.follow) {
		const rec = state.vehicles.get(state.follow.vehicleId);
		if (!vehiclePassesSelection(rec, state.selection)) stopFollow("filtered");
	}
	invalidateStatic();
}

/**
 * The DRAWN segments one ride leg runs over, plus the straight fallbacks for stop pairs
 * that have no segment at all.
 *
 * Every stop pair maps to a (colour, part-pair) segment. A pair whose segment was
 * suppressed as an express lights the CHAIN underneath it instead (`coveredBy`), so a
 * rider on the express still sees a continuous highlighted line through the stations
 * the express skips.
 */
function legSegmentIds(leg) {
	// a through-running leg is several routes' worth of track under one boarding: light
	// each span with the same rule, then merge
	const spans = leg.spans && leg.spans.length > 1 ? leg.spans : null;
	if (spans) {
		const ids = [], fallbacks = [];
		for (const s of spans) {
			const r = legSegmentIds({ routeId: s.routeId, fromPlatform: s.fromPlatform, toPlatform: s.toPlatform });
			for (const id of r.ids) if (!ids.includes(id)) ids.push(id);
			fallbacks.push(...r.fallbacks);
		}
		return { ids, fallbacks };
	}
	const rt = state.routes.get(leg.routeId);
	if (!rt) return { ids: [], fallbacks: [] };
	const ids = [], fallbacks = [];
	const plats = rt.platforms || [];
	const fromIdx = plats.indexOf(leg.fromPlatform);
	const toIdx = plats.indexOf(leg.toPlatform);
	const lo = fromIdx >= 0 && toIdx >= 0 ? Math.min(fromIdx, toIdx) : 0;
	const hi = fromIdx >= 0 && toIdx >= 0 ? Math.max(fromIdx, toIdx) : plats.length - 1;
	for (let i = lo; i < hi; i++) {
		const lg = state.legs.get(rt.id + "|" + i);
		if (!lg) continue;
		const a = partOfPlatform(lg.from), b = partOfPlatform(lg.to);
		const seg = a && b && a !== b ? state.segByPair.get(rt.hex + "|" + pairKeyOf(a, b)) : null;
		if (seg && !seg.suppressed) { ids.push(seg.id); continue; }
		if (seg && seg.suppressed && seg.coveredBy.length) { ids.push(...seg.coveredBy); continue; }
		const pa = state.platforms.get(lg.from), pb = state.platforms.get(lg.to);
		if (pa && pb) fallbacks.push({ ax: pa.xz[0], az: pa.xz[1], bx: pb.xz[0], bz: pb.xz[1], hex: rt.hex });
	}
	return { ids, fallbacks };
}

/* ============================================================================
 * 11c. LINE VIEW (feature 4)
 * ==========================================================================
 * Clicking a ribbon, an interlining bullet or a station-panel bullet asks "what IS this
 * line?". The answer reuses the journey machinery wholesale — a selection with
 * `kind: "line"` fades the rest of the network exactly the same way — and replaces the
 * option list with a line card: bullets, frequency, per-service chips, and the stop list
 * in order with the express-skipped stops carrying the same open ring the map draws.
 */

/**
 * Everything the line card renders, as plain values.
 *
 * The stop ORDER comes from the line's DOMINANT route — the service calling at the most
 * stops, which on a local/express pair is always the local, i.e. the full stop list. Ride
 * times are that route's own leg durations, so they are the times a rider on the all-stops
 * service actually experiences.
 */
function lineViewData(hex) {
	const line = state.lines.get(hex);
	if (!line) return null;
	const routes = line.routeIds.map((id) => state.routes.get(id))
		.filter((rt) => rt && (!rt.hidden || state.prefs.showHidden) && (rt.platforms || []).length >= 2);
	if (!routes.length) return null;
	const dominant = routes.slice().sort((a, b) =>
		(b.platforms || []).length - (a.platforms || []).length || (a.id < b.id ? -1 : 1))[0];

	const headways = routes.map((r) => r.headwayMs || 0).filter((h) => h > 0);
	const headwayMs = headways.length ? Math.min(...headways) : 0;

	const names = [];
	for (const rt of routes) {
		const n = routeBase(rt.name);
		if (n && !names.includes(n)) names.push(n);
	}
	// per-service chips: one per distinct (bullet, destination), so "4 IN"/"4 OU" read as
	// two directions of one service rather than as two lines
	const services = [], seen = new Set();
	for (const rt of routes) {
		const s = {
			routeId: rt.id, label: routeServiceLabel(rt), name: routeBase(rt.name),
			dest: firstLang(rt.dest || routeDest(rt.name) || ""), headwayMs: rt.headwayMs || 0,
			stops: (rt.platforms || []).length,
		};
		const k = s.label + "|" + s.dest;
		if (seen.has(k)) continue;
		seen.add(k);
		services.push(s);
	}

	const plats = dominant.platforms || [];
	const stops = [];
	for (let i = 0; i < plats.length; i++) {
		const pl = state.platforms.get(plats[i]);
		if (!pl) continue;
		const st = state.stations.get(pl.stationId);
		const part = st && pl.partId ? st.parts.find((p) => p.id === pl.partId) : null;
		const lg = i < plats.length - 1 ? state.legs.get(dominant.id + "|" + i) : null;
		stops.push({
			stationId: pl.stationId, partId: pl.partId || null, platformId: pl.id,
			name: st ? st.display : (pl.name || pl.id),
			sub: part && (part.name || part.sub) ? (part.name || part.sub) : "",
			// the SAME classifier the map's open rings come from (feature 1)
			skip: state.stopMarks.get(pl.partId) === false,
			accessible: !!pl.accessible,
			rideSeconds: lg ? lg.seconds : 0,
		});
	}

	return {
		hex, labels: line.serviceLabels.slice(), names, headwayMs,
		everyMin: headwayMs ? Math.max(1, Math.round(headwayMs / 60000)) : 0,
		services, dominantRouteId: dominant.id, stops,
		strip: buildStripMap(hex, routes, dominant),
	};
}

/* ---- LINE STRIP MAP (Thomas, 2026-10-27: "a clean strip map generated from the line") ----
 * Rows = every station any service of the line calls at, merged into ONE order (the
 * dominant route's, with branch and short-turn stops slotted in beside their neighbours).
 * Columns = each distinct stopping pattern (local, express, short turn, branch), both
 * directions folded into one. A column carries a dot where its service calls, the bar
 * where it runs past, and a faint dotted bar across rows that are on ANOTHER branch. */
const STRIP_MAX_COLUMNS = 6;
const STRIP_SERVICE_WORDS = /\b(north|south|east|west|northbound|southbound|eastbound|westbound|inbound|outbound|in|out|up|down|to|nb|sb|eb|wb)\b/gi;

function routeStationSeq(rt) {
	const seq = [];
	for (const pid of rt.platforms || []) {
		const pl = state.platforms.get(pid);
		if (pl && pl.stationId && seq[seq.length - 1] !== pl.stationId) seq.push(pl.stationId);
	}
	return seq;
}

function buildStripMap(hex, routes, dominant) {
	const order = routeStationSeq(dominant);
	if (order.length < 2) return null;
	// orient every route along the dominant direction, then merge its stops into `order`
	const oriented = [];
	for (const rt of routes) {
		let seq = routeStationSeq(rt);
		if (seq.length < 2) continue;
		const pos = seq.map((id) => order.indexOf(id)).filter((i) => i >= 0);
		let up = 0;
		for (let i = 1; i < pos.length; i++) up += Math.sign(pos[i] - pos[i - 1]);
		if (up < 0 || (up === 0 && pos.length >= 2 && pos[0] > pos[pos.length - 1])) seq = seq.slice().reverse();
		const pending = [];
		let anchor = -1;
		for (const id of seq) {
			const at = order.indexOf(id);
			if (at >= 0) {
				if (pending.length) { order.splice(at, 0, ...pending); anchor = at + pending.length; pending.length = 0; }
				else anchor = at;
			} else if (anchor >= 0) {
				order.splice(++anchor, 0, id);
			} else {
				pending.push(id);
			}
		}
		if (pending.length) order.push(...pending);
		oriented.push({ rt, seq });
	}
	// one column per SERVICE (bullet + name, both directions folded): its calls are the
	// union of every member route's stops
	const rowOf = new Map(order.map((id, i) => [id, i]));
	const cols = [];
	for (const o of oriented) {
		const after = String(o.rt.name || "").split("||")[1] || "";
		const name = after.split("|")[0].replace(/\(.*?\)/g, " ").replace(STRIP_SERVICE_WORDS, " ")
			.replace(/\s+/g, " ").trim();
		const label = routeServiceLabel(o.rt);
		const key = label + "|" + name.toLowerCase();
		let col = cols.find((c) => c.key === key);
		if (!col) { col = { key, label, name, members: [], routeIds: [] }; cols.push(col); }
		col.members.push(o.seq);
		col.routeIds.push(o.rt.id);
	}
	for (const c of cols) {
		c.calls = new Set();
		for (const seq of c.members) for (const id of seq) c.calls.add(rowOf.get(id));
		const rows = [...c.calls].sort((a, b) => a - b);
		c.from = rows[0];
		c.to = rows[rows.length - 1];
		c.stops = c.calls.size;
		// a row between two consecutive calls is ON this service's path only when the
		// map routes it through there (the express/local covering chain); off-path for
		// the column only when every member that spans it is off-path there
		const offVotes = new Map(), spanVotes = new Map();
		for (const seq of c.members) {
			for (let i = 0; i + 1 < seq.length; i++) {
				const a = rowOf.get(seq[i]), b = rowOf.get(seq[i + 1]);
				const lo = Math.min(a, b), hi = Math.max(a, b);
				const passed = hi - lo >= 2 ? stationsPassedBetween(hex, seq[i], seq[i + 1]) : null;
				for (let r = lo + 1; r < hi; r++) {
					spanVotes.set(r, (spanVotes.get(r) || 0) + 1);
					if (!passed.has(order[r])) offVotes.set(r, (offVotes.get(r) || 0) + 1);
				}
			}
		}
		c.offPath = new Set();
		for (const [r, n] of spanVotes) if (!c.calls.has(r) && offVotes.get(r) === n) c.offPath.add(r);
	}
	// the two directions of one service are often separate, differently named routes
	// ("South" / "North 2"): same bullet + the very same stops = one column
	for (let i = 0; i < cols.length; i++) {
		for (let j = cols.length - 1; j > i; j--) {
			const a = cols[i], o = cols[j];
			if (a.label !== o.label || a.calls.size !== o.calls.size || [...o.calls].some((r) => !a.calls.has(r))) continue;
			// same stops under different names ("A" / "B") = one pattern: name neither
			if (!a.name || /^\d+$/.test(a.name)) a.name = o.name;
			else if (o.name && !/^\d+$/.test(o.name) && o.name.toLowerCase() !== a.name.toLowerCase()) a.name = "";
			for (const r of [...a.offPath]) if (!o.offPath.has(r)) a.offPath.delete(r);
			a.routeIds.push(...o.routeIds);
			cols.splice(j, 1);
		}
	}
	for (const c of cols) {
		if (/^\d+$/.test(c.name) || c.name.toLowerCase() === bulletText(c.label).toLowerCase()) c.name = "";
	}
	cols.sort((a, b) => b.stops - a.stops || compareServiceLabels(a.label, b.label));
	cols.splice(STRIP_MAX_COLUMNS);
	// running time down the dominant route, from its first stop
	const domSeq = routeStationSeq(dominant);
	const domFwd = domSeq[0] === order[0] || order.indexOf(domSeq[0]) <= order.indexOf(domSeq[domSeq.length - 1]);
	const times = new Map();
	{
		let t = 0;
		const plats = dominant.platforms || [];
		const idx = domFwd ? [...plats.keys()] : [...plats.keys()].reverse();
		let prev = -1;
		for (const k of idx) {
			if (prev >= 0) {
				const leg = dominant.durations && dominant.durations[Math.min(prev, k)];
				t += Number.isFinite(leg) ? leg / 1000 : 0;
			}
			prev = k;
			const pl = state.platforms.get(plats[k]);
			if (pl && !times.has(pl.stationId)) times.set(pl.stationId, t);
		}
	}
	const rows = order.map((id, r) => {
		const st = state.stations.get(id);
		const transfers = stationTransfers(id, hex);
		return {
			stationId: id, name: st ? st.display : "?", accessible: !!(st && st.accessible),
			transfers, interchange: transfers.length > 0,
			terminal: cols.some((c) => c.from === r || c.to === r),
			mins: times.has(id) ? Math.round(times.get(id) / 60) : null,
		};
	});
	return { rows, cols: cols.map((c) => ({ label: c.label, name: c.name, from: c.from, to: c.to,
		calls: c.calls, offPath: c.offPath, stops: c.stops })) };
}

/** Stations a line's drawn path runs through between two of its stops (express chains). */
function stationsPassedBetween(hex, stA, stB) {
	const out = new Set();
	const partsA = (state.stations.get(stA) || {}).parts || [], partsB = (state.stations.get(stB) || {}).parts || [];
	for (const pa of partsA) for (const pb of partsB) {
		const seg = state.segByPair.get(hex + "|" + pairKeyOf(pa.id, pb.id));
		if (!seg || !seg.suppressed) continue;
		for (const id of seg.coveredBy || []) {
			const cov = state.segByPair.get(id);
			if (!cov) continue;
			for (const part of [cov.partA, cov.partB]) {
				for (const st of state.stations.values()) if (st.parts.some((p) => p.id === part)) out.add(st.id);
			}
		}
	}
	return out;
}

/** The strip map as HTML (rows clickable like the old stop list). */
function stripMapHtml(d) {
	const sm = d.strip;
	if (!sm || !sm.rows.length) return "";
	const n = sm.cols.length;
	const legend = n > 1 ? `<div class="sm-legend">${sm.cols.map((c, i) => `
		<span class="sm-leg"><span class="sm-legcol">${i + 1}</span>${bulletHtml(c.label, d.hex, "xs")}<span>${
			esc(c.name || (c.stops === sm.rows.length ? "all stops" : c.stops + " stops"))}</span></span>`).join("")}</div>` : "";
	const head = n > 1 ? `<div class="sm-row sm-headrow"><div class="sm-cols">${sm.cols.map((c, i) =>
		`<span class="sm-col"><span class="sm-colno">${i + 1}</span></span>`).join("")}</div></div>` : "";
	const rows = sm.rows.map((row, r) => {
		const cells = sm.cols.map((c) => {
			const inSpan = r >= c.from && r <= c.to;
			if (!inSpan) return '<span class="sm-col"></span>';
			const off = c.offPath.has(r);
			const top = r > c.from ? `<span class="sm-bar t${off || c.offPath.has(r - 1) ? " off" : ""}"></span>` : "";
			const bot = r < c.to ? `<span class="sm-bar b${off || c.offPath.has(r + 1) ? " off" : ""}"></span>` : "";
			const dot = c.calls.has(r)
				? `<span class="sm-dot${row.interchange || row.terminal ? " big" : ""}"></span>`
				: off ? "" : '<span class="sm-pass"></span>';
			return `<span class="sm-col">${top}${bot}${dot}</span>`;
		}).join("");
		return `<div class="sm-row lv-stop" data-station="${esc(row.stationId)}">
			<div class="sm-cols">${cells}</div>
			<div class="sm-name${row.terminal ? " term" : ""}">${esc(row.name)}${row.accessible ? " " + ACCESS_IMG : ""}</div>
			<div class="sm-xfer">${row.transfers.map((t) => bulletHtml(t.label, t.hex, "xs")).join("")}</div>
			<div class="sm-time">${row.mins ? row.mins + " min" : ""}</div>
		</div>`;
	}).join("");
	return `<div class="sm" style="--lc:${d.hex}">${legend}${head}${rows}</div>`;
}

/** Open the line view: the line at full strength, everything else at PALETTE.dim. */
function selectLine(hex) {
	const data = lineViewData(hex);
	if (!data) return null;
	const ribbonKeys = new Set(), partIds = new Set(), routeIds = new Set();
	for (const seg of state.ribbons) {
		if (seg.hex !== hex) continue;
		ribbonKeys.add(seg.id);
		partIds.add(seg.partA);
		partIds.add(seg.partB);
	}
	// a station the line calls at whose segment was suppressed still belongs to the line
	for (const gl of state.glyphs) if (gl.colors.includes(hex)) partIds.add(gl.partId);
	for (const s of data.stops) if (s.partId) partIds.add(s.partId);
	const line = state.lines.get(hex);
	for (const id of (line && line.routeIds) || []) routeIds.add(id);

	state.selection = {
		kind: "line", hex, data, ribbonKeys, partIds, routeIds,
		walks: [], fallbacks: [], origin: null, dest: null, boardPlatform: null,
		lineHexes: new Set([String(hex).toLowerCase()]),
	};
	if (state.follow) {
		const rec = state.vehicles.get(state.follow.vehicleId);
		if (!vehiclePassesSelection(rec, state.selection)) stopFollow("filtered");
	}
	invalidateStatic();
	renderOptions();
	return state.selection;
}

function closeLineView() {
	if (state.selection && state.selection.kind === "line") clearSelection();
}

function lineCardHtml(d) {
	const bullets = (d.labels.length ? d.labels : [""])
		.map((l) => bulletHtml(l, d.hex)).join("");
	const chips = d.services.length > 1
		? `<div class="lv-services">${d.services.map((s) => `
			<span class="lv-svc">${bulletHtml(s.label, d.hex, "sm")}${
				s.dest ? "to " + esc(s.dest) : esc(s.name)}</span>`).join("")}</div>`
		: "";
	const stops = d.stops.map((s, i) => `
		<div class="lv-stop" data-station="${esc(s.stationId)}" data-part="${esc(s.partId || "")}">
			<div class="lv-mark">
				<span class="lv-dot${s.skip ? " open" : ""}" style="border-color:${d.hex}"></span>
				${i < d.stops.length - 1 ? `<span class="lv-rail" style="background:${d.hex}"></span>` : ""}
			</div>
			<div class="lv-body">
				<div class="lv-name">${esc(s.name)}${s.sub ? ` <span class="lv-sub">· ${esc(s.sub)}</span>` : ""}${
					s.accessible ? " " + ACCESS_IMG : ""}${s.skip ? ' <span class="lv-skip">local only</span>' : ""}</div>
				${s.rideSeconds ? `<div class="lv-ride">${esc(fmtMin(s.rideSeconds))}</div>` : ""}
			</div>
		</div>`).join("");
	return `
		<div class="lv">
			<div class="lv-head">
				<div class="lv-bullets">${bullets}</div>
				<div class="lv-title">
					<div class="lv-names">${esc(d.names.join(" · ") || "Line")}</div>
					<div class="lv-freq">${d.everyMin ? "every ~" + d.everyMin + " min" : "frequency not published"}</div>
				</div>
				<button class="lv-close" type="button" title="Back to the planner" aria-label="Back to the planner">×</button>
			</div>
			${d.strip ? "" : chips}
			<div class="lv-sectitle">${d.strip ? "Line map" : "Stops"}</div>
			${d.strip ? stripMapHtml(d) : `<div class="lv-stops">${stops}</div>`}
		</div>`;
}

function renderLineCard() {
	const sel = state.selection;
	if (!sel || sel.kind !== "line") return;
	const box = $("options");
	const hint = $("plannerHint");
	if (hint && hint.classList) hint.classList.add("hidden");
	const opts = $("liveOpts");
	if (opts) opts.textContent = (sel.data.stops.length || 0) + " STOP" + (sel.data.stops.length === 1 ? "" : "S");
	if (!box) return;
	box.innerHTML = lineCardHtml(sel.data);
	const close = box.querySelector ? box.querySelector(".lv-close") : null;
	if (close) close.onclick = () => closeLineView();
	for (const row of (box.querySelectorAll ? box.querySelectorAll(".lv-stop") : [])) {
		row.onclick = () => {
			const st = row.dataset ? row.dataset.station : "";
			const part = row.dataset && row.dataset.part ? row.dataset.part : null;
			if (st) openStationPanel(st, part);
		};
	}
}

function clearSelection() {
	if (!state.selection) return;
	const wasLine = state.selection.kind === "line";
	state.selection = null;
	// keep the panel honest: no journey is highlighted once the map selection goes.
	// Closing a LINE always rebuilds the panel too — the line card IS the option list
	// while it is open, so the planner has to be put back.
	if (state.plan.selectedIndex >= 0) {
		state.plan.selectedIndex = -1;
		renderOptions();
	} else if (wasLine) {
		renderOptions();
	}
	invalidateStatic();
}

/* live row ticker */
function tickLive() {
	const age = state.plan.updatedAt ? Math.round((now() - state.plan.updatedAt) / 1000) : 0;
	$("liveAge").textContent = "UPDATED " + age + "S AGO";
	const row = document.querySelector(".liverow");
	const off = state.status === "offline";
	const saved = !state.live && !!state.offlineSnap;
	row.classList.toggle("offline", off && !saved);
	row.classList.toggle("saved", saved);
	$("liveWord").textContent = saved ? "SAVED MAP" : off ? "OFFLINE" : state.status === "live" ? "LIVE" : "CONNECTING";
	// keep the "departs in N min" lines honest without a full re-render storm
	if (state.plan.journeys.length) {
		for (const el of document.querySelectorAll(".opt-live")) el.dataset.tick = age;
	}
	// the two floating overlays age on the same tick: the card's speed/next stop and the
	// station panel's countdowns (only its departure rows are rebuilt, not the panel)
	if (state.trainCard) renderTrainCard();
	if (state.stationPanel) refreshStationDepartures();
	// "Leave now" walks forward with the clock: replan on each minute boundary (the
	// planner memoises by minute bucket, so this costs one search a minute, not one
	// a second) and keep the rider's expanded option if nothing actually changed.
	if (state.plan.when.mode === "now" && state.plan.from && state.plan.to) {
		const bucket = Math.floor(now() / 60000);
		if (bucket !== state.plan.lastBucket) replan(true);
	}
	followLiveOrigin();
	tickTracking();          // live journey guidance (feature 6)
}

/**
 * "Plan from my location" tracks the rider (feature 3). Re-planning on every 4 Hz sample
 * would be pointless churn, so the origin only moves — and the search only re-runs — once
 * the rider is PLAYER_REPLAN_MOVE blocks from where the current plan was made.
 */
function followLiveOrigin() {
	const from = state.plan.from;
	if (!from || !from.live || !from.point) return false;
	const p = selfPlayerPos();
	if (!p) return false;
	if (Math.hypot(p.x - from.point[0], p.z - from.point[1]) < PLAYER_REPLAN_MOVE) return false;
	from.point = [p.x, p.z];
	from.y = p.y;
	replan(true);
	return true;
}

function setStatus(s) {
	if (state.status === s) return;
	state.status = s;
	// a live page that loses its server keeps everything on screen; say so, quietly
	if (s === "offline" && state.live) {
		showBanner(`Lost the connection to ${hostLabel()} — the map stays as it was and reconnects by itself.`, "info");
	} else if (s === "live" && state.bannerKind === "info") {
		hideBanner();
	}
	renderDataUi();
}
/** kind "info" = not an error (a saved map, a dropped connection); default = red. */
function showBanner(msg, kind) {
	const b = $("banner");
	b.textContent = msg;
	b.classList.remove("hidden");
	b.classList.toggle("info", kind === "info");
	state.bannerKind = kind === "info" ? "info" : "error";
}
function hideBanner() { $("banner").classList.add("hidden"); state.bannerKind = ""; }

function savePrefs() {
	try {
		localStorage.setItem(PREFS_KEY, JSON.stringify({
			showHidden: !!state.prefs.showHidden,
			dim: state.prefs.dim | 0,
			planPrefs: state.plan.prefs,
			theme: state.prefs.theme === "dark" ? "dark" : "light",
			lineScale: clamp(state.prefs.lineScale || 1, LINE_SCALE_MIN, LINE_SCALE_MAX),
			hiddenModes: (state.prefs.hiddenModes || []).slice(),
			basemap: state.prefs.basemap === "satellite" ? "satellite" : "schematic",
			showPlayers: state.prefs.showPlayers !== false,
			selfPlayer: String(state.prefs.selfPlayer || ""),
			walkSpeed: walkSpeed(),
			hideTrains: !!state.prefs.hideTrains,
			hideOtherPlayers: !!state.prefs.hideOtherPlayers,
			satBrightness: clamp(state.prefs.satBrightness || 1, SAT_BRIGHT_MIN, SAT_BRIGHT_MAX),
			labelScale: labelScale(),
			hideLabels: !!state.prefs.hideLabels,
			hidePlaces: !!state.prefs.hidePlaces,
			hideExits: !!state.prefs.hideExits,
			hideWalks: !!state.prefs.hideWalks,
			hideBullets: !!state.prefs.hideBullets,
			hideTerrain: !!state.prefs.hideTerrain,
			hideStreets: !!state.prefs.hideStreets,
			rawLines: !!state.prefs.rawLines,
			schematicLayout: !!state.prefs.schematicLayout,
			// the game pairing (section 10e): the token IS the identity, so it is the one
			// thing here worth keeping — nothing else about the player is stored
			navToken: navTokenValid(state.nav.token) ? state.nav.token : "",
			navPlayer: String(state.nav.player || ""),
			navLabel: String(state.nav.label || ""),
		}));
	} catch (e) { /* storage unavailable — prefs just don't persist */ }
}
function loadPrefs() {
	let p = null;
	try { p = JSON.parse(localStorage.getItem(PREFS_KEY)); } catch (e) { /* ignore */ }
	if (!p) return;
	state.prefs.showHidden = !!p.showHidden;
	state.prefs.dim = p.dim | 0;
	if (p.planPrefs) Object.assign(state.plan.prefs, p.planPrefs);
	state.prefs.theme = p.theme === "dark" ? "dark" : "light";
	state.prefs.lineScale = Number.isFinite(p.lineScale)
		? clamp(p.lineScale, LINE_SCALE_MIN, LINE_SCALE_MAX) : 1;
	state.prefs.hiddenModes = Array.isArray(p.hiddenModes) ? p.hiddenModes.filter((m) => typeof m === "string") : [];
	state.prefs.basemap = p.basemap === "satellite" ? "satellite" : "schematic";
	state.prefs.showPlayers = p.showPlayers !== false;
	// ?player= wins over the remembered name and rewrites it once the feed confirms it
	state.prefs.selfPlayer = PLAYER_PARAM || (typeof p.selfPlayer === "string" ? p.selfPlayer : "");
	state.prefs.walkSpeed = Number.isFinite(p.walkSpeed)
		? clamp(p.walkSpeed, WALK_SPEED_MIN, WALK_SPEED_MAX) : WALK_SPEED_DEFAULT;
	state.prefs.hideTrains = !!p.hideTrains;
	state.prefs.hideOtherPlayers = !!p.hideOtherPlayers;
	state.prefs.satBrightness = Number.isFinite(p.satBrightness)
		? clamp(p.satBrightness, SAT_BRIGHT_MIN, SAT_BRIGHT_MAX) : 1;
	state.prefs.labelScale = Number.isFinite(p.labelScale)
		? clamp(p.labelScale, LABEL_SCALE_MIN, LABEL_SCALE_MAX) : 1;
	state.prefs.hideLabels = !!p.hideLabels;
	for (const k of LAYER_PREFS) state.prefs[k] = !!p[k];
	state.prefs.rawLines = !!p.rawLines;
	state.prefs.schematicLayout = !!p.schematicLayout;
	// a malformed token is no token: it would only earn an "unknown token" round trip
	state.nav.token = navTokenValid(p.navToken) ? String(p.navToken) : "";
	state.nav.player = state.nav.token && typeof p.navPlayer === "string" ? p.navPlayer : "";
	state.nav.label = typeof p.navLabel === "string" ? p.navLabel : "";
	state.nav.online = null;
}

/* ---------------------------------------------------------------------------- 
 * 11a. settings menu (theme / line thickness / layers)
 * -------------------------------------------------------------------------- */

/** Human name for a transport mode, for the Layers list. */
function modeLabel(mode) {
	const known = { train: "Trains", boat: "Boats", airplane: "Planes", plane: "Planes", cable_car: "Cable cars" };
	if (known[mode]) return known[mode];
	const words = String(mode || "train").split(/[_\s-]+/).filter(Boolean)
		.map((w) => w.charAt(0).toUpperCase() + w.slice(1));
	const out = words.join(" ");
	return out ? (out.endsWith("s") ? out : out + "s") : "Other";
}

/**
 * Swap the canvas palette AND the DOM theme. The canvas cannot read CSS custom
 * properties, so the two live side by side: PALETTE here, :root[data-theme] in
 * map.css. The static layer is fully repainted, since every cached pixel is stale.
 */
function applyTheme(name) {
	const theme = name === "dark" ? "dark" : "light";
	state.prefs.theme = theme;
	PALETTE = THEMES[theme];
	const root = (typeof document !== "undefined" && (document.documentElement || document.body)) || null;
	if (root) {
		if (typeof root.setAttribute === "function") root.setAttribute("data-theme", theme);
		else if (root.dataset) root.dataset.theme = theme;
	}
	invalidateStatic();
	// the itinerary bakes two colours into its markup at render time
	if (state.plan.journeys.length) renderOptions();
	return PALETTE;
}

/** Layers list: switch one transport mode on or off and rebuild the geometry. */
function setModeVisible(mode, on) {
	const list = state.prefs.hiddenModes || (state.prefs.hiddenModes = []);
	const i = list.indexOf(mode);
	if (on && i >= 0) list.splice(i, 1);
	else if (!on && i < 0) list.push(mode);
	savePrefs();
	prepareGeometry();
}

function setLineScale(v) {
	state.prefs.lineScale = clamp(Number(v) || 1, LINE_SCALE_MIN, LINE_SCALE_MAX);
	savePrefs();
	invalidateStatic();
}

/** Basemap: the schematic paper ground, or the server's aerial scan (feature 5). */
function setBasemap(name) {
	const basemap = name === "satellite" ? "satellite" : "schematic";
	if (state.prefs.basemap === basemap) return basemap;
	state.prefs.basemap = basemap;
	savePrefs();
	invalidateStatic();
	maybeSatHint();
	return basemap;
}

function setPlayersVisible(on) {
	state.prefs.showPlayers = !!on;
	savePrefs();
}

/**
 * WALK SPEED. Every walk timing in the planner is derived from it, so a change is a
 * graph change: rebuild it, drop the memo (its keys do not mention the speed) and
 * re-plan, keeping the rider's expanded option when the answer comes back the same.
 */
function setWalkSpeed(v) {
	const next = clamp(Number(v) || WALK_SPEED_DEFAULT, WALK_SPEED_MIN, WALK_SPEED_MAX);
	if (next === state.prefs.walkSpeed) return next;
	state.prefs.walkSpeed = next;
	savePrefs();
	state.plan.graph = null;
	planMemo.graph = null;
	planMemo.entries.clear();
	replan(true);
	return next;
}

/** Layers: live vehicles off. Their hit targets go with them (hover, click, follow). */
function setTrainsHidden(on) {
	state.prefs.hideTrains = !!on;
	savePrefs();
	if (state.prefs.hideTrains) {
		closeTrainCard();
		stopFollow("filtered");
	}
	return state.prefs.hideTrains;
}

/** Layers: everybody except me. The self dot is never hidden by this. */
function setOtherPlayersHidden(on) {
	state.prefs.hideOtherPlayers = !!on;
	savePrefs();
	return state.prefs.hideOtherPlayers;
}

/** Satellite brightness: a multiplier over the THEME's own alpha, never a replacement. */
function setSatBrightness(v) {
	state.prefs.satBrightness = clamp(Number(v) || 1, SAT_BRIGHT_MIN, SAT_BRIGHT_MAX);
	savePrefs();
	if (satEnabled()) invalidateStatic();
	return state.prefs.satBrightness;
}

/** The alpha the satellite layer is actually drawn at. */
function satAlpha() {
	return clamp(PALETTE.satAlpha * clamp(Number(state.prefs.satBrightness) || 1, SAT_BRIGHT_MIN, SAT_BRIGHT_MAX), 0.05, 1);
}

function setLabelScale(v) {
	state.prefs.labelScale = clamp(Number(v) || 1, LABEL_SCALE_MIN, LABEL_SCALE_MAX);
	savePrefs();
	invalidateStatic();
	return state.prefs.labelScale;
}

function labelScale() {
	return clamp(Number(state.prefs.labelScale) || 1, LABEL_SCALE_MIN, LABEL_SCALE_MAX);
}

function setLabelsHidden(on) {
	state.prefs.hideLabels = !!on;
	savePrefs();
	invalidateStatic();
	return state.prefs.hideLabels;
}

/** "minecraft/the_nether" -> "The Nether"; "demo:overworld" -> "Overworld". */
function dimensionLabel(name, index) {
	const raw = String(name == null ? "" : name);
	const tail = raw.split(/[/:]/).filter(Boolean).pop() || "";
	const out = tail.replace(/_+/g, " ").trim()
		.split(/\s+/).filter(Boolean)
		.map((w) => w.charAt(0).toUpperCase() + w.slice(1))
		.join(" ");
	return out || ("Dimension " + ((index | 0) + 1));
}

/**
 * The dimension row: only worth showing when the server actually has more than one.
 * Switching goes through the ordinary loadDimension() flow, which drops the vehicles,
 * the selection and any live tracking before it fetches.
 */
function syncDimUi() {
	const row = $("dimRow"), sel = $("dimSel");
	const many = (state.dims || []).length > 1;
	if (row && row.classList) row.classList.toggle("hidden", !many);
	if (!sel) return;
	const html = (state.dims || []).map((d, i) =>
		`<option value="${i}"${i === state.dim ? " selected" : ""}>${esc(dimensionLabel(d, i))}</option>`).join("");
	if (sel.innerHTML !== html) sel.innerHTML = html;
	sel.value = String(state.dim);
}

/** One checkbox per mode the network actually contains, plus the players layer. */
function renderLayerList() {
	const box = $("layerList");
	if (!box) return;
	const modes = modesPresent();
	const modeRows = modes.map((m) => `
		<label class="layer"><input type="checkbox" data-mode="${esc(m)}"${modeVisible(m) ? " checked" : ""}>
		<span>${esc(modeLabel(m))}</span></label>`).join("")
		|| '<div class="set-hint">No routes loaded yet.</div>';
	const row = (key, label, on) => `
		<label class="layer"><input type="checkbox" data-layer="${key}"${on ? " checked" : ""}>
		<span>${label}</span></label>`;
	const p = state.prefs;
	box.innerHTML = modeRows
		+ '<div class="layer-sub">Show on the map</div>'
		+ row("trains", "Live trains", !p.hideTrains)
		+ row("players", "Players", p.showPlayers !== false)
		+ row("others", "Other players", !p.hideOtherPlayers)
		+ row("hideLabels", "Station names", !p.hideLabels)
		+ row("hideBullets", "Line bullets", !p.hideBullets)
		+ row("hideWalks", "Transfer walks", !p.hideWalks)
		+ row("hideExits", "Station exits", !p.hideExits)
		+ row("hidePlaces", "Places & districts", !p.hidePlaces)
		+ row("hideTerrain", "Terrain (water, woods)", !p.hideTerrain)
		+ row("hideStreets", "Streets & neighbourhoods", !p.hideStreets)
		+ '<div class="layer-sub">Drawing</div>'
		+ row("straighten", "Straighten lines", !p.rawLines)
		+ (typeof window !== "undefined" && window.Schematic
			? row("schematic", "Schematic layout", !!p.schematicLayout) : "");
	for (const el of box.querySelectorAll("input[type=checkbox]")) {
		el.onchange = () => {
			const layer = el.dataset ? el.dataset.layer : "";
			const on = !!el.checked;
			if (layer === "players") setPlayersVisible(on);
			else if (layer === "trains") setTrainsHidden(!on);
			else if (layer === "others") setOtherPlayersHidden(!on);
			else if (layer === "hideLabels") setLabelsHidden(!on);
			else if (layer === "straighten") setStraightenLines(on);
			else if (layer === "schematic") setSchematicLayout(on);
			else if (layer && LAYER_PREFS.includes(layer)) setLayerHidden(layer, !on);
			else setModeVisible(el.dataset.mode, on);
		};
	}
}

/** "Straighten lines": ribbons at 45-degree angles (on), or along the averaged track. */
function setStraightenLines(on) {
	state.prefs.rawLines = !on;
	savePrefs();
	prepareGeometry();
	return !state.prefs.rawLines;
}

/** "Schematic layout": stations move to a tidy diagram with smooth curves (section 5b-v). */
function setSchematicLayout(on) {
	state.prefs.schematicLayout = !!on;
	savePrefs();
	prepareGeometry();
	frame();
	return state.prefs.schematicLayout;
}

function setLayerHidden(key, on) {
	if (!LAYER_PREFS.includes(key)) return false;
	state.prefs[key] = !!on;
	savePrefs();
	invalidateStatic();
	return state.prefs[key];
}

function syncSettingsUi() {
	for (const b of document.querySelectorAll("#themeSeg button")) {
		b.classList.toggle("on", b.dataset.theme === state.prefs.theme);
	}
	for (const b of document.querySelectorAll("#basemapSeg button")) {
		b.classList.toggle("on", b.dataset.basemap === state.prefs.basemap);
	}
	const sl = $("lineScale");
	if (sl) sl.value = String(state.prefs.lineScale || 1);
	const out = $("lineScaleOut");
	if (out) out.textContent = (state.prefs.lineScale || 1).toFixed(2).replace(/0$/, "") + "x";

	const ws = $("walkSpeed");
	if (ws) ws.value = String(walkSpeed());
	const wsOut = $("walkSpeedOut");
	if (wsOut) wsOut.textContent = walkSpeed().toFixed(1) + " m/s";

	const sb = $("satBright");
	if (sb) sb.value = String(state.prefs.satBrightness || 1);
	const sbOut = $("satBrightOut");
	if (sbOut) sbOut.textContent = Math.round((state.prefs.satBrightness || 1) * 100) + "%";

	const ls = $("labelScale");
	if (ls) ls.value = String(labelScale());
	const lsOut = $("labelScaleOut");
	if (lsOut) lsOut.textContent = labelScale().toFixed(2).replace(/0$/, "") + "x";

	syncDimUi();
}

function initSettings() {
	applyTheme(state.prefs.theme);
	const panel = $("settings"), btn = $("gearBtn");
	const open = (on) => { if (panel && panel.classList) panel.classList.toggle("hidden", !on); };
	if (btn) btn.onclick = (e) => {
		if (e && e.stopPropagation) e.stopPropagation();
		open(panel && panel.classList ? panel.classList.contains("hidden") : true);
	};
	document.addEventListener("click", (e) => {
		if (!panel || !panel.contains || panel.contains(e.target) || e.target === btn) return;
		if (btn && btn.contains && btn.contains(e.target)) return;
		open(false);
	});
	for (const b of document.querySelectorAll("#themeSeg button")) {
		b.onclick = () => { applyTheme(b.dataset.theme); savePrefs(); syncSettingsUi(); };
	}
	for (const b of document.querySelectorAll("#basemapSeg button")) {
		b.onclick = () => { setBasemap(b.dataset.basemap); syncSettingsUi(); };
	}
	const self = $("selfSel");
	if (self) {
		self.onchange = () => {
			state.selfManual = true;
			state.prefs.selfPlayer = self.value || "";
			savePrefs();
			resolveSelfPlayer();
			syncSelfUi();
			renderOptions();
		};
	}
	const dim = $("dimSel");
	if (dim) {
		dim.onchange = () => {
			const n = parseInt(dim.value, 10);
			if (!Number.isFinite(n) || n === state.dim) return;
			if (DEMO) { syncDimUi(); return; }        // the demo city is one world
			loadDimension(n).catch(() => {
				navShowToast("That world is not in the saved map", "err");
				syncDimUi();
			});
		};
	}
	const slider = (id, min, max, step, apply) => {
		const el = $(id);
		if (!el) return;
		el.min = String(min);
		el.max = String(max);
		el.step = String(step);
		el.oninput = () => { apply(el.value); syncSettingsUi(); };
	};
	slider("lineScale", LINE_SCALE_MIN, LINE_SCALE_MAX, 0.05, setLineScale);
	slider("walkSpeed", WALK_SPEED_MIN, WALK_SPEED_MAX, 0.1, setWalkSpeed);
	slider("satBright", SAT_BRIGHT_MIN, SAT_BRIGHT_MAX, 0.05, setSatBrightness);
	slider("labelScale", LABEL_SCALE_MIN, LABEL_SCALE_MAX, 0.05, setLabelScale);
	syncSettingsUi();
	renderLayerList();
}

/* ============================================================================
 * 12. PLANNER — routing graph (12), departure model (12a), journey search (12b)
 * ========================================================================== */

/**
 * Build the routing graph from the loaded network + mapdata.
 *
 * Returns:
 *   {
 *     nodes:        Map platformId -> {
 *                       id, stationId, partId, name, stationName,
 *                       xz:[x,z], accessible:boolean, routeIds:[routeId]
 *                   },
 *     rideEdges:    [{ from, to, routeId, routeName, routeNumber, color, mode,
 *                      legKey, seconds, headwaySeconds, meters, accessible }],
 *     transferEdges:[{ from, to, meters, seconds, walk:true, accessible,
 *                      sameStation:boolean, samePart:boolean }],
 *     byStation:    Map stationId -> [platformId],
 *     adjacency:    Map platformId -> { rides:[rideEdge], transfers:[transferEdge] },
 *     stations:     Map stationId -> station record (display, parts, accessible…)
 *   }
 *
 * Ride edges come straight from mapdata legs (one edge per consecutive platform pair
 * per route), with `seconds` resolved by legSeconds() and `headwaySeconds` from the
 * route's headwayMs. Transfer edges come from each station's platformDistances at
 * walkSpeed() (the rider's own setting, 4.3 m/s by default) plus a WALK_BUFFER_S (30 s)
 * buffer; when platformDistances is
 * missing or truncated, part centroids supply the distance instead. `accessible` on a
 * transfer means BOTH endpoints are step-free.
 */
function buildGraph() {
	const nodes = new Map();
	const byStation = new Map();
	for (const pl of state.platforms.values()) {
		const st = state.stations.get(pl.stationId);
		nodes.set(pl.id, {
			id: pl.id, stationId: pl.stationId, partId: pl.partId,
			name: pl.name, stationName: st ? st.display : "",
			xz: pl.xz, y: pl.y || 0, accessible: !!pl.accessible, routeIds: pl.routeIds.slice(),
		});
		if (!byStation.has(pl.stationId)) byStation.set(pl.stationId, []);
		byStation.get(pl.stationId).push(pl.id);
	}

	const rideEdges = [];
	for (const rt of state.routes.values()) {
		if (rt.hidden && !state.prefs.showHidden) continue;
		const plats = rt.platforms || [];
		for (let i = 0; i < plats.length - 1; i++) {
			const leg = state.legs.get(rt.id + "|" + i);
			if (!leg) continue;
			const a = nodes.get(leg.from), b = nodes.get(leg.to);
			if (!a || !b) continue;
			rideEdges.push({
				from: leg.from, to: leg.to, routeId: rt.id, routeName: rt.display,
				routeNumber: rt.number, color: rt.hex, mode: rt.mode || "train",
				legKey: rt.id + "|" + i, seconds: leg.seconds,
				headwaySeconds: (rt.headwayMs || 0) / 1000,
				meters: leg.meters, accessible: a.accessible && b.accessible,
			});
		}
	}

	const transferEdges = [];
	const pushTransfer = (aId, bId, meters, street) => {
		const a = nodes.get(aId), b = nodes.get(bId);
		if (!a || !b || aId === bId) return;
		transferEdges.push({
			from: aId, to: bId, meters,
			seconds: walkSeconds(meters),
			walk: true, accessible: a.accessible && b.accessible,
			sameStation: a.stationId === b.stationId, samePart: a.partId === b.partId,
			street: !!street,
		});
	};
	for (const st of state.stations.values()) {
		const seen = new Set();
		// a SCANNED station knows its real walks (stairs, gates, lifts) between platforms
		if (st.layout) {
			const ids = byStation.get(st.id) || [];
			for (let i = 0; i < ids.length; i++) for (let j = 0; j < ids.length; j++) {
				if (i === j) continue;
				const link = layoutLink(st, "platform:" + ids[i], "platform:" + ids[j]);
				if (!link) continue;
				const a = nodes.get(ids[i]), b = nodes.get(ids[j]);
				if (!a || !b) continue;
				const base = { from: ids[i], to: ids[j], walk: true, sameStation: true, samePart: a.partId === b.partId, street: false };
				transferEdges.push({ ...base, meters: link.meters, seconds: walkSeconds(link.meters) + link.extraSeconds,
					extraSeconds: link.extraSeconds, accessible: a.accessible && b.accessible && link.stepFree, legs: link.legs });
				if (link.alt) {
					transferEdges.push({ ...base, meters: link.alt.meters, seconds: walkSeconds(link.alt.meters) + link.alt.extraSeconds,
						extraSeconds: link.alt.extraSeconds, accessible: a.accessible && b.accessible, legs: link.alt.legs });
				}
				seen.add(ids[i] + ">" + ids[j]);
			}
		}
		for (const d of st.platformDistances || []) {
			if (seen.has(d.a + ">" + d.b)) continue;
			pushTransfer(d.a, d.b, d.dist);
			pushTransfer(d.b, d.a, d.dist);
			seen.add(d.a + ">" + d.b);
			seen.add(d.b + ">" + d.a);
		}
		// missing or truncated table: fall back to straight-line platform distances
		if (!(st.platformDistances || []).length || st.platformDistancesTruncated) {
			const ids = byStation.get(st.id) || [];
			for (let i = 0; i < ids.length; i++) for (let j = i + 1; j < ids.length; j++) {
				if (seen.has(ids[i] + ">" + ids[j])) continue;
				const a = nodes.get(ids[i]), b = nodes.get(ids[j]);
				if (!a || !b) continue;
				const m = dist(a.xz, b.xz);
				pushTransfer(ids[i], ids[j], m);
				pushTransfer(ids[j], ids[i], m);
			}
		}
	}

	// CROSS-STREET TRANSFERS (feature 2): the same pairs the map draws as dotted
	// connectors, computed once with the geometry (see streetTransferPairs).
	for (const pair of streetTransferPairs()) {
		pushTransfer(pair.a, pair.b, pair.meters, true);
		pushTransfer(pair.b, pair.a, pair.meters, true);
	}

	const adjacency = new Map();
	const adj = (id) => {
		let a = adjacency.get(id);
		if (!a) { a = { rides: [], transfers: [] }; adjacency.set(id, a); }
		return a;
	};
	for (const e of rideEdges) adj(e.from).rides.push(e);
	for (const e of transferEdges) adj(e.from).transfers.push(e);

	/* THROUGH RUNNING (feature 7). "platform|fromRouteId" -> Set(toRouteId): a train of
	 * `from` standing at `platform` carries on as `to`. Only pairs whose routes are both
	 * in the graph count — a through run onto a hidden depot move is not a service a
	 * rider can stay aboard for. */
	const through = new Map();
	const routeInGraph = new Set(rideEdges.map((e) => e.routeId));
	for (const t of state.throughRuns || []) {
		if (!nodes.has(t.platform) || !routeInGraph.has(t.from) || !routeInGraph.has(t.to)) continue;
		const key = t.platform + "|" + t.from;
		let set = through.get(key);
		if (!set) { set = new Set(); through.set(key, set); }
		set.add(t.to);
	}

	return { nodes, rideEdges, transferEdges, byStation, adjacency, through, stations: state.stations };
}

/* ----------------------------------------------------------------------------
 * 12-b. POINT-TO-POINT (feature 2) — an arbitrary map point as an endpoint
 * --------------------------------------------------------------------------
 * A dropped pin (or the rider's live position) becomes a virtual graph node joined by
 * WALK edges to the platforms of its nearest stations. The graph is NOT mutated: the
 * search gets a shallow overlay that shares every untouched Map entry, so the cached
 * base graph (the station panel, the memoised station-to-station queries) stays clean
 * and a re-plan after the rider moves 32 blocks costs one small overlay, not a rebuild.
 * ------------------------------------------------------------------------- */

/** 3D walk distance: a stairs-only interchange is not a 0 m walk. */
function walkDistance3(a, b) {
	const dy = Number.isFinite(a.y) && Number.isFinite(b.y) ? a.y - b.y : 0;
	return Math.hypot(a.xz[0] - b.xz[0], a.xz[1] - b.xz[1], dy);
}

/** The rider's walking speed in m/s (settings slider, clamped, never 0). */
function walkSpeed() {
	const v = Number(state.prefs.walkSpeed);
	return Number.isFinite(v) ? clamp(v, WALK_SPEED_MIN, WALK_SPEED_MAX) : WALK_SPEED_DEFAULT;
}

/** Seconds a walk of `meters` takes: the same rule every transfer edge already uses. */
function walkSeconds(meters) { return meters / walkSpeed() + WALK_BUFFER_S; }

/**
 * The stations a point can reach on foot: nearest first, at most POINT_WALK_STATIONS of
 * them, none further than POINT_WALK_RADIUS. Distance to a station is the distance to
 * its closest platform.
 */
function stationsNearPoint(graph, point) {
	const out = [];
	for (const [stationId, ids] of graph.byStation) {
		let best = null;
		for (const id of ids) {
			const n = graph.nodes.get(id);
			if (!n) continue;
			const walk = streetToPlatform(point, stationId, n);
			if (!best || walk.meters < best.meters) best = { stationId, platformId: id, meters: walk.meters, exit: walk.exit };
		}
		if (best && best.meters <= POINT_WALK_RADIUS) out.push(best);
	}
	out.sort((a, b) => a.meters - b.meters || (a.stationId < b.stationId ? -1 : 1));
	return out.slice(0, POINT_WALK_STATIONS);
}

/**
 * The walk between a street point and a platform (feature 11). A station with pinned
 * exits (Exit Marker blocks) is entered and left THROUGH one of them — the one that
 * makes the whole walk shortest — instead of in a straight line through its walls; a
 * station with none keeps the straight line. Returns `{meters, exit|null}`.
 */
function streetToPlatform(point, stationId, node, stepFreeOnly) {
	const st = state.stations.get(stationId);
	const exits = st && st.exitPoints;
	if (!exits || !exits.length) return { meters: walkDistance3(point, node), exit: null, extraSeconds: 0, stepFree: true, legs: null };
	let best = null;
	for (const e of exits) {
		const outside = walkDistance3(point, e);
		// inside the station: the SCANNED walk from this exit to this platform when there
		// is one (feature 12), else the straight line
		let link = e.anchor ? layoutLink(st, e.anchor, "platform:" + node.id) : null;
		if (link && stepFreeOnly && !link.stepFree) link = link.alt;
		if (e.anchor && st.layout && !link) continue;      // scanned, and no way through from here
		const inside = link ? link.meters : walkDistance3(e, node);
		const extra = link ? link.extraSeconds : 0;
		const cost = outside + inside + extra * walkSpeed();
		if (!best || cost < best.cost) {
			best = { cost, meters: outside + inside, extraSeconds: extra, exit: e,
				stepFree: link ? link.stepFree : true, legs: link ? link.legs : null, path: link ? link.path : null };
		}
	}
	return best || { meters: walkDistance3(point, node), exit: null, extraSeconds: 0, stepFree: true, legs: null };
}

/**
 * Overlay `points` ({id, xz, y, label}) onto a graph.
 *
 * @returns {{graph, added:[pointId], reach:Map(pointId -> [{stationId, platformId, meters}])}}
 *          `graph` is the overlay (share-everything, copy-on-write); a point with no
 *          station in range is simply absent from `added`, which is what the empty
 *          state ("no stations within walking range") keys off.
 */
function injectPointNodes(graph, points) {
	const list = (points || []).filter(Boolean);
	if (!list.length) return { graph, added: [], reach: new Map() };
	const nodes = new Map(graph.nodes);
	const byStation = new Map(graph.byStation);
	const adjacency = new Map(graph.adjacency);
	const added = [], reach = new Map();
	const adjOf = (id) => {
		let a = adjacency.get(id);
		// copy-on-write: never push into the base graph's own arrays
		const fresh = { rides: a ? a.rides : [], transfers: a ? a.transfers.slice() : [] };
		adjacency.set(id, fresh);
		return fresh;
	};

	for (const pt of list) {
		const near = stationsNearPoint(graph, pt);
		reach.set(pt.id, near);
		if (!near.length) continue;
		const node = {
			id: pt.id, stationId: pt.id, partId: null, name: pt.label || "Map point",
			stationName: pt.label || "Map point", xz: pt.xz.slice(),
			y: pt.y, accessible: true, routeIds: [], point: true,
		};
		nodes.set(pt.id, node);
		byStation.set(pt.id, [pt.id]);
		const mine = adjOf(pt.id);
		for (const hit of near) {
			for (const platformId of graph.byStation.get(hit.stationId) || []) {
				const n = graph.nodes.get(platformId);
				if (!n) continue;
				// the fastest walk, and — when it takes stairs — the step-free one as its own edge,
				// so a step-free plan still finds a way in (feature 12)
				const walks = [streetToPlatform(pt, hit.stationId, n, false)];
				if (!walks[0].stepFree) {
					const sf = streetToPlatform(pt, hit.stationId, n, true);
					if (sf && sf.stepFree && sf.exit) walks.push(sf);
				}
				for (const walk of walks) {
					const meters = walk.meters;
					const exitFor = (reverse) => walk.exit ? {
						...walk.exit, stationId: hit.stationId,
						legs: walk.legs ? (reverse ? reverseLegs(walk.legs) : walk.legs.slice()) : null,
						path: walk.path ? (reverse ? walk.path.slice().reverse() : walk.path.slice()) : null,
					} : null;
					const edge = {
						from: pt.id, to: platformId, meters, seconds: walkSeconds(meters) + (walk.extraSeconds || 0),
						extraSeconds: walk.extraSeconds || 0,
						walk: true, accessible: !!n.accessible && walk.stepFree !== false, sameStation: false, samePart: false,
						point: true, exit: exitFor(false),
					};
					mine.transfers.push(edge);
					adjOf(platformId).transfers.push({ ...edge, from: platformId, to: pt.id, exit: exitFor(true) });
				}
			}
		}
		added.push(pt.id);
	}

	const overlay = {
		nodes, byStation, adjacency,
		rideEdges: graph.rideEdges, transferEdges: graph.transferEdges,
		through: graph.through,
		stations: graph.stations, _routeSeq: graph._routeSeq, _base: graph,
	};
	// routeSequence() memoises on the object it is handed; share the base's cache so the
	// overlay never rebuilds it (and writes back, so the first build is not wasted)
	if (!graph._routeSeq) {
		Object.defineProperty(overlay, "_routeSeq", {
			get() { return graph._routeSeq; },
			set(v) { graph._routeSeq = v; },
			configurable: true,
		});
	}
	return { graph: overlay, added, reach };
}

/* ----------------------------------------------------------------------------
 * 12a. departure model — when does the next service leave this platform?
 * -------------------------------------------------------------------------- */

/** Deterministic 32-bit FNV-1a. Gives every (route, platform) a stable phase. */
function hash32(s) {
	let h = 0x811c9dc5;
	for (let i = 0; i < s.length; i++) { h ^= s.charCodeAt(i); h = Math.imul(h, 0x01000193); }
	return h >>> 0;
}

/**
 * SCHEDULE APPROXIMATION. MTR gives us a headway but no timetable, so a route with
 * headway H is modelled as "the next train leaves `H x phase` from now", where phase
 * is a stable pseudo-random number derived from hash(routeId|platformId). Two
 * consequences we want: options never all depart at t+0 (which would make every
 * transfer look free), and the same query always gets the same answer. The band keeps
 * the wait off both extremes — a phase of 0 would be a train permanently waiting at
 * the platform, a phase of 1 the worst case on every single leg.
 * Because the wait is a constant offset it is also FIFO (a later arrival can never
 * catch an earlier train), which is what makes the label-correcting search correct.
 */
const SCHEDULE_PHASE_MIN = 0.15;
const SCHEDULE_PHASE_MAX = 0.85;
/** No headway at all (one-off / depot moves): a flat expected wait, flagged estimated. */
const UNKNOWN_HEADWAY_WAIT_S = 300;

/**
 * Per-route platform sequence + leg times, cached on the graph object. `legs[i]` runs
 * from `platforms[i]` to `platforms[i + 1]`; a route whose mapdata dropped a leg leaves
 * a hole, which the live walk-forward below treats as "cannot estimate".
 */
function routeSequence(graph, routeId) {
	let idx = graph._routeSeq;
	if (!idx) {
		idx = graph._routeSeq = new Map();
		for (const e of graph.rideEdges) {
			let s = idx.get(e.routeId);
			if (!s) {
				s = { platforms: [], platformIndex: new Map(), legs: [], headwaySeconds: e.headwaySeconds || 0 };
				idx.set(e.routeId, s);
			}
			const i = parseInt(String(e.legKey).split("|").pop(), 10);
			s.legs[Number.isFinite(i) ? i : s.legs.length] = e;
		}
		for (const s of idx.values()) {
			for (let i = 0; i < s.legs.length; i++) {
				if (!s.legs[i]) continue;
				s.platforms[i] = s.legs[i].from;
				s.platforms[i + 1] = s.legs[i].to;
			}
			for (let i = 0; i < s.platforms.length; i++) {
				if (s.platforms[i] && !s.platformIndex.has(s.platforms[i])) s.platformIndex.set(s.platforms[i], i);
			}
		}
	}
	return idx.get(routeId) || null;
}

function platformDwellSeconds(platformId) {
	const pl = state.platforms.get(platformId);
	return pl && pl.dwellMs > 0 ? pl.dwellMs / 1000 : 0;
}

/**
 * Next departure of `routeId` from `platformId` at or after `afterMs`, in three tiers:
 *
 *   LIVE      a streamed vehicle on that route whose next stop (`nPlat`) is at or
 *             before our platform in the route's stop list. Its arrival is the tail of
 *             the leg it is currently on — `(1 - pFrac)` of that leg's ride time — plus
 *             every whole leg and every dwell between there and us; its departure is
 *             that arrival plus our own platform's dwell.
 *   SCHEDULE  no live train: headway x a stable phase (see above).
 *   ESTIMATED no headway either: a flat 5-minute wait.
 *
 * @returns {{departMs:number, live:boolean, vehicleId:(string|null), estimated:boolean}}
 */
function nextDeparture(graph, platformId, routeId, afterMs) {
	const seq = routeSequence(graph, routeId);
	const target = seq ? seq.platformIndex.get(platformId) : undefined;

	if (seq && target !== undefined) {
		let best = null;
		const base = now();
		for (const [vid, rec] of state.vehicles) {
			if (!rec.route || rec.route.id !== routeId) continue;
			const d = rec.data || {};
			// where the vehicle is heading: nPlat, or the stop after pPlat
			let ni = d.nPlat ? seq.platformIndex.get(d.nPlat) : undefined;
			if (ni === undefined && d.pPlat && seq.platformIndex.has(d.pPlat)) ni = seq.platformIndex.get(d.pPlat) + 1;
			if (ni === undefined || ni > target) continue;      // unknown, or already past us
			const frac = clamp(typeof d.pFrac === "number" ? d.pFrac : 0, 0, 1);
			let secs = ni >= 1 && seq.legs[ni - 1] ? seq.legs[ni - 1].seconds * (1 - frac) : 0;
			let broken = false;
			for (let i = ni; i < target; i++) {
				if (!seq.legs[i]) { broken = true; break; }
				secs += seq.legs[i].seconds + platformDwellSeconds(seq.platforms[i]);
			}
			if (broken) continue;
			const departMs = base + (secs + platformDwellSeconds(platformId)) * 1000;
			if (departMs >= afterMs && (!best || departMs < best.departMs)) {
				best = { departMs, live: true, vehicleId: vid, estimated: false };
			}
		}
		if (best) return best;
	}

	const headway = seq ? seq.headwaySeconds : 0;
	if (headway > 0) {
		const phase = SCHEDULE_PHASE_MIN + (SCHEDULE_PHASE_MAX - SCHEDULE_PHASE_MIN)
			* (hash32(routeId + "|" + platformId) / 4294967296);
		return { departMs: afterMs + headway * phase * 1000, live: false, vehicleId: null, estimated: false };
	}
	return { departMs: afterMs + UNKNOWN_HEADWAY_WAIT_S * 1000, live: false, vehicleId: null, estimated: true };
}

/* ----------------------------------------------------------------------------
 * 12b. journey planner — time-dependent multi-criteria label-correcting search
 * -------------------------------------------------------------------------- */

/** Pareto labels kept per (platform, route-aboard) state. */
const PARETO_CAP = 8;
/** Stop expanding anything that already arrives this long after the best known arrival. */
const PLAN_SLACK_MS = 45 * 60000;
/**
 * Hard safety valve. The search is O(labels x edges) and the pareto cap already bounds
 * labels at roughly PARETO_CAP x (platforms + route-stops) — a few hundred platforms
 * comes to ~16 k — so this only ever fires on a pathological network.
 */
const PLAN_LABEL_CAP = 60000;
const PLAN_MAX_OPTIONS = 4;
/** Query cache, keyed by from/to/parts/prefs/minute — see planJourneys(). */
const planMemo = { graph: null, entries: new Map() };

const heapPush = (h, item) => {
	h.push(item);
	let i = h.length - 1;
	while (i > 0) {
		const p = (i - 1) >> 1;
		if (h[p].arrMs <= h[i].arrMs) break;
		const t = h[p]; h[p] = h[i]; h[i] = t;
		i = p;
	}
};
const heapPop = (h) => {
	const top = h[0], last = h.pop();
	if (!h.length) return top;
	h[0] = last;
	let i = 0;
	for (;;) {
		const l = i * 2 + 1, r = l + 1;
		let m = i;
		if (l < h.length && h[l].arrMs < h[m].arrMs) m = l;
		if (r < h.length && h[r].arrMs < h[m].arrMs) m = r;
		if (m === i) break;
		const t = h[m]; h[m] = h[i]; h[i] = t;
		i = m;
	}
	return top;
};

/**
 * Keep the pareto set inside PARETO_CAP. The label dropped is the latest-arriving one
 * that is not the sole holder of the best transfer count or the best walking distance —
 * dropping those would quietly delete the very alternatives the "fewest transfers" and
 * "least walking" profiles exist to find.
 */
function trimParetoSet(set) {
	while (set.length > PARETO_CAP) {
		let minB = Infinity, minW = Infinity, nB = 0, nW = 0;
		for (const l of set) {
			if (l.boardings < minB) { minB = l.boardings; nB = 1; } else if (l.boardings === minB) nB++;
			if (l.walk < minW) { minW = l.walk; nW = 1; } else if (l.walk === minW) nW++;
		}
		let victim = -1, worst = -Infinity;
		for (let i = 0; i < set.length; i++) {
			const l = set[i];
			if ((l.boardings === minB && nB === 1) || (l.walk === minW && nW === 1)) continue;
			if (l.arrMs > worst) { worst = l.arrMs; victim = i; }
		}
		if (victim < 0) {
			victim = 0;
			for (let i = 1; i < set.length; i++) if (set[i].arrMs > set[victim].arrMs) victim = i;
		}
		set.splice(victim, 1);
	}
}

/**
 * The search.
 *
 * A state is (platform, route currently aboard | null) — that pairing is what makes
 * staying on a train free: from an aboard state the only zero-cost move is the next
 * ride edge of the SAME route, which pays the intermediate platform's dwell and the
 * leg's ride time and nothing else. Alighting is implicit and free (every label may
 * also take the on-foot moves), and boarding a different route pays a real wait from
 * nextDeparture() plus one transfer.
 *
 * Labels carry (arrMs, boardings, walkMeters) and are pruned by pareto dominance per
 * state, capped at PARETO_CAP. `stepFree` is a hard constraint: boarding, alighting
 * and transferring all require an accessible platform, and transfer edges must be
 * accessible themselves — but simply riding THROUGH an inaccessible platform is fine,
 * because the rider never touches it.
 */
function planSearch(graph, originIds, targetIds, prefs, departAtMs) {
	const stepFree = !!prefs.stepFree;
	const usable = (id) => {
		const n = graph.nodes.get(id);
		return !!n && (!stepFree || n.accessible);
	};
	const best = new Map();
	const heap = [];
	const results = [];
	let labelCount = 0, bestArrival = Infinity;

	const push = (label) => {
		if (label.arrMs > bestArrival + PLAN_SLACK_MS) return;
		const key = label.node + "|" + (label.aboard || "");
		let set = best.get(key);
		if (!set) { set = []; best.set(key, set); }
		for (const o of set) {
			if (o.arrMs <= label.arrMs && o.boardings <= label.boardings && o.walk <= label.walk) return;
		}
		for (let i = set.length - 1; i >= 0; i--) {
			const o = set[i];
			if (label.arrMs <= o.arrMs && label.boardings <= o.boardings && label.walk <= o.walk) set.splice(i, 1);
		}
		set.push(label);
		if (set.length > PARETO_CAP) trimParetoSet(set);
		labelCount++;
		heapPush(heap, label);
	};

	for (const id of originIds) {
		if (!usable(id)) continue;
		push({ node: id, aboard: null, arrMs: departAtMs, boardings: 0, walk: 0, prev: null, via: null });
	}

	while (heap.length) {
		if (labelCount > PLAN_LABEL_CAP) break;
		const L = heapPop(heap);
		if (L.arrMs > bestArrival + PLAN_SLACK_MS) continue;
		const onFoot = usable(L.node);
		if (onFoot && targetIds.has(L.node) && L.via) {
			results.push(L);
			if (L.arrMs < bestArrival) bestArrival = L.arrMs;
		}
		const adj = graph.adjacency.get(L.node);
		if (!adj) continue;

		// 1. stay aboard — no wait, no transfer, just this platform's dwell
		if (L.aboard) {
			const dwellMs = platformDwellSeconds(L.node) * 1000;
			// …and THROUGH RUNNING (feature 7): at a collapsed terminus the same physical
			// train carries on as another route, so its ride edges are reachable on exactly
			// the same terms — dwell only, no wait, no boarding counted.
			const cont = graph.through ? graph.through.get(L.node + "|" + L.aboard) : null;
			for (const e of adj.rides) {
				const same = e.routeId === L.aboard;
				if (!same && !(cont && cont.has(e.routeId))) continue;
				push({ node: e.to, aboard: e.routeId, arrMs: L.arrMs + dwellMs + e.seconds * 1000,
					boardings: L.boardings, walk: L.walk, prev: L,
					via: same
						? { kind: "ride", edge: e }
						: { kind: "ride", edge: e, through: { fromRouteId: L.aboard, platform: L.node } } });
			}
		}
		if (!onFoot) continue;      // step-free: the rider cannot get off here

		// 2. board a service
		for (const e of adj.rides) {
			if (e.routeId === L.aboard) continue;               // covered by "stay aboard"
			const nd = nextDeparture(graph, L.node, e.routeId, L.arrMs);
			push({ node: e.to, aboard: e.routeId, arrMs: nd.departMs + e.seconds * 1000,
				boardings: L.boardings + 1, walk: L.walk, prev: L,
				via: { kind: "ride", edge: e, depMs: nd.departMs, live: nd.live, vehicleId: nd.vehicleId, estimated: nd.estimated } });
		}

		// 3. walk
		for (const e of adj.transfers) {
			if (stepFree && !e.accessible) continue;
			if (!usable(e.to)) continue;
			// a street transfer is an INTERCHANGE, never a leg of a walking tour: it may
			// not follow another walk, so the planner can never chain its way across town
			if (e.street && L.via && L.via.kind === "walk") continue;
			push({ node: e.to, aboard: null, arrMs: L.arrMs + e.seconds * 1000,
				boardings: L.boardings, walk: L.walk + e.meters, prev: L, via: { kind: "walk", edge: e } });
		}
	}
	return results;
}

/**
 * The route spans of one ride leg, as a signature fragment. A plain leg is one span; a
 * through-running leg is one span per route the same train runs as, so two journeys that
 * differ only in where the train changes identity are still two distinct options.
 */
function rideSpanKey(leg) {
	const spans = leg.spans && leg.spans.length
		? leg.spans
		: [{ routeId: leg.routeId, fromPlatform: leg.fromPlatform, toPlatform: leg.toPlatform }];
	return spans.map((s) => s.routeId + ":" + s.fromPlatform + ">" + s.toPlatform).join("+");
}

/** Every route id one ride leg is aboard for (the boarded route plus its through runs). */
function legRouteIds(leg) {
	if (!leg || leg.kind !== "ride") return [];
	const out = [leg.routeId];
	for (const c of leg.continuations || []) if (!out.includes(c.routeId)) out.push(c.routeId);
	return out;
}

/** Turn one label chain into the Journey shape the option cards + itinerary consume. */
function assembleJourney(label) {
	const steps = [];
	for (let cur = label; cur && cur.via; cur = cur.prev) {
		steps.unshift({ via: cur.via, from: cur.prev.node, to: cur.node, startMs: cur.prev.arrMs, endMs: cur.arrMs });
	}
	if (!steps.length) return null;

	const legs = [];
	// a leg end is a platform OR one of the two virtual map points (feature 2); a point is
	// a place on the street, so it is always reachable and carries its own display name
	const anchor = (platformId) => {
		const pt = state.pointNodes.get(platformId);
		if (pt) return { station: null, part: null, accessible: true, point: platformId, name: pt.label };
		const pl = state.platforms.get(platformId);
		const st = pl ? state.stations.get(pl.stationId) : null;
		return {
			station: pl ? pl.stationId : null, part: pl ? pl.partId : null,
			accessible: !!(pl && pl.accessible), point: null, name: st ? st.display : "",
		};
	};
	let accessible = true;
	let i = 0;
	while (i < steps.length) {
		if (steps[i].via.kind === "ride") {
			const routeId = steps[i].via.edge.routeId;
			const stops = [steps[i].from];
			/* One boarding = one leg. That covers consecutive same-route rides (a
			 * re-boarding carries its own depMs and breaks the run) AND a THROUGH RUN
			 * (feature 7), where the train changes route without the rider moving: the
			 * continuation is recorded as a note on this leg, never as a transfer. */
			const spans = [];
			const continuations = [];
			let spanRoute = routeId, spanFrom = steps[i].from;
			let j = i;
			while (j < steps.length && steps[j].via.kind === "ride") {
				const via = steps[j].via;
				if (j > i) {
					const thru = via.through && via.through.fromRouteId === spanRoute && via.edge.routeId !== spanRoute;
					if (thru) {
						const rtC = state.routes.get(via.edge.routeId);
						spans.push({ routeId: spanRoute, fromPlatform: spanFrom, toPlatform: steps[j].from });
						continuations.push({
							platform: steps[j].from, atStopIndex: stops.length - 1,
							fromRouteId: spanRoute, routeId: via.edge.routeId,
							routeName: via.edge.routeName, number: via.edge.routeNumber,
							color: via.edge.color, headsign: rtC ? rtC.dest : "",
							station: anchor(steps[j].from).name,
						});
						spanRoute = via.edge.routeId;
						spanFrom = steps[j].from;
					} else if (via.edge.routeId !== spanRoute || via.depMs !== undefined) {
						break;
					}
				}
				stops.push(steps[j].to);
				j++;
			}
			const first = steps[i], last = steps[j - 1], e = first.via.edge;
			spans.push({ routeId: spanRoute, fromPlatform: spanFrom, toPlatform: last.to });
			const rt = state.routes.get(spanRoute);
			const a = anchor(first.from), b = anchor(last.to);
			accessible = accessible && a.accessible && b.accessible;
			legs.push({
				kind: "ride", routeId, routeName: e.routeName, number: e.routeNumber, color: e.color, mode: e.mode,
				fromStation: a.station, fromPart: a.part, fromPlatform: first.from,
				toStation: b.station, toPart: b.part, toPlatform: last.to,
				fromPoint: a.point, toPoint: b.point, fromName: a.name, toName: b.name,
				// `stops` spans the whole ride, through runs included, so the stop count a
				// rider counts down is the one they actually experience
				stops, stopCount: Math.max(1, stops.length - 1),
				// the headsign is the FINAL route's destination: that is where this train
				// is going by the time the rider gets off
				headsign: rt ? rt.dest : "",
				spans, continuations,
				depMs: Math.round(first.via.depMs), arrMs: Math.round(last.endMs),
				live: !!first.via.live, vehicleId: first.via.vehicleId || null, estimated: !!first.via.estimated,
				departsInMin: Math.max(0, Math.round((first.via.depMs - now()) / 60000)),
			});
			i = j;
		} else {
			let j = i, meters = 0, seconds = 0, walkAccessible = true, exit = null;
			const inside = [];
			while (j < steps.length && steps[j].via.kind === "walk") {
				meters += steps[j].via.edge.meters;
				seconds += steps[j].via.edge.seconds;
				walkAccessible = walkAccessible && !!steps[j].via.edge.accessible;
				if (steps[j].via.edge.exit) exit = steps[j].via.edge.exit;
				if (steps[j].via.edge.legs) inside.push(...steps[j].via.edge.legs);
				j++;
			}
			const first = steps[i], last = steps[j - 1];
			const a = anchor(first.from), b = anchor(last.to);
			accessible = accessible && walkAccessible;
			// meters/seconds stay exact (fmtMeters/fmtMin round for display) so that
			// arrMs - depMs is always this leg's own walking time to the millisecond
			legs.push({
				kind: "walk", mode: "walk", meters, seconds, accessible: walkAccessible,
				note: a.part && a.part === b.part ? "cross-platform"
					: a.station && a.station === b.station ? "concourse link" : "street walk",
				fromStation: a.station, fromPart: a.part, fromPlatform: first.from,
				toStation: b.station, toPart: b.part, toPlatform: last.to,
				fromPoint: a.point, toPoint: b.point, fromName: a.name, toName: b.name,
				// the Exit Marker this street walk passes (feature 11): entered from a point,
				// left toward one
				exit: exit ? { name: exit.name, short: exit.short, destinations: exit.destinations.slice(),
					xz: exit.xz.slice(), stationId: exit.stationId, role: a.point ? "enter" : "leave",
					opening: !!exit.opening, fare: !!exit.fare, access: exit.access || null, lift: !!exit.lift,
					legs: exit.legs || null, path: exit.path || null } : null,
				// the scanned steps of a transfer inside one station (feature 12)
				steps: inside.length ? inside : null,
				depMs: Math.round(first.startMs), arrMs: Math.round(first.startMs + seconds * 1000),
			});
			i = j;
		}
	}

	const lastLeg = legs[legs.length - 1];
	const departMs = legs[0].depMs, arriveMs = lastLeg.arrMs;
	return {
		index: 0, legs, departMs, arriveMs, durationMs: arriveMs - departMs,
		toStation: lastLeg.toStation, toPart: lastLeg.toPart,
		toPoint: lastLeg.toPoint || null, toName: lastLeg.toName || "",
		fromPoint: legs[0].fromPoint || null, fromName: legs[0].fromName || "",
		accessible, tags: [],
		transfers: Math.max(0, legs.filter((l) => l.kind === "ride").length - 1),
		walkMeters: legs.reduce((a, l) => a + (l.kind === "walk" ? l.meters : 0), 0),
		signature: legs.map((l) => l.kind === "ride"
			? "r:" + rideSpanKey(l)
			: "w:" + l.fromPlatform + ">" + l.toPlatform).join("|"),
		// the leg signature options are deduped on: two journeys that ride the same
		// services between the same platforms are ONE option to a rider, even when they
		// finish at different platforms of the destination station.
		rideSignature: legs.filter((l) => l.kind === "ride").map(rideSpanKey).join("|"),
	};
}

/** Superlatives, set only when they actually distinguish this option from the others. */
function tagJourneys(list) {
	const min = (f) => list.reduce((a, j) => Math.min(a, f(j)), Infinity);
	const minArr = min((j) => j.arriveMs), minT = min((j) => j.transfers), minW = min((j) => j.walkMeters);
	const informative = (f, v) => list.length === 1 || list.some((j) => f(j) > v);
	for (const j of list) {
		const tags = [];
		if (j.arriveMs === minArr && informative((x) => x.arriveMs, minArr)) tags.push("fastest");
		if (j.transfers === minT && informative((x) => x.transfers, minT)) tags.push("fewest transfers");
		if (j.walkMeters === minW && informative((x) => x.walkMeters, minW)) tags.push("least walking");
		if (j.accessible) tags.push("Step-free");
		j.tags = tags;
	}
	return list;
}

/**
 * Journey planner.
 *
 * @param {object} graph        result of buildGraph()
 * @param {string} fromStationId
 * @param {string} toStationId
 * @param {{mode:"fastest"|"transfers"|"walking", stepFree:boolean}} prefs
 * @param {number} departAtMs   epoch ms the rider wants to leave
 * @param {{fromPartId?:string, toPartId?:string}} [opts]  narrow a split station to one part
 * @returns {Journey[]} ordered best-first; the UI renders whatever it gets.
 *
 * Journey shape the UI expects (assembleJourney() builds it):
 *   {
 *     index:      number,               // position in the returned array
 *     departMs, arriveMs, durationMs,
 *     toStation, toPart,                // destination labels
 *     accessible: boolean,
 *     transfers, walkMeters, signature, // planner metrics (not used by the DOM)
 *     tags:       string[],             // e.g. ["Step-free", "least walking"]
 *     legs: [
 *       { kind:"ride", routeId, routeName, number, color, mode,
 *         fromStation, fromPart, fromPlatform, toStation, toPart, toPlatform,
 *         stops:[platformId], stopCount, headsign, depMs, arrMs,
 *         live, vehicleId, estimated, departsInMin },
 *       { kind:"walk", mode:"walk"|"boat", meters, seconds, accessible, note,
 *         fromStation, fromPart, fromPlatform, toStation, toPart, toPlatform,
 *         depMs, arrMs },
 *     ],
 *   }
 *
 * One multi-criteria search produces the whole pareto frontier at the destination; the
 * three cost profiles are then just three different ways to read that frontier, which
 * is both cheaper and more consistent than running the search three times.
 */
function planJourneys(graph, fromStationId, toStationId, prefs, departAtMs, opts) {
	try {
		if (!graph || !graph.nodes || !graph.nodes.size || !graph.byStation) return [];
		if (!fromStationId || !toStationId || fromStationId === toStationId) return [];
		const o = opts || {};
		const p = prefs || {};
		const mode = p.mode === "transfers" || p.mode === "walking" ? p.mode : "fastest";
		const stepFree = !!p.stepFree;
		const when = Number.isFinite(departAtMs) ? departAtMs : now();

		if (planMemo.graph !== graph) { planMemo.graph = graph; planMemo.entries.clear(); }
		const key = [fromStationId, toStationId, o.fromPartId || "", o.toPartId || "",
			mode, stepFree ? 1 : 0, Math.floor(when / 60000)].join("~");
		const hit = planMemo.entries.get(key);
		if (hit) return hit.slice();

		const platformsOf = (stationId, partId) => {
			const ids = graph.byStation.get(stationId) || [];
			if (!partId) return ids;
			const narrowed = ids.filter((id) => {
				const n = graph.nodes.get(id);
				return n && n.partId === partId;
			});
			return narrowed.length ? narrowed : ids;
		};
		const originIds = platformsOf(fromStationId, o.fromPartId);
		const targetIds = new Set(platformsOf(toStationId, o.toPartId));
		let out = [];
		if (originIds.length && targetIds.size) {
			out = choosePlanOptions(planSearch(graph, originIds, targetIds, { stepFree }, when), mode);
		}
		if (planMemo.entries.size > 24) planMemo.entries.clear();
		planMemo.entries.set(key, out);
		return out.slice();
	} catch (e) {
		console.warn("planJourneys failed", e);
		return [];
	}
}

/** The platforms a station-or-part endpoint offers, narrowed to a part when it has one. */
function endpointPlatforms(graph, stationId, partId) {
	const ids = graph.byStation.get(stationId) || [];
	if (!partId) return ids;
	const narrowed = ids.filter((id) => {
		const n = graph.nodes.get(id);
		return n && n.partId === partId;
	});
	return narrowed.length ? narrowed : ids;
}

/** A plan selection carrying a map point -> the {id, xz, y, label} injectPointNodes wants. */
function endpointPoint(sel, id) {
	if (!sel || !sel.point) return null;
	return {
		id, xz: [sel.point[0], sel.point[1]],
		y: Number.isFinite(sel.y) ? sel.y : undefined,
		label: sel.label || (id === POINT_TO ? "Dropped pin (dest)" : "Dropped pin"),
	};
}

/**
 * The planner the UI actually calls: either endpoint may be a station/part OR an
 * arbitrary map point (feature 2).
 *
 * Station-to-station is delegated to planJourneys() unchanged, memo and all. As soon as a
 * point is involved the search runs over an overlay graph (injectPointNodes) with the
 * virtual node as origin and/or target, so the leading and trailing walks fall out of the
 * same label chain as every other walk — no special-casing in assembleJourney.
 *
 * @returns {{journeys: Journey[], error: string|null}} `error` is the rider-facing empty
 *          state ("no stations within walking range …"), which is NOT the same thing as
 *          "no journey found".
 */
function planEndpoints(graph, from, to, prefs, departAtMs) {
	state.pointNodes = new Map();
	if (!graph || !from || !to) return { journeys: [], error: null };
	const p = prefs || {};
	const mode = p.mode === "transfers" || p.mode === "walking" ? p.mode : "fastest";
	const when = Number.isFinite(departAtMs) ? departAtMs : now();

	const fromPt = endpointPoint(from, POINT_FROM), toPt = endpointPoint(to, POINT_TO);
	if (!fromPt && !toPt) {
		if (!from.stationId || !to.stationId || from.stationId === to.stationId) return { journeys: [], error: null };
		return {
			journeys: planJourneys(graph, from.stationId, to.stationId, p, when,
				{ fromPartId: from.partId, toPartId: to.partId }),
			error: null,
		};
	}

	const pts = [fromPt, toPt].filter(Boolean);
	for (const pt of pts) state.pointNodes.set(pt.id, pt);
	const inj = injectPointNodes(graph, pts);
	const missing = [];
	if (fromPt && !inj.added.includes(POINT_FROM)) missing.push("start");
	if (toPt && !inj.added.includes(POINT_TO)) missing.push("destination");
	if (missing.length) {
		return { journeys: [], error: "No stations within walking range of the " + missing.join(" or ") + "." };
	}

	const g = inj.graph;
	const originIds = fromPt ? [POINT_FROM] : endpointPlatforms(g, from.stationId, from.partId);
	const targetIds = new Set(toPt ? [POINT_TO] : endpointPlatforms(g, to.stationId, to.partId));
	if (!originIds.length || !targetIds.size) return { journeys: [], error: null };
	try {
		const out = choosePlanOptions(planSearch(g, originIds, targetIds, { stepFree: !!p.stepFree }, when), mode);
		return { journeys: out, error: null };
	} catch (e) {
		console.warn("planEndpoints failed", e);
		return { journeys: [], error: null };
	}
}

/**
 * Turn destination labels into 2–4 distinct options: the winner under each of the three
 * profiles (deduped — they are often the same journey), the requested profile's winner
 * first, everything else ordered by arrival time, then filled out with the next-best
 * distinct alternatives so the panel has something to compare against.
 */
function choosePlanOptions(labels, mode) {
	const bySig = new Map();
	for (const l of labels) {
		const j = assembleJourney(l);
		if (!j) continue;
		const prev = bySig.get(j.rideSignature);
		if (!prev || j.arriveMs < prev.arriveMs
			|| (j.arriveMs === prev.arriveMs && j.walkMeters < prev.walkMeters)) bySig.set(j.rideSignature, j);
	}
	const cands = [...bySig.values()];
	if (!cands.length) return [];

	const winner = (cmp) => cands.slice().sort(cmp)[0];
	const byFastest = winner((a, b) => a.arriveMs - b.arriveMs || a.transfers - b.transfers || a.walkMeters - b.walkMeters);
	const byTransfers = winner((a, b) => a.transfers - b.transfers || a.arriveMs - b.arriveMs || a.walkMeters - b.walkMeters);
	const byWalking = winner((a, b) => a.walkMeters - b.walkMeters || a.arriveMs - b.arriveMs || a.transfers - b.transfers);
	const preferred = mode === "transfers" ? byTransfers : mode === "walking" ? byWalking : byFastest;

	const picked = [];
	const take = (j) => {
		if (j && !picked.includes(j) && picked.length < PLAN_MAX_OPTIONS) picked.push(j);
	};
	take(preferred);
	take(byFastest); take(byTransfers); take(byWalking);
	for (const j of cands.slice().sort((a, b) => a.arriveMs - b.arriveMs)) take(j);

	const rest = picked.slice(1).sort((a, b) => a.arriveMs - b.arriveMs);
	const out = [picked[0]].concat(rest);
	out.forEach((j, i) => { j.index = i; });
	return tagJourneys(out);
}

/* ============================================================================
 * 13. demo mode — the acceptance harness
 * ========================================================================== */

function bootDemo() {
	const demo = buildDemoCity();
	state.dims = ["demo:overworld"];
	state.updateMillis = 333;
	applyNetwork(demo.network);
	applyMapdata(demo.mapdata);
	// the basemap index the real server publishes, with origins on the documented
	// 512-block grid: four tiles covering the demo city (feature 5). The demo river
	// comes from the same class mask the real scanner writes (demoMaskTile).
	applySatmeta(demoSatmeta());
	prepareGeometry();
	fitView();
	setStatus("live");

	// pre-fill the mock's query — the real planner answers it, so every card /
	// itinerary / selection feature shows without the rider typing anything
	state.plan.from = { stationId: "mh", partId: null };
	state.plan.to = { stationId: "ap", partId: "ap:1" };
	syncFields();
	replan();

	// four synthetic trains, no SSE — the same handleFrame() the real stream feeds.
	// Consists differ per working (4 / 6 / 8 / 3 cars) so the train card's "N cars" line
	// is exercised properly, and one route carries `nextStation` so the card's fallback
	// path (no resolvable nPlat) has data behind it too.
	const runs = [
		{ id: "v1", rails: ["cor_1", "cor_2", "cor_3"], t: 0.25, step: 0.010, kmh: 52, nPlat: "mh_g",
			cars: ["m7_a", "m7_b", "m7_b", "m7_a"],
			route: { id: "r4", name: "Baker Line||Bayfront", number: "4 IN", color: 0x00933C, dest: "Bayfront", nextStation: "Maple Heights" } },
		// the outbound working: it runs on the OTHER green track, and the drawn puck is
		// snapped onto the one line both directions share
		{ id: "v4", rails: ["cor_2o", "cor_1o", "cor_0o"], t: 0.6, step: 0.009, kmh: 50, nPlat: "gf_g",
			cars: ["m7_a", "m7_b", "m7_b", "m7_b", "m7_b", "m7_a"],
			route: { id: "r4o", name: "Baker Line||Northgate", number: "4 OU", color: 0x00933C, dest: "Northgate", nextStation: "Garfield Av" } },
		{ id: "v2", rails: ["blu_1", "blu_2"], t: 0.4, step: 0.006, kmh: 78, nPlat: "hv_b",
			cars: ["m7_a", "m7_b", "m7_b", "m7_b", "m7_b", "m7_b", "m7_b", "m7_a"],
			route: { id: "rA", name: "Airport Express||Airport", number: "A IN", color: 0x0039A6, dest: "Airport", nextStation: "Harborview" } },
		{ id: "v3", rails: ["red_1", "red_2"], t: 0.1, step: 0.008, kmh: 46, nPlat: "fd_r",
			cars: ["r62_a", "r62_b", "r62_a"],
			route: { id: "rR", name: "Ridge Line||South Yards", number: "1", color: 0xEE352E, dest: "South Yards", nextStation: "Foundry" } },
	];
	// TWO synthetic players (feature 3): "Demo" walks a loop through the city centre and
	// is the self player (?player=Demo, matched case-insensitively), "Riley" idles.
	const loop = [[636, 200], [700, 240], [720, 330], [660, 400], [600, 360], [590, 260]];
	let walk = 0;
	for (const r of runs) r.i = 0;
	// …unless the rider is SCRIPTED (?demo=1&player=Demo), in which case Demo actually
	// travels the first planned option and the guidance banner can be watched end to end
	const scripted = /^demo$/i.test(PLAYER_PARAM);
	const rider = demoRider();
	setInterval(() => {
		const t = now();
		const vehicles = runs.map((r) => {
			r.t += r.step;
			if (r.t >= 1) { r.t -= 1; r.i = (r.i + 1) % r.rails.length; }
			const rail = r.rails[r.i];
			const p = railPoint(rail, r.t) || [0, 0];
			return {
				id: r.id, x: p[0], y: 64, z: p[1], kmh: r.kmh, rev: false,
				rail, railT: r.t, doors: false, dwellMs: 0, devMs: 0, manual: false, stop: r.i,
				pPlat: "", nPlat: r.nPlat, pFrac: r.t,
				route: r.route,
				consist: { cars: r.cars.slice(), carLengths: r.cars.map(() => 19.2) },
			};
		});
		walk = (walk + 0.004) % 1;
		const seg = walk * loop.length;
		const i0 = Math.floor(seg), f = seg - i0;
		const a = loop[i0], b = loop[(i0 + 1) % loop.length];
		let me = { name: "Demo", x: a[0] + (b[0] - a[0]) * f, y: 64, z: a[1] + (b[1] - a[1]) * f };
		if (scripted) {
			const step = rider.step(t, 0.333);
			if (step.pos) me = { name: "Demo", x: step.pos[0], y: 64, z: step.pos[1] };
			if (step.vehicle) vehicles.push(step.vehicle);
		}
		const players = [me, { name: "Riley", x: 1210, y: 64, z: 640 }];
		handleFrame({ schemaVersion: 1, serverTime: t, dimension: 0, vehicles, players }, false);
		if (scripted) rider.after();
	}, 333);

	requestAnimationFrame(frame);
	setInterval(tickLive, 1000);
}

/* ----------------------------------------------------------------------------
 * 13a. the scripted demo rider (?demo=1&player=Demo) — live tracking, watchable
 * --------------------------------------------------------------------------
 * Demo walks to the first platform, waits, rides (a synthetic train is published at
 * their own position on the leg's route, so the tracker's vehicle correlation has
 * something real to lock on to), changes, rides again, arrives — then loops.
 *
 * `&miss=1` makes them dawdle on the platform instead of boarding, so the planned
 * departure slides past and the missed-departure -> re-plan -> POPUP path runs.
 * ------------------------------------------------------------------------- */

/** Point `f` of the way along a polyline, plus the fraction as a stop index. */
function polylineAt(pts, f) {
	if (!pts || pts.length < 2) return pts && pts.length ? pts[0].slice() : null;
	const total = polylineLength(pts);
	if (!(total > 0)) return pts[0].slice();
	let want = clamp(f, 0, 1) * total, acc = 0;
	for (let i = 1; i < pts.length; i++) {
		const d = dist(pts[i - 1], pts[i]);
		if (acc + d >= want) {
			const k = d > 0 ? (want - acc) / d : 0;
			return [pts[i - 1][0] + (pts[i][0] - pts[i - 1][0]) * k, pts[i - 1][1] + (pts[i][1] - pts[i - 1][1]) * k];
		}
		acc += d;
	}
	return pts[pts.length - 1].slice();
}

function demoRider() {
	const DAWDLE = new URLSearchParams(location.search).get("miss") === "1";
	const WAIT_TICKS = 12;          // ~4 s of platform wait before the train shows up
	const RIDE_BOOST = 3;           // a 5-minute leg in 100 s: watchable, still sane
	const r = { journey: null, geom: null, leg: 0, f: 0, wait: 0, hold: 0, pos: null, pending: false };

	const arm = () => {
		const j = (state.plan.journeys || [])[0];
		if (!j) return false;
		r.journey = j;
		r.geom = trackGeometry(j);
		r.leg = 0; r.f = 0; r.wait = WAIT_TICKS; r.hold = 0;
		r.pending = true;                 // guidance re-arms once per loop, not per tick
		const g = r.geom[0];
		r.pos = (g && g.from) ? g.from.slice() : null;
		return !!r.pos;
	};

	const routeIdAt = (leg, stopIdx) => {
		let id = leg.routeId;
		for (const c of leg.continuations || []) if (stopIdx >= c.atStopIndex) id = c.routeId;
		return id;
	};

	return {
		/** One 333 ms step: where the rider is, and the train they are on (if any). */
		step(tNow, dt) {
			if (!r.journey && !arm()) return { pos: null, vehicle: null };
			const legs = r.journey.legs || [];
			const leg = legs[r.leg];
			const geom = r.geom[r.leg];
			if (!leg || !geom) { r.journey = null; return { pos: r.pos, vehicle: null }; }
			if (r.hold > 0) { r.hold--; if (!r.hold) arm(); return { pos: r.pos, vehicle: null }; }

			const pts = geom.pts && geom.pts.length >= 2 ? geom.pts : (geom.from && geom.to ? [geom.from, geom.to] : null);
			if (!pts) { r.leg++; r.f = 0; r.wait = WAIT_TICKS; return { pos: r.pos, vehicle: null }; }
			const len = Math.max(1, polylineLength(pts));

			if (leg.kind === "walk") {
				r.f = Math.min(1, r.f + (walkSpeed() * dt) / len);
			} else {
				// wait on the platform first — and with ?miss=1, keep waiting until the
				// planner has offered a way out
				if (r.wait > 0 && !(DAWDLE && state.tracking && state.tracking.offer)) {
					if (!DAWDLE) r.wait--;
					r.pos = polylineAt(pts, 0);
					// dawdling means dawdling NEAR the platform, not on it: far enough that
					// no passing train correlates as "they got on", close enough to still be
					// on the plan's own corridor
					if (DAWDLE) r.pos = [r.pos[0] + 30, r.pos[1] + 30];
					return { pos: r.pos, vehicle: null };
				}
				r.wait = 0;
				const secs = Math.max(30, (leg.arrMs - leg.depMs) / 1000);
				r.f = Math.min(1, r.f + (dt * RIDE_BOOST) / secs);
			}
			r.pos = polylineAt(pts, r.f);

			let vehicle = null;
			if (leg.kind === "ride") {
				const stops = leg.stops || [];
				const last = Math.max(0, stops.length - 1);
				const passed = Math.min(last, Math.floor(r.f * last));
				const nextIdx = Math.min(last, passed + 1);
				const rt = state.routes.get(routeIdAt(leg, passed)) || state.routes.get(leg.routeId);
				vehicle = {
					id: "demo_ride", x: r.pos[0], y: 64, z: r.pos[1], kmh: 55, rev: false,
					rail: "", railT: -1, doors: false, dwellMs: 0, devMs: 0, manual: false, stop: passed,
					pPlat: stops[passed] || "", nPlat: stops[nextIdx] || "", pFrac: r.f,
					route: rt ? { id: rt.id, name: rt.name, number: rt.number, color: rt.color, dest: rt.dest } : null,
					consist: { cars: ["m7_a", "m7_b", "m7_a"], carLengths: [19.2, 19.2, 19.2] },
				};
			}
			if (r.f >= 1) {
				r.leg++;
				r.f = 0;
				r.wait = WAIT_TICKS;
				if (r.leg >= legs.length) { r.hold = 30; r.leg = legs.length - 1; }   // 10 s, then loop
			}
			return { pos: r.pos, vehicle };
		},
		/**
		 * Arm the tracker on whatever the rider is travelling — ONCE per loop, so
		 * dismissing the banner keeps it dismissed until the rider starts over.
		 */
		after() {
			if (!r.journey || !r.pending || state.tracking) return;
			if (!state.selfPlayer || !selfPlayerPos()) return;
			r.pending = false;
			startTracking(r.journey);
		},
	};
}

/**
 * A small synthetic city, laid out in the proportions of the approved mock, and built
 * to exercise the SCHEMATIC line model the way a real MTR network does:
 *   - a river + harbor (organic water polygon) with an island (even-odd hole)
 *   - a green trunk that is FOUR routes on FOUR tracks — the local pair "4 IN"/"4 OU"
 *     and the express pair "5 IN"/"5 OU" — plus a BLUE trunk ("A IN"/"A OU", "C IN")
 *     on its own track in the same corridor. What must come out of that:
 *       * one green centreline and one blue centreline, no same-colour doubling
 *       * the express ng->bc suppressed, because the local chain covers it
 *       * bullets reading "4", "5", "A", "C" — never "IN" or "OU"
 *       * green and blue bundled side by side with one hairline gap
 *   - an orange crosstown, a red north-south line, a boat ferry (dashed)
 *   - a purple shuttle whose only leg has NO rails, exercising the straight-line
 *     fallback, and a hidden depot move (only drawn with the show-hidden pref)
 *   - a split station (Airport: Lower Concourse + Terminal, 90 m walk connector)
 *   - a terminus (Bayfront), accessibility flags on some platforms
 */
function buildDemoCity() {
	const rails = [];
	const R = (id, anchors, opts = {}) => {
		const pts = smooth(anchors, opts.steps || 8);
		rails.push({
			id, mode: opts.mode || "train", length: polylineLength(pts),
			speedA: opts.speed || 80, speedB: opts.speed || 80,
			platform: false, siding: false, canAccelerate: true, canTurnBack: false,
			signalColors: [], points: pts.map((p) => [Math.round(p[0] * 100) / 100, 64, Math.round(p[1] * 100) / 100]),
		});
	};

	/* THE CORRIDOR, one track pitch (6 blocks) per track.
	 *   -12/-6 : blue trunk            (btr_*)
	 *      0/+6 : green local pair      (cor_*, cor_*o)
	 *    +12/+18: green express pair    (exp_0, exp_0o)
	 * The `o` rails are authored in the OPPOSITE direction, exactly like a real MTR
	 * outbound route's rails, so chainRails has to flip them and pair-averaging has to
	 * re-orient them. */
	const shift = (a, dx, dz) => a.map((p) => [p[0] + dx, p[1] + dz]);
	const rev = (a) => a.slice().reverse();
	const cor = [
		[[640, 70], [638, 110], [636, 150]],
		[[636, 150], [634, 205], [633, 260]],
		[[633, 260], [633, 312], [634, 365]],
		[[634, 365], [637, 415], [640, 468]],
	];
	const grn0 = [[640, 468], [641, 530], [650, 601]];
	const grn1 = [[650, 601], [690, 690], [720, 780], [748, 880]];
	cor.forEach((a, i) => R("cor_" + i, a));                       // green local, inbound
	cor.forEach((a, i) => R("cor_" + i + "o", rev(shift(a, 6, 0))));  // green local, outbound
	R("grn_0", grn0); R("grn_1", grn1);
	R("grn_0o", rev(shift(grn0, 6, 0))); R("grn_1o", rev(shift(grn1, 6, 0)));
	// green EXPRESS pair: Northgate -> Baker City Central, skipping Maple Heights,
	// Garfield Av and Museum, on its own track pair further out
	const exp = [[652, 70], [650, 110], [648, 150], [646, 205], [645, 260],
		[645, 312], [646, 365], [649, 415], [652, 468]];
	R("exp_0", exp); R("exp_0o", rev(shift(exp, 6, 0)));
	// blue trunk: the same corridor, its own track, one pitch west
	cor.forEach((a, i) => R("btr_" + i, shift(a, -6, 0)));
	// blue branch east, over the river (the outbound short-turns at Riverside)
	R("blu_0", [[634, 468], [710, 520], [810, 555]]);
	R("blu_1", [[810, 555], [960, 578], [1080, 596], [1210, 626]]);
	R("blu_2", [[1210, 626], [1275, 648], [1332, 668]]);
	R("blu_1o", rev(shift([[810, 555], [960, 578], [1080, 596], [1210, 626]], 0, 6)));
	R("blu_2o", rev(shift([[1210, 626], [1275, 648], [1332, 668]], 0, 6)));
	// orange crosstown, terminating at the airport terminal
	R("org_0", [[470, 215], [610, 206], [760, 199]]);
	R("org_1", [[760, 199], [980, 190], [1180, 184]]);
	R("org_2", [[1180, 184], [1330, 250], [1395, 430], [1400, 616]]);
	// red north-south
	R("red_0", [[518, 60], [516, 190], [518, 320]]);
	R("red_1", [[518, 320], [524, 460], [522, 600]]);
	R("red_2", [[522, 600], [525, 720], [531, 830]]);
	// A SECOND colour along the crosstown's 90-degree corner: the Meadow Link runs beside
	// the orange on its own track, ~8 blocks out, so the corner is a real two-colour
	// bundle — the case where each colour offsetting its OWN centreline used to kink and
	// wobble at the apex (reference-centreline bundling is what makes it constant).
	R("mdw_0", [[768, 207], [988, 198], [1188, 192]]);
	R("mdw_1", [[1188, 192], [1324, 256], [1387, 430], [1392, 616]]);
	// harbor ferry (boat mode -> dashed ribbon)
	R("fer_0", [[748, 880], [1000, 900], [1220, 866], [1392, 806]], { mode: "boat", speed: 30 });
	R("fer_1", [[1392, 806], [1408, 720], [1400, 616]], { mode: "boat", speed: 30 });
	/* THE MEGA-HUB REPRODUCTION (Thomas's Albany screenshot), off on its own so it
	 * changes no journey: Kransfield is a terminus with a real BALLOON LOOP — the
	 * inbound track runs past the platform, loops right round and comes back — and its
	 * two services are a shade-drifted pair (#808000 / #7f8200) whose numbers are the
	 * bare direction words "IN" and "OU". Drawn naively that is a loop-the-loop over the
	 * glyph, two olive lines braiding, and a chip reading "IN OU". */
	R("oli_0", [[300, 640], [300, 700], [300, 760], [301, 800], [306, 840], [330, 858],
		[354, 840], [356, 812], [336, 796], [312, 802], [300, 818]]);
	R("oli_0o", [[306, 810], [306, 760], [306, 700], [306, 640]]);

	const P = (id, name, stationId, x, z, dx, dz, accessible) => ({
		id, name, dwellMs: 20000, stationId,
		p1: [x - dx * 12, 64, z - dz * 12], p2: [x + dx * 12, 64, z + dz * 12],
		mid: [x, 64, z], routeIds: [], accessible: !!accessible,
	});
	const platforms = [
		// Northgate is the demo's MIXED-accessibility station: platform 1 is step-free,
		// platform 2 is not, and the station publishes the explicit accessiblePlatforms
		// list — which is what makes the station panel list platforms one by one instead
		// of saying "All platforms step-free".
		P("ng_g", "1", "ng", 636, 70, 0, 1, true), P("ng_b", "2", "ng", 634, 70, 0, 1, false),
		P("mh_g", "1", "mh", 636, 150, 0, 1, true),
		P("gf_g", "1", "gf", 633, 260, 0, 1, false),
		P("mu_g", "1", "mu", 634, 365, 0, 1, false),
		P("bc_g", "1", "bc", 636, 468, 0, 1, true), P("bc_b", "3", "bc", 634, 468, 0, 1, true),
		P("sp_g", "1", "sp", 650, 601, 0.4, 1, false),
		P("bf_g", "1", "bf", 748, 880, 0.3, 1, true), P("bf_f", "F", "bf", 756, 884, 1, 0.2, true),
		P("rs_b", "2", "rs", 810, 555, 1, 0.2, false),
		P("hv_b", "1", "hv", 1210, 626, 1, 0.25, true),
		P("ap_b", "1", "ap", 1332, 668, 1, 0.35, true),
		P("ap_t", "3", "ap", 1400, 616, 0.1, 1, true), P("ap_tf", "F", "ap", 1408, 622, 1, 0.3, true),
		P("he_f", "F", "he", 1392, 806, 1, 0.3, false),
		P("hc_o", "1", "hc", 470, 215, 1, 0.1, false),
		P("fg_o", "1", "fg", 760, 199, 1, 0.1, true),
		P("em_o", "1", "em", 1180, 184, 1, 0.1, true),
		P("rv_r", "1", "rv", 518, 60, 0.1, 1, false),
		P("wg_r", "1", "wg", 518, 320, 0.1, 1, false),
		P("fd_r", "1", "fd", 522, 600, 0.1, 1, true),
		P("sy_r", "1", "sy", 531, 830, 0.1, 1, false),
		P("wl_o", "1", "wl", 300, 640, 0.1, 1, false),
		P("kf_o", "1", "kf", 300, 820, 0.1, 1, true),
	];

	const S = (id, name, color, plats, accessible, x, z) => ({
		id, name, color, bounds: [x - 22, 60, z - 22, x + 22, 70, z + 22],
		platformIds: plats, accessible: !!accessible,
	});
	const stations = [
		S("ng", "Northgate", 0x00933C, ["ng_g", "ng_b"], true, 640, 70),
		S("mh", "Maple Heights", 0x00933C, ["mh_g"], true, 636, 150),
		S("gf", "Garfield Av", 0x00933C, ["gf_g"], false, 633, 260),
		S("mu", "Museum", 0x00933C, ["mu_g"], false, 634, 365),
		S("bc", "Baker City Central|贝克城", 0x1a73e8, ["bc_g", "bc_b"], true, 640, 468),
		S("sp", "Southport", 0x00933C, ["sp_g"], false, 650, 601),
		S("bf", "Bayfront", 0x00933C, ["bf_g", "bf_f"], true, 750, 881),
		S("rs", "Riverside", 0x0039A6, ["rs_b"], false, 810, 555),
		S("hv", "Harborview", 0x0039A6, ["hv_b"], true, 1210, 626),
		S("ap", "Airport", 0x0039A6, ["ap_b", "ap_t", "ap_tf"], true, 1366, 642),
		S("he", "Harbor East", 0x3F7FA8, ["he_f"], false, 1392, 806),
		S("hc", "Hillcrest", 0xFF6319, ["hc_o"], false, 470, 215),
		S("fg", "Fairgrounds", 0xFF6319, ["fg_o"], true, 760, 199),
		S("em", "East Meadow", 0xFF6319, ["em_o"], true, 1180, 184),
		S("rv", "Ridgeview", 0xEE352E, ["rv_r"], false, 518, 60),
		S("wg", "Westgate", 0xEE352E, ["wg_r"], false, 518, 320),
		S("fd", "Foundry", 0xEE352E, ["fd_r"], true, 522, 600),
		S("sy", "South Yards", 0xEE352E, ["sy_r"], false, 531, 830),
		S("wl", "Willowbank", 0x808000, ["wl_o"], false, 300, 640),
		S("kf", "Kransfield", 0x808000, ["kf_o"], true, 300, 820),
	];

	const RT = (id, name, number, color, hidden) => ({ id, name, number, color, hidden: !!hidden });
	// Route NUMBERS carry MTR-style direction suffixes; the map must normalise them
	// away ("4 IN" and "4 OU" are both the "4"), and colour alone is the line.
	const routes = [
		RT("r4", "Baker Line||Bayfront", "4 IN", 0x00933C),
		RT("r4o", "Baker Line||Northgate", "4 OU", 0x00933C),
		RT("r5", "Baker Express||Baker City Central", "5 IN", 0x00933C),
		RT("r5o", "Baker Express||Northgate", "5 OU", 0x00933C),
		RT("rA", "Airport Express||Airport", "A IN", 0x0039A6),
		RT("rAo", "Airport Express||Riverside", "A OU", 0x0039A6),
		RT("rC", "City Connector||Airport", "C IN", 0x0039A6),
		RT("rO", "Crosstown||Airport Terminal", "7", 0xFF6319),
		RT("rR", "Ridge Line||South Yards", "1", 0xEE352E),
		RT("rF", "Harbor Ferry||Airport", "F", 0x3F7FA8),
		RT("rS", "Harbour Shuttle||Harbor East", "S", 0x6B3FA0),
		RT("rM", "Meadow Link||Airport Terminal", "M", 0x8B5E3C),
		// the mega-hub pair: two shades of the same olive, numbered by DIRECTION ONLY
		RT("rL", "Kransfield Loop||Kransfield", "IN", 0x808000),
		RT("rLo", "Kransfield Loop||Willowbank", "OU", 0x7F8200),
		RT("rD", "Depot Move||Yard", "D", 0x8A929C, true),
	];

	const leg = (...rails) => ({ rails });
	const mdRoutes = [
		// GREEN LOCAL, both directions on their own tracks: pair-averaging must fold the
		// two into one drawn centreline instead of two braided ribbons.
		{ id: "r4", name: "Baker Line||Bayfront", number: "4 IN", color: 0x00933C, hidden: false, mode: "train",
			platforms: ["ng_g", "mh_g", "gf_g", "mu_g", "bc_g", "sp_g", "bf_g"],
			legs: [leg("cor_0"), leg("cor_1"), leg("cor_2"), leg("cor_3"), leg("grn_0"), leg("grn_1")],
			durations: [140000, 165000, 160000, 155000, 190000, 300000], durationsValid: true, headwayMs: 300000 },
		{ id: "r4o", name: "Baker Line||Northgate", number: "4 OU", color: 0x00933C, hidden: false, mode: "train",
			platforms: ["bf_g", "sp_g", "bc_g", "mu_g", "gf_g", "mh_g", "ng_g"],
			legs: [leg("grn_1o"), leg("grn_0o"), leg("cor_3o"), leg("cor_2o"), leg("cor_1o"), leg("cor_0o")],
			durations: [300000, 190000, 155000, 160000, 165000, 140000], durationsValid: true, headwayMs: 300000 },
		// GREEN EXPRESS, both directions: one long ng->bc segment the local chain covers,
		// so the drawn map suppresses it (and a journey on it lights the chain instead).
		{ id: "r5", name: "Baker Express||Baker City Central", number: "5 IN", color: 0x00933C, hidden: false, mode: "train",
			platforms: ["ng_g", "bc_g"], legs: [leg("exp_0")],
			durations: [420000], durationsValid: true, headwayMs: 900000 },
		{ id: "r5o", name: "Baker Express||Northgate", number: "5 OU", color: 0x00933C, hidden: false, mode: "train",
			platforms: ["bc_g", "ng_g"], legs: [leg("exp_0o")],
			durations: [420000], durationsValid: true, headwayMs: 900000 },
		{ id: "rA", name: "Airport Express||Airport", number: "A IN", color: 0x0039A6, hidden: false, mode: "train",
			platforms: ["ng_b", "bc_b", "rs_b", "hv_b", "ap_b"],
			legs: [leg("btr_0", "btr_1", "btr_2", "btr_3"), leg("blu_0"), leg("blu_1"), leg("blu_2")],
			durations: [560000, 210000, 380000, 150000], durationsValid: true, headwayMs: 360000 },
		// the blue outbound short-turns at Riverside — the demo deliberately keeps the
		// network directed so "travel backwards" still has no path (see planner.mjs)
		{ id: "rAo", name: "Airport Express||Riverside", number: "A OU", color: 0x0039A6, hidden: false, mode: "train",
			platforms: ["ap_b", "hv_b", "rs_b"],
			legs: [leg("blu_2o"), leg("blu_1o")],
			durations: [150000, 380000], durationsValid: true, headwayMs: 360000 },
		{ id: "rC", name: "City Connector||Airport", number: "C IN", color: 0x0039A6, hidden: false, mode: "train",
			platforms: ["ng_b", "bc_b", "rs_b", "ap_b"],
			legs: [leg("btr_0", "btr_1", "btr_2", "btr_3"), leg("blu_0"), leg("blu_1", "blu_2")],
			durations: [560000, 210000, 520000], durationsValid: true, headwayMs: 600000 },
		// durationsValid FALSE with durations.length === platforms.length: leg i's time
		// lives at i+1 (the depot-inbound-leg quirk documented in the brief)
		{ id: "rO", name: "Crosstown||Airport Terminal", number: "7", color: 0xFF6319, hidden: false, mode: "train",
			platforms: ["hc_o", "fg_o", "em_o", "ap_t"],
			legs: [leg("org_0"), leg("org_1"), leg("org_2")],
			durations: [90000, 240000, 320000, 430000], durationsValid: false, headwayMs: 480000 },
		{ id: "rR", name: "Ridge Line||South Yards", number: "1", color: 0xEE352E, hidden: false, mode: "train",
			platforms: ["rv_r", "wg_r", "fd_r", "sy_r"],
			legs: [leg("red_0"), leg("red_1"), leg("red_2")],
			durations: [230000, 260000, 220000], durationsValid: true, headwayMs: 540000 },
		{ id: "rF", name: "Harbor Ferry||Airport", number: "F", color: 0x3F7FA8, hidden: false, mode: "boat",
			platforms: ["bf_f", "he_f", "ap_tf"],
			legs: [leg("fer_0"), leg("fer_1")],
			durations: [900000, 480000], durationsValid: true, headwayMs: 1800000 },
		// empty rails on the only leg -> straight-line fallback between platform mids
		{ id: "rS", name: "Harbour Shuttle||Harbor East", number: "S", color: 0x6B3FA0, hidden: false, mode: "train",
			platforms: ["hv_b", "he_f"], legs: [{ rails: [] }],
			durations: [300000], durationsValid: true, headwayMs: 900000 },
		{ id: "rM", name: "Meadow Link||Airport Terminal", number: "M", color: 0x8B5E3C, hidden: false, mode: "train",
			platforms: ["fg_o", "em_o", "ap_t"],
			legs: [leg("mdw_0"), leg("mdw_1")],
			durations: [240000, 320000], durationsValid: true, headwayMs: 600000 },
		{ id: "rL", name: "Kransfield Loop||Kransfield", number: "IN", color: 0x808000, hidden: false, mode: "train",
			platforms: ["wl_o", "kf_o"], legs: [leg("oli_0")],
			durations: [240000], durationsValid: true, headwayMs: 600000 },
		{ id: "rLo", name: "Kransfield Loop||Willowbank", number: "OU", color: 0x7F8200, hidden: false, mode: "train",
			platforms: ["kf_o", "wl_o"], legs: [leg("oli_0o")],
			durations: [240000], durationsValid: true, headwayMs: 600000 },
		{ id: "rD", name: "Depot Move||Yard", number: "D", color: 0x8A929C, hidden: true, mode: "train",
			platforms: ["sp_g", "bf_g"], legs: [leg("grn_1")],
			durations: [300000], durationsValid: true, headwayMs: 0 },
	];

	// station parts: only the airport is split, with a 90 m concourse link
	const partsFor = (st) => {
		if (st.id === "ap") {
			return {
				parts: [
					{ id: "ap:0", name: "Lower Concourse", platforms: ["ap_b"], centroid: [1332, 50, 668], y: 50 },
					{ id: "ap:1", name: "Terminal", platforms: ["ap_t", "ap_tf"], centroid: [1400, 64, 616], y: 64 },
				],
				partWalks: [{ a: "ap:0", b: "ap:1", dist: 90 }],
				platformDistances: [
					{ a: "ap_b", b: "ap_t", dist: 90 }, { a: "ap_b", b: "ap_tf", dist: 96 },
					{ a: "ap_t", b: "ap_tf", dist: 12 },
				],
			};
		}
		const pls = st.platformIds.map((id) => platforms.find((p) => p.id === id)).filter(Boolean);
		const cx = pls.reduce((a, p) => a + p.mid[0], 0) / Math.max(1, pls.length);
		const cz = pls.reduce((a, p) => a + p.mid[2], 0) / Math.max(1, pls.length);
		const pd = [];
		for (let i = 0; i < pls.length; i++) for (let j = i + 1; j < pls.length; j++) {
			pd.push({ a: pls[i].id, b: pls[j].id, dist: Math.round(Math.hypot(pls[i].mid[0] - pls[j].mid[0], pls[i].mid[2] - pls[j].mid[2])) + 12 });
		}
		return {
			parts: [{ id: st.id + ":0", platforms: st.platformIds.slice(), centroid: [cx, 64, cz], y: 64 }],
			partWalks: [], platformDistances: pd,
		};
	};

	// EXITS: the newer mapdata field. Only two demo stations publish one, so the panel's
	// "omit the section entirely when absent" path is exercised by every other station.
	const exits = {
		// Exit A and B carry Exit Marker positions (feature 11); C is unpinned
		bc: [
			{ name: "A", destinations: ["Main St", "Transit Museum"], pins: [[602.5, 64, 440.5]] },
			{ name: "B", destinations: ["City Hall", "Baker Plaza"], pins: [[672.5, 64, 497.5]] },
			{ name: "Exit C", destinations: ["Bus terminal"] },
		],
		ap: [
			{ name: "Exit 1", destinations: ["Terminal A departures", "Car rental"] },
			{ name: "Exit 2", destinations: ["Terminal B", "Long-stay parking"] },
		],
	};
	// Northgate's explicit step-free list (see the platform table above)
	const accessiblePlatforms = { ng: ["ng_g"] };
	/* STATION LAYOUT (feature 12): Baker City Central as a scan would publish it. Exit A
	 * goes down stairs through the gates (with a lift as the step-free way round); Exit B
	 * is a ramp; the two platforms are one flight up and one down apart. */
	const layouts = {
		bc: {
			scannedAt: 0,
			anchors: [
				{ id: "exit:A", kind: "exit", name: "A", pos: [602.5, 64, 440.5], stepFree: "some", lift: true,
					stepFreeTo: ["bc_g"], reaches: ["bc_g", "bc_b"] },
				{ id: "exit:B", kind: "exit", name: "B", pos: [672.5, 64, 497.5], stepFree: "some", stepFreeTo: ["bc_g"], reaches: ["bc_g"] },
				{ id: "fare:0", kind: "fare", name: "", pos: [626, 56, 458], usedBy: ["exit:A", "exit:B"] },
				{ id: "platform:bc_g", kind: "platform", name: "1", pos: [636, 56, 468] },
				{ id: "platform:bc_b", kind: "platform", name: "3", pos: [634, 56, 468] },
			],
			links: [
				{ from: "exit:A", to: "platform:bc_g", meters: 55, extraSeconds: 3, stepFree: false,
					legs: [{ kind: "walk", meters: 8, dy: 0 }, { kind: "stairs", meters: 12, dy: -8 }, { kind: "walk", meters: 15, dy: 0 },
						{ kind: "fare", meters: 0, dy: 0, seconds: 3, at: "fare:0" }, { kind: "walk", meters: 20, dy: 0 }],
					path: [[602.5, 64, 440.5], [610, 64, 446], [618, 56, 452], [628, 56, 462], [636, 56, 466]],
					stepFreeAlt: { meters: 80, extraSeconds: 19, stepFree: true,
						legs: [{ kind: "walk", meters: 30, dy: 0 }, { kind: "lift", meters: 0, dy: -8, seconds: 16 },
							{ kind: "walk", meters: 30, dy: 0 }, { kind: "fare", meters: 0, dy: 0, seconds: 3, at: "fare:0" }, { kind: "walk", meters: 20, dy: 0 }],
						path: [[602.5, 64, 440.5], [625, 64, 440], [625, 56, 440], [636, 56, 466]] } },
				{ from: "exit:A", to: "platform:bc_b", meters: 57, extraSeconds: 3, stepFree: false,
					legs: [{ kind: "walk", meters: 8, dy: 0 }, { kind: "stairs", meters: 12, dy: -8 }, { kind: "walk", meters: 17, dy: 0 },
						{ kind: "fare", meters: 0, dy: 0, seconds: 3, at: "fare:0" }, { kind: "walk", meters: 20, dy: 0 }],
					path: [[602.5, 64, 440.5], [618, 56, 452], [634, 56, 466]] },
				{ from: "exit:B", to: "platform:bc_g", meters: 60, extraSeconds: 3, stepFree: true,
					legs: [{ kind: "walk", meters: 25, dy: -8 }, { kind: "fare", meters: 0, dy: 0, seconds: 3, at: "fare:0" }, { kind: "walk", meters: 35, dy: 0 }],
					path: [[672.5, 64, 497.5], [650, 56, 480], [636, 56, 470]] },
				{ from: "platform:bc_g", to: "platform:bc_b", meters: 14, extraSeconds: 0, stepFree: false,
					legs: [{ kind: "stairs", meters: 5, dy: 5 }, { kind: "walk", meters: 4, dy: 0 }, { kind: "stairs", meters: 5, dy: -5 }],
					path: [[636, 56, 468], [635, 61, 470], [634, 56, 468]],
					stepFreeAlt: { meters: 40, extraSeconds: 32, stepFree: true,
						legs: [{ kind: "walk", meters: 10, dy: 0 }, { kind: "lift", meters: 0, dy: 5, seconds: 14.5 },
							{ kind: "walk", meters: 20, dy: 0 }, { kind: "lift", meters: 0, dy: -5, seconds: 14.5 }, { kind: "walk", meters: 10, dy: 0 }],
						path: [[636, 56, 468], [640, 56, 474], [630, 61, 474], [634, 56, 468]] } },
			],
			platformStepFree: { bc_g: true, bc_b: false },
			warnings: [],
		},
	};

	const mdStations = stations.map((st) => {
		const extra = partsFor(st);
		return {
			id: st.id, name: st.name, color: st.color, accessible: st.accessible,
			...(exits[st.id] ? { exits: exits[st.id] } : {}),
			...(layouts[st.id] ? { layout: layouts[st.id] } : {}),
			...(accessiblePlatforms[st.id] ? { accessiblePlatforms: accessiblePlatforms[st.id] } : {}),
			platforms: st.platformIds.map((id) => {
				const p = platforms.find((q) => q.id === id);
				return { id, mid: p.mid, accessible: p.accessible, dwellMs: p.dwellMs };
			}),
			...extra,
		};
	});

	return {
		network: {
			schemaVersion: 1, dimension: "demo:overworld", dimensionIndex: 0,
			dimensions: ["demo:overworld"], rails, stations, platforms, routes,
		},
		mapdata: {
			schemaVersion: 1, routes: mdRoutes, stations: mdStations,
			/* THROUGH RUNNING (feature 7). The blue A's Harborview working carries on as
			 * the purple S shuttle to Harbor East: same train, same seat, different
			 * bullet — which is exactly the case the planner must not price as a
			 * transfer, and the itinerary must draw as a "Continues as S" note. */
			throughRuns: [{ from: "rA", to: "rS", platform: "hv_b" }],
			/* PLACES (feature 11): a landmark by Baker City Central's Exit A, a park by
			 * its Exit B, a district label over the old town, and a stadium out east. */
			places: [
				{ id: "p_museum", name: "Transit Museum", category: "landmark", color: 0xE0A21B,
					description: "Retired cars from every line.", pos: [586.5, 64, 424.5], radius: 12 },
				{ id: "p_plaza", name: "Baker Plaza", category: "park", color: 0x3F9A4E,
					pos: [700.5, 64, 520.5], radius: 20 },
				{ id: "p_oldtown", name: "Old Town", category: "district", color: 0x6B6B78,
					pos: [760.5, 64, 380.5], radius: 90 },
				{ id: "p_stadium", name: "Harbor Stadium", category: "sports", color: 0x2E8FD0,
					pos: [1250.5, 64, 720.5], radius: 30 },
			],
		},
	};
}

/**
 * The demo's satellite index (feature 5). Four 512-block tiles on the documented grid
 * (origins are multiples of 512) covering x 512..1536, z 0..1024 — which is the demo
 * city's own footprint, so switching Basemap to Satellite in ?demo=1 really does put
 * imagery under the network.
 */
function demoSatmeta() {
	return {
		available: true, dimension: "demo:overworld", scannedAt: now(),
		scale: 2, tileSamples: 256, originX: 0, originZ: 0,
		tiles: [[1, 0], [2, 0], [1, 1], [2, 1]],
		bbox: [512, 0, 1536, 1024],
		mask: true,
	};
}

/** Where the demo river runs: its centre line as a function of z. */
const demoRiverX = (z) => 940 + 60 * Math.sin(z / 260) + z * 0.30;

/**
 * One synthetic CLASS-MASK tile in the server's exact encoding (class code in the red
 * channel, opaque where scanned): water along the demo river, an island in the harbor,
 * a few woodland patches. Styled by the same maskTileCanvas() path the real tiles use.
 */
function demoMaskTile(tx, tz) {
	const meta = state.satmeta;
	if (!meta) return null;
	const n = meta.tileSamples;
	const cv = document.createElement("canvas");
	cv.width = n; cv.height = n;
	const g = cv.getContext("2d");
	if (!g || typeof g.createImageData !== "function") return null;
	const img = g.createImageData(n, n);
	if (!img || !img.data) return null;
	const d = img.data;
	for (let pz = 0; pz < n; pz++) {
		for (let px = 0; px < n; px++) {
			const [wx, wz] = satWorldOf(meta, tx, tz, px, pz);
			const o = (pz * n + px) * 4;
			const dx = Math.abs(wx - demoRiverX(wz));
			const island = Math.hypot(wx - 1490, wz - 925) < 34;
			let cls = 6;                                                   // plain land
			if (dx < 46 && !island) cls = 1;                                // water
			else if (((wx * 0.004) | 0) % 5 === 0 && ((wz * 0.004) | 0) % 3 === 0) cls = 2; // woodland
			d[o] = cls; d[o + 1] = 0; d[o + 2] = 0; d[o + 3] = 255;
		}
	}
	g.putImageData(img, 0, 0);
	return cv;
}

/**
 * One synthetic tile, painted through the SAME satWorldOf() the renderer places it with —
 * so if the tile maths were wrong the demo's river would visibly disagree with the
 * schematic basemap's own mask tile of the same river. Vanilla-ish greens and browns, a river
 * running where demoMaskTile()'s water runs, and a canvas returned directly (a canvas is a
 * valid drawImage source, so nothing has to round-trip through a data URL).
 *
 * Lazy: only ever called while the satellite basemap is actually being drawn.
 */
function demoSatTile(tx, tz) {
	const meta = state.satmeta;
	if (!meta) return null;
	const n = meta.tileSamples;
	const cv = document.createElement("canvas");
	cv.width = n; cv.height = n;
	const g = cv.getContext("2d");
	if (!g || typeof g.createImageData !== "function") return null;
	const img = g.createImageData(n, n);
	if (!img || !img.data) return null;
	const d = img.data;
	const riverX = demoRiverX;
	for (let pz = 0; pz < n; pz++) {
		for (let px = 0; px < n; px++) {
			const [wx, wz] = satWorldOf(meta, tx, tz, px, pz);
			const o = (pz * n + px) * 4;
			const grain = ((Math.sin(wx * 0.37) + Math.sin(wz * 0.29) + Math.sin((wx + wz) * 0.11)) / 3) * 16;
			const dx = Math.abs(wx - riverX(wz));
			let r, gg, b;
			if (dx < 46) { r = 48; gg = 84; b = 122; }                       // water
			else if (dx < 60) { r = 176; gg = 162; b = 118; }                // sand
			else if (((wx * 0.013) | 0) % 7 === 0 || ((wz * 0.013) | 0) % 9 === 0) {
				r = 122; gg = 118; b = 112;                                    // roads
			} else if (((wx * 0.006) | 0) % 3 === 0 && ((wz * 0.006) | 0) % 4 === 0) {
				r = 138; gg = 124; b = 104;                                    // built-up
			} else { r = 86; gg = 118; b = 62; }                             // grass
			d[o] = clamp(r + grain, 0, 255);
			d[o + 1] = clamp(gg + grain, 0, 255);
			d[o + 2] = clamp(b + grain, 0, 255);
			d[o + 3] = 255;
		}
	}
	g.putImageData(img, 0, 0);
	return cv;
}

/* ---------------------------------------------------------------------------- */

boot();
