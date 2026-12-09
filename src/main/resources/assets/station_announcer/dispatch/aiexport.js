/*
 * aiexport.js — "Save as .ai" for both dispatch maps (Map+ and the dispatch track map).
 *
 * WHAT THE FILE IS. A modern .ai is a PDF with Illustrator's private data inside, which
 * cannot be written by hand. Tested against Illustrator 2027 (31.0):
 *   - an SVG renamed .ai opens as a block of TEXT (the source code);
 *   - a hand-written PDF with Optional Content Groups opens as ONE layer, fill and stroke
 *     split into separate paths;
 *   - a plain-text "Illustrator 10" PostScript-style file opens as a real document with
 *     nested layers, object names, global process swatches, live strokes and point text.
 * So `toAI()` writes the third. Two things Illustrator does on opening such a file: the
 * title gets "[Converted]", and text arrives as legacy text — the "Update" button in the
 * dialog it shows (or Type > Legacy Text > Update All Legacy Text) makes it ordinary live
 * text, one object per label, at the same position. `toSVG()` writes the same document as
 * an SVG with Illustrator's layer attributes (i:layer) for everything else that reads SVG.
 *
 * WHAT IS IN HERE.
 *   Doc        layers > sublayers > groups > paths / text, in page points, y DOWN.
 *   Recorder   a stand-in for a canvas 2D context: the maps' own draw functions run
 *              against it, so the exported geometry IS the drawn geometry. The draw
 *              functions say where objects go and what they are called through `g.ai`.
 *   terrain    the basemap's class-mask tiles traced into closed vector shapes.
 *
 * No dependencies; works from file:// (the offline copy inlines this file).
 */
(function (root) {
"use strict";

/* ============================================================================
 * 1. document model
 * ========================================================================== */

function Doc(opts) {
	opts = opts || {};
	this.width = Math.max(1, +opts.width || 1000);
	this.height = Math.max(1, +opts.height || 1000);
	this.title = String(opts.title || "Map");
	this.children = [];                   // top-level layers, bottom first
	this.swatches = [];                   // [{name, hex}] global process colours
	this._swatchByHex = new Map();
	this._swatchNames = new Set();
}

function container(kind, name, visible) {
	return { kind, name: String(name || ""), visible: visible !== false, locked: false, children: [] };
}

/** The (sub)layer at `path` — an array of names — created on first use, in call order. */
Doc.prototype.layer = function (path, opts) {
	let list = this.children, node = null;
	for (const name of Array.isArray(path) ? path : [path]) {
		node = list.find((c) => c.kind === "layer" && c.name === name);
		if (!node) { node = container("layer", name); list.push(node); }
		list = node.children;
	}
	if (opts && opts.visible === false) node.visible = false;
	if (opts && opts.locked) node.locked = true;
	return node;
};

/** A named global swatch; the same colour asked twice gives the same swatch. */
Doc.prototype.swatch = function (name, hex) {
	hex = normHex(hex);
	if (!hex) return null;
	const have = this._swatchByHex.get(hex);
	if (have) return have;
	let n = String(name || hex).replace(/[()\\\r\n]/g, " ").trim() || hex, k = 2;
	const base = n;
	while (this._swatchNames.has(n)) n = base + " " + k++;
	const sw = { name: n, hex };
	this.swatches.push(sw);
	this._swatchByHex.set(hex, sw);
	this._swatchNames.add(n);
	return sw;
};

Doc.prototype.swatchFor = function (hex) {
	return this._swatchByHex.get(normHex(hex)) || null;
};

/** Adds a group to a layer / group and returns it. */
Doc.group = function (parent, name) {
	const g = container("group", name);
	parent.children.push(g);
	return g;
};

/**
 * Adds a path. `subs` = [{pts, closed}], a point is [x, y] or a cubic
 * [c1x, c1y, c2x, c2y, x, y]. Style: fill / stroke (hex or null), width, cap, join,
 * dash, opacity, evenOdd, fillSwatch / strokeSwatch (from doc.swatch).
 */
Doc.path = function (parent, name, subs, style) {
	const obj = Object.assign({ kind: "path", name: String(name || ""), subs }, style || {});
	parent.children.push(obj);
	return obj;
};

Doc.polyline = function (parent, name, pts, style) {
	return Doc.path(parent, name, [{ pts, closed: false }], style);
};

Doc.polygon = function (parent, name, pts, style) {
	return Doc.path(parent, name, [{ pts, closed: true }], style);
};

const KAPPA = 0.5522847498;

function circleSub(cx, cy, r) {
	const k = r * KAPPA;
	return { closed: true, pts: [
		[cx + r, cy],
		[cx + r, cy + k, cx + k, cy + r, cx, cy + r],
		[cx - k, cy + r, cx - r, cy + k, cx - r, cy],
		[cx - r, cy - k, cx - k, cy - r, cx, cy - r],
		[cx + k, cy - r, cx + r, cy - k, cx + r, cy],
	] };
}

/** A real 4-point circle. */
Doc.circle = function (parent, name, cx, cy, r, style) {
	return Doc.path(parent, name, [circleSub(cx, cy, r)], style);
};

function roundRectSub(x, y, w, h, r) {
	r = Math.max(0, Math.min(r || 0, w / 2, h / 2));
	if (!r) return { closed: true, pts: [[x, y], [x + w, y], [x + w, y + h], [x, y + h]] };
	const k = r * (1 - KAPPA);
	return { closed: true, pts: [
		[x + r, y], [x + w - r, y],
		[x + w - k, y, x + w, y + k, x + w, y + r], [x + w, y + h - r],
		[x + w, y + h - k, x + w - k, y + h, x + w - r, y + h], [x + r, y + h],
		[x + k, y + h, x, y + h - k, x, y + h - r], [x, y + r],
		[x, y + k, x + k, y, x + r, y],
	] };
}

Doc.rect = function (parent, name, x, y, w, h, style, radius) {
	return Doc.path(parent, name, [roundRectSub(x, y, w, h, radius || 0)], style);
};

/**
 * Point text. style: size, weight (400..900), align left|center|right, fill, opacity, and
 * optionally face sans|cond|serif, italic, tracking (extra space per letter, points) and
 * rotate (radians, clockwise on the page, about the anchor).
 */
Doc.text = function (parent, name, x, y, text, style) {
	const obj = Object.assign({ kind: "text", name: String(name || ""), x, y, text: String(text) },
		{ size: 12, weight: 600, align: "left", fill: "#000000" }, style || {});
	parent.children.push(obj);
	return obj;
};

/* ============================================================================
 * 2. small helpers
 * ========================================================================== */

/** "#abc", "#aabbcc", "#aabbccdd", "rgb()/rgba()" -> {hex, alpha} or null. */
function parseColor(c) {
	if (c == null) return null;
	const s = String(c).trim().toLowerCase();
	let m;
	if ((m = /^#([0-9a-f]{3})$/.exec(s))) {
		return { hex: "#" + m[1].split("").map((ch) => ch + ch).join(""), alpha: 1 };
	}
	if ((m = /^#([0-9a-f]{6})([0-9a-f]{2})?$/.exec(s))) {
		return { hex: "#" + m[1], alpha: m[2] ? parseInt(m[2], 16) / 255 : 1 };
	}
	if ((m = /^rgba?\(([^)]+)\)$/.exec(s))) {
		const p = m[1].split(/[\s,\/]+/).filter(Boolean).map(Number);
		if (p.length >= 3 && p.slice(0, 3).every(Number.isFinite)) {
			const h = (v) => Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, "0");
			return { hex: "#" + h(p[0]) + h(p[1]) + h(p[2]), alpha: p.length > 3 && Number.isFinite(p[3]) ? p[3] : 1 };
		}
	}
	if (s === "white") return { hex: "#ffffff", alpha: 1 };
	if (s === "black") return { hex: "#000000", alpha: 1 };
	return null;
}

function normHex(c) {
	const p = parseColor(c);
	return p ? p.hex : null;
}

function rgb01(hex) {
	const h = normHex(hex) || "#000000";
	return [parseInt(h.slice(1, 3), 16) / 255, parseInt(h.slice(3, 5), 16) / 255, parseInt(h.slice(5, 7), 16) / 255];
}

const num = (v) => {
	const r = Math.round(v * 100) / 100;
	return Object.is(r, -0) ? "0" : String(r);
};

/* Mac Roman, 0x80..0xFF — the encoding legacy Illustrator text and names are stored in. */
const MAC_ROMAN = "ÄÅÇÉÑÖÜáàâäãåçéèêëíìîïñóòôöõúùûü†°¢£§•¶ß®©™´¨≠ÆØ∞±≤≥¥µ∂∑∏π∫ªºΩæø¿¡¬√ƒ≈∆«»… ÀÃÕŒœ–—“”‘’÷◊ÿŸ⁄€‹›ﬁﬂ‡·‚„‰ÂÊÁËÈÍÎÏÌÓÔÒÚÛÙıˆ˜¯˘˙˚¸˝˛ˇ";
const MAC_INDEX = new Map();
for (let i = 0; i < MAC_ROMAN.length; i++) MAC_INDEX.set(MAC_ROMAN[i], 0x80 + i);

/** A PostScript string body: ASCII as is, Mac Roman as octal, anything else unaccented or "?". */
function psString(text) {
	let out = "";
	for (const ch of String(text)) {
		const code = ch.codePointAt(0);
		if (ch === "(" || ch === ")" || ch === "\\") out += "\\" + ch;
		else if (code >= 32 && code < 127) out += ch;
		else if (ch === "\n" || ch === "\r" || ch === "\t") out += " ";
		else if (MAC_INDEX.has(ch)) out += "\\" + MAC_INDEX.get(ch).toString(8).padStart(3, "0");
		else {
			const plain = ch.normalize ? ch.normalize("NFD").replace(/[̀-ͯ]/g, "") : ch;
			out += plain && plain !== ch && /^[\x20-\x7e]+$/.test(plain) ? plain.replace(/[()\\]/g, "") : "?";
		}
	}
	return out;
}

const xml = (s) => String(s).replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");

/**
 * The fonts the exported text asks for (PostScript names; Helvetica Neue — condensed faces
 * included — and Times ship with macOS). face: sans (default) | cond | serif.
 */
function fontFor(weight, face, italic) {
	if (face === "cond") return weight >= 800 ? "HelveticaNeue-CondensedBlack" : "HelveticaNeue-CondensedBold";
	if (face === "serif") return weight >= 600 ? (italic ? "Times-BoldItalic" : "Times-Bold") : (italic ? "Times-Italic" : "Times-Roman");
	if (italic) return weight >= 600 ? "HelveticaNeue-BoldItalic" : weight >= 500 ? "HelveticaNeue-MediumItalic" : "HelveticaNeue-Italic";
	return weight >= 600 ? "HelveticaNeue-Bold" : weight >= 500 ? "HelveticaNeue-Medium" : "HelveticaNeue";
}

/** CSS font shorthand for a face (what the browser measures and what map.js draws with). */
function cssFont(size, weight, face, italic) {
	const w = face === "cond" ? (weight >= 800 ? 900 : 700) : weight >= 600 ? 700 : weight >= 500 ? 500 : 400;
	const fam = face === "serif" ? "Times, 'Times New Roman', serif" : '"Helvetica Neue", Helvetica, Arial, sans-serif';
	return (italic ? "italic " : "") + (face === "cond" ? "condensed " : "") + w + " " + size + "px " + fam;
}

/** How wide a label is in its font, in points (the browser measures the same Helvetica Neue). */
let measureCtx;
function textWidth(text, size, weight, face, italic, tracking) {
	if (measureCtx === undefined) {
		try { measureCtx = typeof document !== "undefined" ? document.createElement("canvas").getContext("2d") : null; } catch (e) { measureCtx = null; }
	}
	const extra = (tracking || 0) * Math.max(0, String(text).length - 1);
	if (!measureCtx) return String(text).length * size * (face === "cond" ? 0.46 : 0.56) + extra;
	measureCtx.font = cssFont(size, weight, face, italic);
	if ("letterSpacing" in measureCtx) measureCtx.letterSpacing = "0px";
	return measureCtx.measureText(String(text)).width + extra;
}

/* ============================================================================
 * 3. the .ai writer (plain-text Illustrator 10 format)
 * ========================================================================== */

const LAYER_COLORS = [[79, 128, 255], [255, 79, 79], [79, 255, 79], [79, 79, 255], [255, 255, 79],
	[255, 79, 255], [79, 255, 255], [128, 128, 128], [0, 0, 0], [255, 128, 0]];

Doc.prototype.toAI = function () {
	const doc = this, W = this.width, H = this.height;
	const out = [];
	const Y = (y) => H - y;
	const fonts = new Set();
	(function scan(list) {
		for (const c of list) {
			if (c.kind === "text") fonts.add(fontFor(c.weight, c.face, c.italic));
			else if (c.children) scan(c.children);
		}
	})(this.children);
	let layerCount = 0;
	(function count(list) { for (const c of list) if (c.kind === "layer") { layerCount++; count(c.children); } })(this.children);

	out.push("%!PS-Adobe-3.0 ");
	out.push("%%Creator: Adobe Illustrator(R) 10.0");
	out.push("%%AI8_CreatorVersion: 10.0");
	out.push("%%For: (Station Announcer dispatch) ()");
	out.push("%%Title: (" + psString(this.title) + ")");
	out.push("%%BoundingBox: 0 0 " + Math.ceil(W) + " " + Math.ceil(H));
	out.push("%%HiResBoundingBox: 0 0 " + num(W) + " " + num(H));
	out.push("%%DocumentProcessColors: Cyan Magenta Yellow Black");
	if (fonts.size) {
		const list = [...fonts];
		out.push("%%DocumentFonts: " + list[0]);
		for (const f of list.slice(1)) out.push("%%+ " + f);
		out.push("%%DocumentNeededFonts: " + list[0]);
		for (const f of list.slice(1)) out.push("%%+ " + f);
	}
	out.push("%AI5_FileFormat 6.0");
	out.push("%AI3_ColorUsage: Color");
	out.push("%AI7_ImageSettings: 0");
	this.swatches.forEach((sw, i) => {
		const c = rgb01(sw.hex);
		out.push((i ? "%%+ " : "%%RGBProcessColor: ") + c.map(num4).join(" ") + " (" + psString(sw.name) + ")");
	});
	// Illustrator reads the artboard off the template box, half a point off the page centre
	out.push("%AI3_TemplateBox: " + num(W / 2 + 0.5) + " " + num(H / 2 - 0.5) + " " + num(W / 2 + 0.5) + " " + num(H / 2 - 0.5));
	out.push("%AI3_TileBox: 0 0 " + num(W) + " " + num(H));
	out.push("%AI3_DocumentPreview: None");
	out.push("%AI5_ArtSize: " + num(W) + " " + num(H));
	out.push("%AI5_RulerUnits: 2");
	out.push("%AI9_ColorModel: 1");
	out.push("%AI5_ArtFlags: 0 0 0 1 0 0 1 0 0");
	out.push("%AI5_TargetResolution: 800");
	out.push("%AI5_NumLayers: " + layerCount);
	out.push("%AI5_OpenViewLayers: " + "7".repeat(Math.max(1, layerCount)));
	out.push("%%PageOrigin:0 0");
	out.push("%AI9_Flatten: 1");
	out.push("%%EndComments");
	out.push("%%BeginProlog");
	out.push("%%EndProlog");
	out.push("%%BeginSetup");
	for (const f of fonts) {
		out.push("%%IncludeFont: " + f);
		out.push("%AI3_BeginEncoding: _" + f + " " + f);
		out.push("[/_" + f + "/" + f + " 0 0 1 TZ");
		out.push("%AI3_EndEncoding AdobeType");
	}
	if (this.swatches.length) {
		out.push("%AI5_BeginPalette");
		out.push("0 0 Pb");
		for (const sw of this.swatches) {
			out.push(rgb01(sw.hex).map(num4).join(" ") + " (" + psString(sw.name) + ") 0 1 Xx");
			out.push("(" + psString(sw.name) + ")");
			out.push("Pc");
		}
		out.push("PB");
		out.push("%AI5_EndPalette");
	}
	out.push("%%EndSetup");

	let layerIndex = 0;
	const nameOf = (name) => {
		if (!name) return;
		out.push("%_/ArtDictionary :");
		out.push("%_/XMLUID : (" + psString(name) + ") ; (AI10_ArtUID) ,");
		out.push("%_;");
		out.push("%_");
	};
	const paint = (kind, hex, swatch) => {
		const c = rgb01(hex).map(num4).join(" ");
		if (swatch) out.push(c + " (" + psString(swatch.name) + ") 0 1 " + (kind === "fill" ? "Xx" : "XX"));
		else out.push(c + " " + (kind === "fill" ? "Xa" : "XA"));
	};
	const opacity = (o) => { out.push("0 " + num4(o == null ? 1 : Math.max(0, Math.min(1, o))) + " 0 0 0 Xy"); };
	const subpath = (sub, op) => {
		const pts = sub.pts;
		if (!pts || pts.length < 2) return;
		const p0 = pts[0];
		const x0 = p0[p0.length - 2], y0 = p0[p0.length - 1];
		out.push(num(x0) + " " + num(Y(y0)) + " m");
		for (let i = 1; i < pts.length; i++) {
			const p = pts[i];
			if (p.length >= 6) out.push(num(p[0]) + " " + num(Y(p[1])) + " " + num(p[2]) + " " + num(Y(p[3])) + " " + num(p[4]) + " " + num(Y(p[5])) + " C");
			else out.push(num(p[0]) + " " + num(Y(p[1])) + " L");
		}
		if (sub.closed) {
			const last = pts[pts.length - 1];
			const lx = last[last.length - 2], ly = last[last.length - 1];
			if (Math.abs(lx - x0) > 0.005 || Math.abs(ly - y0) > 0.005) out.push(num(x0) + " " + num(Y(y0)) + " L");
		}
		out.push(op(sub.closed));
	};
	const writePath = (o) => {
		const subs = (o.subs || []).filter((s) => s.pts && s.pts.length >= 2);
		if (!subs.length || (!o.fill && !o.stroke)) return;
		const faded = o.opacity != null && o.opacity < 0.995;
		if (faded) opacity(o.opacity);
		if (o.fill) { out.push("0 O"); paint("fill", o.fill, o.fillSwatch); }
		if (o.stroke) {
			out.push("0 R");
			paint("stroke", o.stroke, o.strokeSwatch);
			const cap = o.cap === "round" ? 1 : o.cap === "square" ? 2 : 0;
			const join = o.join === "round" ? 1 : o.join === "bevel" ? 2 : 0;
			const dash = o.dash && o.dash.length ? o.dash.map(num).join(" ") : "";
			out.push(cap + " J " + join + " j " + num(Math.max(0.01, o.width || 1)) + " w 4 M [" + dash + "]0 d");
		}
		out.push((o.evenOdd ? 1 : 0) + " XR");
		const op = (closed) => o.fill && o.stroke ? (closed ? "b" : "B") : o.fill ? (closed ? "f" : "F") : (closed ? "s" : "S");
		if (subs.length > 1) {
			out.push("*u");
			for (const s of subs) subpath(s, op);
			out.push("*U");
		} else subpath(subs[0], op);
		nameOf(o.name);
		if (faded) opacity(1);
	};
	const writeText = (o) => {
		if (!o.text) return;
		const faded = o.opacity != null && o.opacity < 0.995;
		if (faded) opacity(o.opacity);
		// Illustrator 2027 sets legacy point text from its left end whatever its alignment says
		// (a centred pill label started at the pill's middle and ran under the next pill), so
		// every label is written left-aligned from where its left end really is.
		const w = o.align === "center" || o.align === "right" ? textWidth(o.text, o.size, o.weight, o.face, o.italic, o.tracking) : 0;
		const back = o.align === "center" ? w / 2 : o.align === "right" ? w : 0;
		const rc = Math.cos(o.rotate || 0), rs = Math.sin(o.rotate || 0);
		const x0 = o.x - back * rc, y0 = o.y - back * rs;
		out.push("0 To");
		// page y runs up in Illustrator: a clockwise turn on screen is a negative angle there
		out.push(num4(rc) + " " + num4(-rs) + " " + num4(rs) + " " + num4(rc) + " " + num(x0) + " " + num(Y(y0)) + " 0 Tp");
		out.push("TP");
		out.push("0 Tr");
		out.push("0 O");
		paint("fill", o.fill || "#000000", o.fillSwatch);
		out.push("/_" + fontFor(o.weight, o.face, o.italic) + " " + num(o.size) + " Tf");
		out.push("0 Ts");
		out.push("100 Tz");
		out.push(Math.round((o.tracking || 0) / (o.size || 1) * 1000) + " Tt");
		out.push("0 TA");
		out.push("0 0 5 TC");
		out.push("100 100 200 TW");
		out.push("0 0 0 Ti");
		out.push("0 Ta");
		out.push("0 Tq");
		out.push("0 0 Tl");
		out.push("0 Tc");
		out.push("0 Tw");
		out.push("(" + psString(o.text) + ") Tx");
		out.push("(\\r) TX");
		out.push("TO");
		nameOf(o.name);
		if (faded) opacity(1);
	};
	const write = (node) => {
		if (node.kind === "layer") {
			const col = LAYER_COLORS[layerIndex % LAYER_COLORS.length];
			const vis = node.visible ? 1 : 0;
			out.push("%AI5_BeginLayer");
			out.push(vis + " 1 " + (node.locked ? 0 : 1) + " 1 0 0 " + vis + " " + layerIndex + " " + col.join(" ") + " 0 50 0 Lb");
			out.push("(" + psString(node.name) + ") Ln");
			out.push("0 A");
			layerIndex++;
			for (const c of node.children) write(c);
			out.push("LB");
			out.push("%AI5_EndLayer--");
		} else if (node.kind === "group") {
			if (!node.children.length) return;
			out.push("u");
			for (const c of node.children) write(c);
			out.push("U");
			nameOf(node.name);
		} else if (node.kind === "path") writePath(node);
		else if (node.kind === "text") writeText(node);
	};
	for (const l of this.children) write(l);
	out.push("%%PageTrailer");
	out.push("gsave annotatepage grestore showpage");
	out.push("%%Trailer");
	out.push("%%EOF");
	return out.join("\n") + "\n";
};

function num4(v) {
	const r = Math.round(v * 10000) / 10000;
	return String(r);
}

/* ============================================================================
 * 4. the SVG writer (Illustrator layer conventions)
 * ========================================================================== */

Doc.prototype.toSVG = function () {
	const out = [];
	const used = new Map();
	const idOf = (name) => {
		if (!name) return "";
		// Illustrator shows the id as the object name; a repeated name gets "_N_", which it strips
		const n = (used.get(name) || 0) + 1;
		used.set(name, n);
		return ' id="' + xml(n > 1 ? name + "_" + n + "_" : name) + '"';
	};
	const d = (subs) => subs.filter((s) => s.pts && s.pts.length >= 2).map((s) => {
		let str = "";
		s.pts.forEach((p, i) => {
			if (i === 0) str += "M" + num(p[p.length - 2]) + " " + num(p[p.length - 1]);
			else if (p.length >= 6) str += "C" + p.slice(0, 6).map(num).join(" ");
			else str += "L" + num(p[0]) + " " + num(p[1]);
		});
		return str + (s.closed ? "Z" : "");
	}).join("");
	const write = (node, ind) => {
		if (node.kind === "layer" || node.kind === "group") {
			if (node.kind === "group" && !node.children.length) return;
			out.push(ind + "<g" + idOf(node.name) + (node.kind === "layer" ? ' i:layer="yes"' : "")
				+ (node.visible ? "" : ' display="none"') + ">");
			for (const c of node.children) write(c, ind + " ");
			out.push(ind + "</g>");
		} else if (node.kind === "path") {
			const dd = d(node.subs || []);
			if (!dd || (!node.fill && !node.stroke)) return;
			let a = ' fill="' + (node.fill || "none") + '"';
			if (node.fill && node.evenOdd) a += ' fill-rule="evenodd"';
			if (node.stroke) {
				a += ' stroke="' + node.stroke + '" stroke-width="' + num(node.width || 1) + '"';
				if (node.cap && node.cap !== "butt") a += ' stroke-linecap="' + node.cap + '"';
				if (node.join && node.join !== "miter") a += ' stroke-linejoin="' + node.join + '"';
				if (node.dash && node.dash.length) a += ' stroke-dasharray="' + node.dash.map(num).join(" ") + '"';
			}
			if (node.opacity != null && node.opacity < 0.995) a += ' opacity="' + num(node.opacity) + '"';
			out.push(ind + "<path" + idOf(node.name) + a + ' d="' + dd + '"/>');
		} else if (node.kind === "text" && node.text) {
			const fam = node.face === "cond" ? "'HelveticaNeue-CondensedBlack', 'Helvetica Neue', 'Arial Narrow', sans-serif"
				: node.face === "serif" ? "'Times-Roman', Times, 'Times New Roman', serif"
				: "'Helvetica Neue', Helvetica, Arial, sans-serif";
			const fw = node.face === "cond" ? (node.weight >= 800 ? "900" : "bold")
				: node.weight >= 600 ? "bold" : node.weight >= 500 ? "500" : "normal";
			out.push(ind + "<text" + idOf(node.name) + ' x="' + num(node.x) + '" y="' + num(node.y) + '"'
				+ ' font-family="' + fam + '" font-weight="' + fw + '"'
				+ (node.face === "cond" ? ' font-stretch="condensed"' : "")
				+ (node.italic ? ' font-style="italic"' : "")
				+ (node.tracking ? ' letter-spacing="' + num(node.tracking) + '"' : "")
				+ (node.rotate ? ' transform="rotate(' + num(node.rotate * 180 / Math.PI) + " " + num(node.x) + " " + num(node.y) + ')"' : "")
				+ ' font-size="' + num(node.size) + '" fill="' + (node.fill || "#000000") + '"'
				+ (node.align === "center" ? ' text-anchor="middle"' : node.align === "right" ? ' text-anchor="end"' : "")
				+ (node.opacity != null && node.opacity < 0.995 ? ' opacity="' + num(node.opacity) + '"' : "")
				+ ' xml:space="preserve">' + xml(node.text) + "</text>");
		}
	};
	out.push('<?xml version="1.0" encoding="UTF-8"?>');
	out.push('<svg version="1.1" xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink"'
		+ ' xmlns:i="http://ns.adobe.com/AdobeIllustrator/10.0/" x="0px" y="0px" width="' + num(this.width) + 'px" height="'
		+ num(this.height) + 'px" viewBox="0 0 ' + num(this.width) + " " + num(this.height) + '">');
	out.push("<title>" + xml(this.title) + "</title>");
	for (const l of this.children) write(l, "");
	out.push("</svg>");
	return out.join("\n") + "\n";
};

/** A readable outline of the document: layers, sublayers and what they hold. */
Doc.prototype.outline = function () {
	const lines = [];
	const walk = (node, ind) => {
		let paths = 0, texts = 0, groups = 0;
		for (const c of node.children) { if (c.kind === "path") paths++; else if (c.kind === "text") texts++; else if (c.kind === "group") groups++; }
		const parts = [];
		if (paths) parts.push(paths + " path" + (paths > 1 ? "s" : ""));
		if (texts) parts.push(texts + " text");
		if (groups) parts.push(groups + " group" + (groups > 1 ? "s" : ""));
		lines.push(ind + node.name + (node.visible ? "" : " (hidden)") + (parts.length ? " — " + parts.join(", ") : ""));
		for (const c of node.children) if (c.kind === "layer") walk(c, ind + "  ");
	};
	for (let i = this.children.length - 1; i >= 0; i--) walk(this.children[i], "");
	return lines.join("\n");
};

/* ============================================================================
 * 5. Recorder: a canvas 2D context that writes into a Doc
 * ========================================================================== */

/**
 * The maps' draw functions take a 2D context; given a Recorder they produce document
 * objects instead of pixels. Where an object goes is said through `g.ai`:
 *
 *   g.ai.to(["Lines", "Line 4"], "Albany – Sahara", {swatch: true})   next paint ops land
 *        in that (sub)layer under that name; swatch: colours that have a doc swatch use it
 *   g.ai.group(path, name, opts) ... g.ai.end()   everything between becomes one group
 *   g.ai.mute(true|false)                           drop paint ops (halos, backdrops)
 *
 * A fill followed by a stroke of the same path is ONE object with both; a stroke
 * followed by a fill (the canvas way to keep only the outer half of a ring) becomes a
 * group of the two. strokeText (label halos) is dropped: text stays plain live text.
 */
function Recorder(doc, measureCtx) {
	this.doc = doc;
	this._measure = measureCtx || null;
	this.letterSpacing = "0px";
	this._stack = [];
	this._m = [1, 0, 0, 1, 0, 0];
	this._subs = [];
	this._cur = null;
	this._pathId = 0;
	this._last = null;
	this._muted = 0;
	this._groups = [];
	this._target = { parent: null, name: "", swatch: false };
	this.fillStyle = "#000000";
	this.strokeStyle = "#000000";
	this.lineWidth = 1;
	this.lineCap = "butt";
	this.lineJoin = "miter";
	this.miterLimit = 10;
	this.globalAlpha = 1;
	this.font = "10px sans-serif";
	this.textAlign = "start";
	this.textBaseline = "alphabetic";
	this.imageSmoothingEnabled = true;
	this._dash = [];
	const rec = this;
	this.ai = {
		to(path, name, opts) {
			rec._target = { parent: rec.doc.layer(path), name: name || "", swatch: !!(opts && opts.swatch) };
			rec._last = null;
		},
		group(path, name, opts) {
			const parent = rec._groups.length ? rec._groups[rec._groups.length - 1].node : rec.doc.layer(path);
			rec._groups.push({ node: Doc.group(parent, name), swatch: !!(opts && opts.swatch) });
			rec._last = null;
		},
		end() {
			const g = rec._groups.pop();
			if (g && !g.node.children.length) {
				// an empty group is noise in the Layers panel
				const find = (list) => {
					const i = list.indexOf(g.node);
					if (i >= 0) { list.splice(i, 1); return true; }
					return list.some((c) => c.children && find(c.children));
				};
				find(rec.doc.children);
			}
			rec._last = null;
		},
		mute(on) { rec._muted = Math.max(0, rec._muted + (on ? 1 : -1)); },
		doc,
	};
}

const RP = Recorder.prototype;
const SAVED = ["fillStyle", "strokeStyle", "lineWidth", "lineCap", "lineJoin", "miterLimit", "globalAlpha",
	"font", "textAlign", "textBaseline", "imageSmoothingEnabled", "letterSpacing"];

RP.save = function () {
	const s = { _m: this._m.slice(), _dash: this._dash.slice() };
	for (const k of SAVED) s[k] = this[k];
	this._stack.push(s);
};
RP.restore = function () {
	const s = this._stack.pop();
	if (!s) return;
	this._m = s._m; this._dash = s._dash;
	for (const k of SAVED) this[k] = s[k];
};
RP.setTransform = function (a, b, c, d, e, f) { this._m = typeof a === "object" && a ? [a.a, a.b, a.c, a.d, a.e, a.f] : [a, b, c, d, e, f]; };
RP.resetTransform = function () { this._m = [1, 0, 0, 1, 0, 0]; };
RP.transform = function (a, b, c, d, e, f) {
	const m = this._m;
	this._m = [m[0] * a + m[2] * b, m[1] * a + m[3] * b, m[0] * c + m[2] * d, m[1] * c + m[3] * d,
		m[0] * e + m[2] * f + m[4], m[1] * e + m[3] * f + m[5]];
};
RP.translate = function (x, y) { this.transform(1, 0, 0, 1, x, y); };
RP.scale = function (x, y) { this.transform(x, 0, 0, y, 0, 0); };
RP.rotate = function (t) { const c = Math.cos(t), s = Math.sin(t); this.transform(c, s, -s, c, 0, 0); };
RP._pt = function (x, y) { const m = this._m; return [m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]]; };
RP._scale = function () { const m = this._m; return Math.sqrt(Math.abs(m[0] * m[3] - m[1] * m[2])) || 1; };
RP.setLineDash = function (d) { this._dash = Array.isArray(d) ? d.slice() : []; };
RP.getLineDash = function () { return this._dash.slice(); };

RP.beginPath = function () { this._subs = []; this._cur = null; this._pathId++; };
RP.moveTo = function (x, y) {
	this._cur = { pts: [this._pt(x, y)], closed: false, raw: [x, y], start: [x, y] };
	this._subs.push(this._cur);
};
RP._need = function (x, y) { if (!this._cur) this.moveTo(x, y); };
RP.lineTo = function (x, y) {
	if (!this._cur) { this.moveTo(x, y); return; }
	this._cur.pts.push(this._pt(x, y));
	this._cur.raw = [x, y];
};
RP.bezierCurveTo = function (x1, y1, x2, y2, x, y) {
	this._need(x1, y1);
	const a = this._pt(x1, y1), b = this._pt(x2, y2), c = this._pt(x, y);
	this._cur.pts.push([a[0], a[1], b[0], b[1], c[0], c[1]]);
	this._cur.raw = [x, y];
};
RP.quadraticCurveTo = function (cx, cy, x, y) {
	this._need(cx, cy);
	const p = this._cur.raw;
	this.bezierCurveTo(p[0] + (cx - p[0]) * 2 / 3, p[1] + (cy - p[1]) * 2 / 3, x + (cx - x) * 2 / 3, y + (cy - y) * 2 / 3, x, y);
};
RP.closePath = function () {
	if (!this._cur) return;
	this._cur.closed = true;
	const s = this._cur.start;
	this._cur = null;
	this.moveTo(s[0], s[1]);
	this._cur._implicit = true;
};
RP.rect = function (x, y, w, h) {
	this.moveTo(x, y); this.lineTo(x + w, y); this.lineTo(x + w, y + h); this.lineTo(x, y + h); this.closePath();
};
RP.roundRect = function (x, y, w, h, r) {
	r = Array.isArray(r) ? +r[0] || 0 : +r || 0;
	r = Math.max(0, Math.min(r, Math.abs(w) / 2, Math.abs(h) / 2));
	if (!r) { this.rect(x, y, w, h); return; }
	this.moveTo(x + r, y);
	this.lineTo(x + w - r, y); this.arc(x + w - r, y + r, r, -Math.PI / 2, 0);
	this.lineTo(x + w, y + h - r); this.arc(x + w - r, y + h - r, r, 0, Math.PI / 2);
	this.lineTo(x + r, y + h); this.arc(x + r, y + h - r, r, Math.PI / 2, Math.PI);
	this.lineTo(x, y + r); this.arc(x + r, y + r, r, Math.PI, Math.PI * 1.5);
	this.closePath();
};
RP.arc = function (cx, cy, r, a0, a1, ccw) {
	let sweep = a1 - a0;
	const TAU = Math.PI * 2;
	if (!ccw) { if (sweep >= TAU) sweep = TAU; else { sweep %= TAU; if (sweep < 0) sweep += TAU; } }
	else { if (sweep <= -TAU) sweep = -TAU; else { sweep %= TAU; if (sweep > 0) sweep -= TAU; } }
	const sx = cx + Math.cos(a0) * r, sy = cy + Math.sin(a0) * r;
	if (this._cur && !this._cur._implicit) this.lineTo(sx, sy); else this.moveTo(sx, sy);
	const n = Math.max(1, Math.ceil(Math.abs(sweep) / (Math.PI / 2) - 1e-9));
	const step = sweep / n;
	const k = 4 / 3 * Math.tan(step / 4) * r;
	let a = a0;
	for (let i = 0; i < n; i++) {
		const b = a + step;
		const x0 = cx + Math.cos(a) * r, y0 = cy + Math.sin(a) * r;
		const x1 = cx + Math.cos(b) * r, y1 = cy + Math.sin(b) * r;
		this.bezierCurveTo(x0 - Math.sin(a) * k, y0 + Math.cos(a) * k, x1 + Math.sin(b) * k, y1 - Math.cos(b) * k, x1, y1);
		a = b;
	}
	if (Math.abs(Math.abs(sweep) - TAU) < 1e-9) this._cur.closed = true;
};
RP.ellipse = function (cx, cy, rx, ry, rot, a0, a1, ccw) {
	this.save(); this.translate(cx, cy); this.rotate(rot || 0); this.scale(rx, ry);
	this.arc(0, 0, 1, a0, a1, ccw);
	this.restore();
};
RP.clip = function () {};
RP.drawImage = function () {};
RP.clearRect = function () {};

/** SVG path data (M L H V C S Q Z, either case) into the current path — the canvas uses Path2D for these. */
RP.svgPath = function (d) {
	const tok = String(d).match(/[a-zA-Z]|-?\d*\.?\d+(?:e[-+]?\d+)?/g) || [];
	let i = 0, cmd = "", x = 0, y = 0, sx = 0, sy = 0, px = null, py = null;
	const n = () => parseFloat(tok[i++]);
	while (i < tok.length) {
		if (/[a-zA-Z]/.test(tok[i])) cmd = tok[i++];
		const rel = cmd === cmd.toLowerCase();
		const C = cmd.toUpperCase();
		if (C === "Z") { this.closePath(); x = sx; y = sy; px = py = null; continue; }
		if (C === "M") { x = n() + (rel ? x : 0); y = n() + (rel ? y : 0); this.moveTo(x, y); sx = x; sy = y; cmd = rel ? "l" : "L"; px = py = null; }
		else if (C === "L") { x = n() + (rel ? x : 0); y = n() + (rel ? y : 0); this.lineTo(x, y); px = py = null; }
		else if (C === "H") { x = n() + (rel ? x : 0); this.lineTo(x, y); px = py = null; }
		else if (C === "V") { y = n() + (rel ? y : 0); this.lineTo(x, y); px = py = null; }
		else if (C === "C" || C === "S") {
			let x1, y1;
			if (C === "C") { x1 = n() + (rel ? x : 0); y1 = n() + (rel ? y : 0); }
			else { x1 = px == null ? x : 2 * x - px; y1 = py == null ? y : 2 * y - py; }
			const x2 = n() + (rel ? x : 0), y2 = n() + (rel ? y : 0);
			const ex = n() + (rel ? x : 0), ey = n() + (rel ? y : 0);
			this.bezierCurveTo(x1, y1, x2, y2, ex, ey);
			px = x2; py = y2; x = ex; y = ey;
		} else if (C === "Q") {
			const x1 = n() + (rel ? x : 0), y1 = n() + (rel ? y : 0);
			const ex = n() + (rel ? x : 0), ey = n() + (rel ? y : 0);
			this.quadraticCurveTo(x1, y1, ex, ey);
			x = ex; y = ey; px = py = null;
		} else { i++; }
	}
};

RP._where = function () {
	if (this._groups.length) {
		const g = this._groups[this._groups.length - 1];
		return { parent: g.node, name: "", swatch: g.swatch };
	}
	const t = this._target;
	return { parent: t.parent || this.doc.layer(["Other"]), name: t.name, swatch: t.swatch };
};

RP._subsOut = function () {
	return this._subs.filter((s) => s.pts.length >= 2).map((s) => ({ pts: s.pts.map((p) => p.slice()), closed: s.closed }));
};

RP.fill = function (arg) {
	if (this._muted || (arg && typeof arg === "object")) return;
	const c = parseColor(this.fillStyle);
	const alpha = (c ? c.alpha : 0) * this.globalAlpha;
	if (!c || alpha <= 0.004) return;
	const subs = this._subsOut();
	if (!subs.length) return;
	const w = this._where();
	const last = this._last;
	const style = { fill: c.hex, opacity: alpha, evenOdd: arg === "evenodd" };
	if (w.swatch) style.fillSwatch = this.doc.swatchFor(c.hex);
	if (last && last.pathId === this._pathId && last.parent === w.parent && last.stroked && !last.filled) {
		// stroke, then fill over its inner half: two objects, kept together
		const i = w.parent.children.indexOf(last.obj);
		if (i >= 0) {
			const g = container("group", last.obj.name);
			const top = Object.assign({ kind: "path", name: "", subs }, style);
			last.obj.name = "";
			g.children.push(last.obj, top);
			w.parent.children[i] = g;
			this._last = null;
			return;
		}
	}
	const obj = Doc.path(w.parent, w.name, subs, style);
	this._last = { pathId: this._pathId, parent: w.parent, obj, filled: true, stroked: false };
};

RP.stroke = function (arg) {
	if (this._muted || (arg && typeof arg === "object")) return;
	const c = parseColor(this.strokeStyle);
	const alpha = (c ? c.alpha : 0) * this.globalAlpha;
	if (!c || alpha <= 0.004) return;
	const sc = this._scale();
	const style = { stroke: c.hex, width: this.lineWidth * sc, cap: this.lineCap, join: this.lineJoin,
		dash: this._dash.map((v) => v * sc) };
	const w = this._where();
	if (w.swatch) style.strokeSwatch = this.doc.swatchFor(c.hex);
	const last = this._last;
	if (last && last.pathId === this._pathId && last.parent === w.parent && last.filled && !last.stroked
		&& Math.abs((last.obj.opacity == null ? 1 : last.obj.opacity) - alpha) < 0.01) {
		Object.assign(last.obj, style);
		last.stroked = true;
		return;
	}
	const subs = this._subsOut();
	if (!subs.length) return;
	style.opacity = alpha;
	const obj = Doc.path(w.parent, w.name, subs, style);
	this._last = { pathId: this._pathId, parent: w.parent, obj, filled: false, stroked: true };
};

RP.fillRect = function (x, y, w, h) {
	const keep = [this._subs, this._cur, this._pathId];
	this.beginPath(); this.rect(x, y, w, h); this.fill();
	this._subs = keep[0]; this._cur = keep[1];
};
RP.strokeRect = function (x, y, w, h) {
	const keep = [this._subs, this._cur];
	this.beginPath(); this.rect(x, y, w, h); this.stroke();
	this._subs = keep[0]; this._cur = keep[1];
};

function parseFont(font) {
	const f = String(font);
	const m = /(?:^|\s)(\d{3}|bold|normal)?\s*([\d.]+)px/.exec(f);
	const w = m && m[1] ? (m[1] === "bold" ? 700 : m[1] === "normal" ? 400 : +m[1]) : 400;
	const face = /Times|Georgia|(^|[\s,'"])serif\b/.test(f) ? "serif" : /\bcondensed\b|Condensed/.test(f) ? "cond" : "sans";
	return { weight: w, size: m ? parseFloat(m[2]) : 10, face, italic: /\bitalic\b/.test(f) };
}

RP.measureText = function (text) {
	if (this._measure) {
		this._measure.font = this.font;
		if ("letterSpacing" in this._measure) this._measure.letterSpacing = this.letterSpacing || "0px";
		return this._measure.measureText(text);
	}
	return { width: String(text).length * parseFont(this.font).size * 0.56 };
};

RP.strokeText = function () {};

RP.fillText = function (text, x, y) {
	if (this._muted || text == null || text === "") return;
	const c = parseColor(this.fillStyle);
	const alpha = (c ? c.alpha : 0) * this.globalAlpha;
	if (!c || alpha <= 0.004) return;
	const f = parseFont(this.font);
	const sc = this._scale();
	const size = f.size * sc;
	const p = this._pt(x, y);
	if (this.textBaseline === "middle") p[1] += size * 0.35;
	else if (this.textBaseline === "top" || this.textBaseline === "hanging") p[1] += size * 0.8;
	else if (this.textBaseline === "bottom") p[1] -= size * 0.2;
	const align = this.textAlign === "center" ? "center" : (this.textAlign === "right" || this.textAlign === "end") ? "right" : "left";
	const w = this._where();
	const style = { size, weight: f.weight, align, fill: c.hex, opacity: alpha };
	if (f.face !== "sans") style.face = f.face;
	if (f.italic) style.italic = true;
	const ls = parseFloat(this.letterSpacing);
	if (ls > 0) style.tracking = ls * sc;
	const m = this._m, rot = Math.atan2(m[1], m[0]);
	if (Math.abs(rot) > 0.001) style.rotate = rot;
	if (w.swatch) style.fillSwatch = this.doc.swatchFor(c.hex);
	Doc.text(w.parent, w.name || String(text), p[0], p[1], String(text), style);
	this._last = null;
};

/* ============================================================================
 * 6. terrain: class-mask tiles -> vector shapes
 * ========================================================================== */

/**
 * Closed outlines of every region of `code` in a w x h class grid, in grid units
 * (cell corners). Outer rings and holes come out with opposite winding.
 */
function traceGrid(cls, w, h, code) {
	const at = (x, y) => x >= 0 && y >= 0 && x < w && y < h && cls[y * w + x] === code;
	const W1 = w + 1;
	const next = new Map();                 // start vertex -> [end vertex, ...]
	const add = (ax, ay, bx, by) => {
		const k = ay * W1 + ax;
		const list = next.get(k);
		if (list) list.push(by * W1 + bx); else next.set(k, [by * W1 + bx]);
	};
	for (let y = 0; y < h; y++) {
		for (let x = 0; x < w; x++) {
			if (cls[y * w + x] !== code) continue;
			// boundary edges, region on the right-hand side of travel (clockwise on screen)
			if (!at(x, y - 1)) add(x, y, x + 1, y);
			if (!at(x + 1, y)) add(x + 1, y, x + 1, y + 1);
			if (!at(x, y + 1)) add(x + 1, y + 1, x, y + 1);
			if (!at(x - 1, y)) add(x, y + 1, x, y);
		}
	}
	const loops = [];
	for (const [start, list] of next) {
		while (list.length) {
			const loop = [];
			let from = start, to = list.pop(), pdx = 0, pdy = 0;
			for (let guard = 0; guard < 4e6; guard++) {
				const fx = from % W1, fy = (from - fx) / W1;
				loop.push([fx, fy]);
				const tx = to % W1, ty = (to - tx) / W1;
				pdx = tx - fx; pdy = ty - fy;
				if (to === start) break;
				const cands = next.get(to);
				if (!cands || !cands.length) break;
				let pick = cands.length - 1;
				if (cands.length > 1) {
					// two regions touch at a corner: keep to the right so each stays its own ring
					let best = -2;
					for (let i = 0; i < cands.length; i++) {
						const cx = cands[i] % W1, cy = (cands[i] - cx) / W1;
						const cross = pdx * (cy - ty) - pdy * (cx - tx);
						if (cross > best) { best = cross; pick = i; }
					}
				}
				from = to;
				to = cands.splice(pick, 1)[0];
			}
			if (loop.length >= 4) loops.push(loop);
		}
	}
	return loops;
}

function ringArea(pts) {
	let a = 0;
	for (let i = 0, j = pts.length - 1; i < pts.length; j = i++) a += pts[j][0] * pts[i][1] - pts[i][0] * pts[j][1];
	return a / 2;
}

/** Douglas-Peucker on a closed ring. */
function simplifyRing(pts, tol) {
	if (pts.length <= 4) return pts.slice();
	// split at the two extreme points so the ring simplifies as two open chains
	let a = 0, b = 0, far = -1;
	for (let i = 1; i < pts.length; i++) {
		const d = (pts[i][0] - pts[0][0]) ** 2 + (pts[i][1] - pts[0][1]) ** 2;
		if (d > far) { far = d; b = i; }
	}
	const chain = (i0, i1) => {
		const seq = [];
		for (let i = i0; ; i = (i + 1) % pts.length) { seq.push(pts[i]); if (i === i1) break; }
		const keep = new Uint8Array(seq.length);
		keep[0] = keep[seq.length - 1] = 1;
		const stack = [[0, seq.length - 1]];
		while (stack.length) {
			const [s, e] = stack.pop();
			if (e - s < 2) continue;
			const ax = seq[s][0], ay = seq[s][1], dx = seq[e][0] - ax, dy = seq[e][1] - ay;
			const len = Math.hypot(dx, dy) || 1;
			let worst = 0, wi = -1;
			for (let i = s + 1; i < e; i++) {
				const d = Math.abs(dx * (seq[i][1] - ay) - dy * (seq[i][0] - ax)) / len;
				if (d > worst) { worst = d; wi = i; }
			}
			if (worst > tol) { keep[wi] = 1; stack.push([s, wi], [wi, e]); }
		}
		return seq.filter((_, i) => keep[i]);
	};
	const first = chain(a, b), second = chain(b, a);
	return first.slice(0, -1).concat(second.slice(0, -1));
}

/** A closed ring as smooth cubics through its points (Catmull-Rom), same anchors. */
function smoothRing(pts) {
	const n = pts.length;
	if (n < 4) return pts.map((p) => p.slice());
	const out = [[pts[0][0], pts[0][1]]];
	const T = 1 / 6;
	for (let i = 0; i < n; i++) {
		const p0 = pts[(i - 1 + n) % n], p1 = pts[i], p2 = pts[(i + 1) % n], p3 = pts[(i + 2) % n];
		out.push([p1[0] + (p2[0] - p0[0]) * T, p1[1] + (p2[1] - p0[1]) * T,
			p2[0] - (p3[0] - p1[0]) * T, p2[1] - (p3[1] - p1[1]) * T, p2[0], p2[1]]);
	}
	return out;
}

function pointInRing(p, ring) {
	let inside = false;
	for (let i = 0, j = ring.length - 1; i < ring.length; j = i++) {
		const a = ring[i], b = ring[j];
		if ((a[1] > p[1]) !== (b[1] > p[1]) && p[0] < (b[0] - a[0]) * (p[1] - a[1]) / (b[1] - a[1]) + a[0]) inside = !inside;
	}
	return inside;
}

/** Rings -> [{outer, holes}] : every hole goes to the smallest outer ring around it. */
function groupRings(rings) {
	const outers = [], holes = [];
	for (const r of rings) {
		const area = ringArea(r);
		let x0 = Infinity, y0 = Infinity, x1 = -Infinity, y1 = -Infinity;
		for (const p of r) { if (p[0] < x0) x0 = p[0]; if (p[0] > x1) x1 = p[0]; if (p[1] < y0) y0 = p[1]; if (p[1] > y1) y1 = p[1]; }
		(area > 0 ? outers : holes).push({ ring: r, area: Math.abs(area), box: [x0, y0, x1, y1], holes: [] });
	}
	outers.sort((a, b) => a.area - b.area);
	for (const hole of holes) {
		const p = hole.ring[0];
		for (const o of outers) {
			if (o.area <= hole.area || p[0] < o.box[0] || p[0] > o.box[2] || p[1] < o.box[1] || p[1] > o.box[3]) continue;
			if (pointInRing([p[0] + 1e-3, p[1] + 1e-3], o.ring) || pointInRing(p, o.ring)) { o.holes.push(hole.ring); break; }
		}
	}
	return outers.sort((a, b) => b.area - a.area).map((o) => ({ outer: o.ring, holes: o.holes, area: o.area }));
}

/** 3x3 majority between one class and plain open land (0) only: rounds off any class, water
 *  included, and drops its specks and pinholes. Other classes are left as they are. */
function smoothClass(cls, w, h, code) {
	const src = cls.slice();
	for (let y = 0; y < h; y++) {
		for (let x = 0; x < w; x++) {
			const v = src[y * w + x];
			if (v !== code && v !== 0) continue;
			let n = 0;
			for (let dy = -1; dy <= 1; dy++) {
				const yy = y + dy;
				if (yy < 0 || yy >= h) continue;
				for (let dx = -1; dx <= 1; dx++) {
					const xx = x + dx;
					if (xx >= 0 && xx < w && src[yy * w + xx] === code) n++;
				}
			}
			if (v === code && n < 5) cls[y * w + x] = 0;
			else if (v === 0 && n >= 5) cls[y * w + x] = code;
		}
	}
}

/** 3x3 majority filter for one class against open land (0 and every unlisted class). */
function majority(cls, w, h, code) {
	const src = cls.slice();
	const land = (v) => v !== 1 && v !== 3;          // water and snow keep their cells
	for (let y = 0; y < h; y++) {
		for (let x = 0; x < w; x++) {
			const v = src[y * w + x];
			if (!land(v)) continue;
			let n = 0;
			for (let dy = -1; dy <= 1; dy++) {
				const yy = y + dy;
				if (yy < 0 || yy >= h) continue;
				for (let dx = -1; dx <= 1; dx++) {
					const xx = x + dx;
					if (xx >= 0 && xx < w && src[yy * w + xx] === code) n++;
				}
			}
			if (v === code && n < 4) cls[y * w + x] = 0;
			else if (v !== code && n >= 6) cls[y * w + x] = code;
		}
	}
}

const TERRAIN_CLASSES = [
	{ code: 1, key: "water", name: "Water" },
	{ code: 2, key: "parks", name: "Parks & woodland" },
	{ code: 3, key: "snow", name: "Snow" },
];

/**
 * The basemap's class mask over `bbox` (world blocks [x0, z0, x1, z1]) as vector shapes.
 *   meta      the satmeta index: {scale, tileSamples, originX, originZ, tiles: [[tx, tz], ...]}
 *   getMask   async (tx, tz) -> a drawable mask tile (image / canvas) or null
 * Returns {cell, shapes: {water, parks, snow}} — each a list of {outer, holes} rings in
 * WORLD blocks — or null where there is no scan or no 2D canvas to read tiles with.
 */
async function traceTerrain(opts) {
	const meta = opts.meta;
	if (!meta || !Array.isArray(meta.tiles) || !meta.tiles.length || typeof document === "undefined") return null;
	const scale = meta.scale || 2, n = meta.tileSamples || 256, span = scale * n;
	const ox = meta.originX || 0, oz = meta.originZ || 0;
	const [bx0, bz0, bx1, bz1] = opts.bbox;
	const maxCells = opts.maxCells || 1400;
	// whole mask pixels per cell, so a cell is always one class code, never a blend
	const per = Math.max(1, Math.ceil(Math.max(bx1 - bx0, bz1 - bz0) / scale / maxCells));
	const cell = per * scale;
	const gx0 = Math.floor((bx0 - ox) / cell), gz0 = Math.floor((bz0 - oz) / cell);
	const w = Math.max(1, Math.ceil((bx1 - ox) / cell) - gx0), h = Math.max(1, Math.ceil((bz1 - oz) / cell) - gz0);
	const cv = document.createElement("canvas");
	cv.width = w; cv.height = h;
	const g = cv.getContext("2d", { willReadFrequently: true });
	if (!g || typeof g.getImageData !== "function") return null;
	g.imageSmoothingEnabled = false;
	const wanted = meta.tiles.filter((t) => {
		const x0 = ox + t[0] * span, z0 = oz + t[1] * span;
		return x0 < bx1 && x0 + span > bx0 && z0 < bz1 && z0 + span > bz0;
	});
	let drawn = 0;
	const queue = wanted.slice();
	const worker = async () => {
		while (queue.length) {
			const t = queue.shift();
			let img = null;
			try { img = await opts.getMask(t[0], t[1]); } catch (e) { img = null; }
			if (!img) continue;
			const tiles = n / per;                    // cells per tile edge
			try {
				g.drawImage(img, (ox + t[0] * span - ox) / cell - gx0, (oz + t[1] * span - oz) / cell - gz0, tiles, tiles);
				drawn++;
			} catch (e) { /* a broken tile is a hole in the terrain, not a failed export */ }
			if (opts.onProgress) opts.onProgress(wanted.length - queue.length, wanted.length);
		}
	};
	await Promise.all([worker(), worker(), worker(), worker()]);
	if (!drawn) return null;
	let data;
	try { data = g.getImageData(0, 0, w, h).data; } catch (e) { return null; }      // a tainted canvas
	const cls = new Uint8Array(w * h);
	for (let i = 0, p = 0; i < cls.length; i++, p += 4) cls[i] = data[p + 3] > 127 ? data[p] : 0;
	// Woodland in a Minecraft scan is confetti (single trees, clearings). Two majority
	// passes turn it into park-shaped patches: a cell joins or leaves the class with
	// most of its 3x3 neighbourhood, and only trades with open land, never with water.
	for (let pass = 0; pass < 2; pass++) majority(cls, w, h, 2);
	// A look may ask for broader shapes: more majority passes per class (opts.smoothPasses,
	// {water: n, parks: n}) and a smallest kept area per class (opts.minAreaBy, in cells;
	// Infinity leaves the class out). The 2026 MTA look keeps only the big water and parks.
	const extra = opts.smoothPasses || {};
	for (const c of TERRAIN_CLASSES) for (let pass = 0; pass < (extra[c.key] || 0); pass++) smoothClass(cls, w, h, c.code);
	const shapes = {};
	const tol = opts.tolerance == null ? 0.85 : opts.tolerance;
	for (const c of TERRAIN_CLASSES) {
		const by = opts.minAreaBy && opts.minAreaBy[c.key];
		const minArea = by != null ? by : opts.minArea == null ? (c.code === 2 ? 30 : 8) : opts.minArea;
		if (!isFinite(minArea)) { shapes[c.key] = []; continue; }
		const rings = traceGrid(cls, w, h, c.code)
			.filter((r) => Math.abs(ringArea(r)) >= minArea)
			.map((r) => simplifyRing(r, tol))
			.filter((r) => r.length >= 3);
		const toWorld = (r) => r.map((p) => [ox + (gx0 + p[0]) * cell, oz + (gz0 + p[1]) * cell]);
		shapes[c.key] = groupRings(rings).map((s) => ({ outer: toWorld(s.outer), holes: s.holes.map(toWorld) }));
	}
	return { cell, shapes, tiles: drawn };
}

/**
 * Terrain shapes into a "Terrain" layer: one sublayer per class, one compound path per
 * landmass (holes cut out), all sharing that class's global swatch.
 *   project  (x, z) -> [pageX, pageY]
 *   colors   {water, parks, snow} hex
 */
function addTerrain(doc, terrain, project, colors, layerName) {
	if (!terrain) return 0;
	let count = 0;
	for (const c of TERRAIN_CLASSES) {
		const list = terrain.shapes[c.key] || [];
		const hex = colors[c.key];
		if (!list.length || !hex) continue;
		const layer = doc.layer([layerName || "Terrain", c.name]);
		const sw = doc.swatch(c.name, hex);
		list.forEach((s, i) => {
			const ring = (r) => ({ closed: true, pts: smoothRing(r.map((p) => project(p[0], p[1]))) });
			Doc.path(layer, c.name + " " + (i + 1), [ring(s.outer)].concat(s.holes.map(ring)),
				{ fill: hex, fillSwatch: sw, evenOdd: true });
			count++;
		});
	}
	return count;
}

/** Loads one mask tile as an image; resolves null on a 404 (never scanned). */
function loadImage(src, crossOrigin) {
	return new Promise((resolve) => {
		const img = new Image();
		if (crossOrigin) img.crossOrigin = "anonymous";
		img.onload = () => resolve(img);
		img.onerror = () => resolve(null);
		img.src = src;
	});
}

/* ============================================================================
 * 7. saving
 * ========================================================================== */

function download(filename, text, mime) {
	const blob = new Blob([text], { type: mime || "application/postscript" });
	const url = URL.createObjectURL(blob);
	const a = document.createElement("a");
	a.href = url;
	a.download = filename;
	document.body.appendChild(a);
	a.click();
	a.remove();
	setTimeout(() => URL.revokeObjectURL(url), 30000);
	return blob.size;
}

function fileStem(name) {
	return String(name || "map").replace(/[^A-Za-z0-9 _-]+/g, "").trim().replace(/\s+/g, "-").slice(0, 60) || "map";
}

/* ============================================================================
 * 8. looks
 * ========================================================================== */

/**
 * The looks a map can be saved in. Each is a palette over the map's own geometry plus a
 * few weights; none moves a line.
 *   hertz    after the 1979-2025 MTA map (Michael Hertz Associates): sand-coloured land,
 *            blue water, green parks, slimmer trunk lines, black connectors
 *   mta2026  after the 2025 MTA diagram: white ground, pale water and parks, heavy lines,
 *            black connectors, black type
 *   track    after Vanshnookenraggen's track maps: white ground, pale water and parks,
 *            every track a thin line in its service colour, grey platforms and yards
 */
const LOOKS = {
	hertz: {
		label: "Hertz",
		// the cream / lavender-blue / pale-green ground of Thomas's hand-drawn Baker Metro map
		palette: { paper: "#fdf3d8", water: "#c6d4ee", forest: "#dfe9c7", snow: "#fffaf0",
			ink: "#111111", ink2: "#333333", ink3: "#77756c",
			glyphFill: "#ffffff", glyphStroke: "#111111", localFill: "#111111", localStroke: "#fdf3d8",
			chip: "#ffffff", chipInk: "#333333", leader: "#8d8a7e", rawRail: "#8d8a7e",
			// place lettering and streets as on the PDF (never the live map's theme)
			areaInk: "#2f62b4", streetInk: "#a29e92", waterInk: "#ffffff", street: "#ffffff", streetMajor: "#ffffff" },
		// the stations move a little and every line becomes one flowing stroke (schematic.js)
		schematic: true, lineBullets: true,
		lineScale: 3.1, blackBars: true, minScale: 0.42,
		ownLabels: true, labelStyle: "letters", labelWeight: 400, labelScale: 1.4, key: true,
		// calm coastlines and parks: no specks, no snow (Thomas: the sheet looked dirty)
		terrain: { maxCells: 800, tolerance: 1.6, smoothPasses: { water: 2, parks: 3 },
			minAreaBy: { water: 160, parks: 260, snow: Infinity } },
	},
	mta2026: {
		label: "2026 MTA",
		palette: { paper: "#ffffff", water: "#d5e9f6", forest: "#dcecd2", snow: "#f4f6f8",
			ink: "#000000", ink2: "#3d3d3d", ink3: "#6f6f6f",
			glyphFill: "#ffffff", glyphStroke: "#000000", localFill: "#000000", localStroke: "#ffffff",
			chip: "#ffffff", chipInk: "#222222", leader: "#8a8a8a", rawRail: "#8a8a8a" },
		// the 2025 MTA diagram: thick lines on white, a few broad smooth water and park shapes
		// (no specks, no snow), no exit markers
		// lines dead straight at 0/45/90 degrees, stops as route-letter bullets on each strip
		// joined by black transfer bars, a big route bullet at each line end (mtamap.js)
		layout: "mta",
		// no streets and no point-of-interest pins: at diagram scale they only read as specks
		lineScale: 8, blackBars: true, exits: false, streets: false, places: false,
		minScale: 0.42, ownLabels: true, labelStyle: "names", labelWeight: 600, labelScale: 2.1, key: true,
		// broad, calm water and parks: a coarse grid, many smoothing passes, long straight-ish
		// outlines, and nothing small (the land is warped with the lines, so detail only smears)
		terrain: { maxCells: 220, tolerance: 2.0, smoothPasses: { water: 8, parks: 8 }, minAreaBy: { water: 60, parks: 90, snow: Infinity } },
	},
	track: {
		label: "Track map",
		palette: { paper: "#ffffff", water: "#cfe4f3", parks: "#d9ead0", snow: "#f3f5f7",
			ink: "#111111", ink2: "#555555", platform: "#c9ccd1", platformEdge: "#8d939b",
			station: "#f3f1ea", stationEdge: "#b9b4a6", yard: "#8a8f98", unused: "#9aa0a8" },
	},
};

const api = { Doc, Recorder, traceGrid, simplifyRing, smoothRing, groupRings, ringArea, traceTerrain, addTerrain,
	loadImage, download, fileStem, parseColor, normHex, psString, LOOKS, TERRAIN_CLASSES, cssFont };
if (typeof module !== "undefined" && module.exports) module.exports = api;
if (root) root.AiExport = api;
})(typeof window !== "undefined" ? window : typeof globalThis !== "undefined" ? globalThis : null);
