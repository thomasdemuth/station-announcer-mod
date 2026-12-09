package com.stationannouncer.mtr;

import java.util.Locale;

/**
 * Plans a truss bridge over a picked track (pure Java; see {@link SpanCore}
 * for the frame).
 *
 * <p><b>Planes.</b> One truss each side of ALL the tracks, {@code gap} blocks
 * beyond the outermost rail. The chord at deck level follows the rail block by
 * block (a truss on a grade is built on the grade); the other chord is
 * {@code height} away — above for a THROUGH or PONY truss, below for a DECK
 * truss — or, Curved, a polygon through a parabola's panel points (Parker /
 * camelback; a fish-belly under a deck truss).</p>
 *
 * <p><b>Spans and panels.</b> {@code Span length} > 0 cuts the pick into
 * equal spans with a pier under each joint. Each span gets an EVEN number of
 * panels (stretched to fit), so every web pattern is symmetric about its
 * middle: Pratt (diagonals fall toward the middle), Howe (rise toward it),
 * Warren (zigzag, verticals optional), Lattice (both). With inclined end
 * posts the far chord is one panel shorter at each end — the trapezoid.</p>
 *
 * <p><b>Across the tracks.</b> Floor beams at panel points and/or a full
 * floor at deck level; a THROUGH truss adds struts at the far chord's panel
 * points, X laterals between them (stepped so an X runs near 45°) and portal
 * frames with knee braces at its ends; a DECK truss braces its bottom chord
 * the same way. A PONY truss has nothing overhead. Everything overhead stays
 * above the train clearance; a through truss too low for that is raised.</p>
 */
public final class TrussEngine {
    public static final int MAX_CELLS = 400_000;
    public static final int THROUGH = 0, PONY = 1, DECK = 2;
    public static final int PRATT = 0, WARREN = 1, HOWE = 2, LATTICE = 3;
    public static final int BRACE_NONE = 0, BRACE_STRUTS = 1, BRACE_CROSS = 2;
    public static final int DECK_NONE = 0, DECK_BEAMS = 1, DECK_FULL = 2;
    public static final int PIER_NONE = 0, PIER_LEGS = 1, PIER_WALL = 2;

    public static final SpanKind KIND = new SpanKind("truss", "truss_bridge_creator", "Truss Bridge Creator",
            "trussbridge", "Truss", "Truss bridge", 76);

    public static final SpanKind.Field TYPE = KIND.choice("type", "", "Shape", THROUGH, "Through", "Pony", "Deck");
    public static final SpanKind.Field WEB = KIND.choice("web", "", "Shape", PRATT, "Pratt", "Warren", "Howe", "Lattice");
    public static final SpanKind.Field HEIGHT = KIND.integer("height", "Truss height", "Shape", 2, 32, 8);
    public static final SpanKind.Field PANEL = KIND.integer("panel", "Panel length", "Shape", 3, 24, 8);
    public static final SpanKind.Field CHORD = KIND.choice("chord", "Far chord", "Shape", 0, "Flat", "Curved");
    public static final SpanKind.Field VERTICALS = KIND.bool("verticals", "Verticals", "Shape", true)
            .when(s -> s.i(WEB) == WARREN);
    public static final SpanKind.Field END_POSTS = KIND.bool("endposts", "Inclined end posts", "Shape", true);
    public static final SpanKind.Field WIDTH = KIND.integer("width", "Truss thickness", "Shape", 1, 2, 1);
    public static final SpanKind.Field GAP = KIND.add(KIND.sideGap);

    public static final SpanKind.Field BRACING = KIND.choice("bracing", "Laterals", "Members", BRACE_CROSS, "None", "Struts", "Struts+X")
            .when(s -> s.i(TYPE) != PONY);
    public static final SpanKind.Field PORTALS = KIND.bool("portals", "Portal frames", "Members", true)
            .when(s -> s.i(TYPE) == THROUGH);
    public static final SpanKind.Field CLEARANCE = KIND.add(KIND.clearance);
    public static final SpanKind.Field DECK_MODE = KIND.choice("deck", "Deck", "Members", DECK_BEAMS, "None", "Beams", "Full");

    public static final SpanKind.Field SPAN_LENGTH = KIND.integer("spanlength", "Span length (0 = one)", "Piers", 0, 512, 0);
    public static final SpanKind.Field PIERS = KIND.choice("piers", "Piers", "Piers", PIER_WALL, "None", "Legs", "Wall");
    public static final SpanKind.Field END_PIERS = KIND.bool("endpiers", "Piers at the ends", "Piers", true)
            .when(s -> s.i(PIERS) != PIER_NONE);

    public static final SpanKind.Field TRIM_START = KIND.add(KIND.trimStart);
    public static final SpanKind.Field TRIM_END = KIND.add(KIND.trimEnd);
    public static final SpanKind.Field TRACKS = KIND.add(KIND.trackMode);
    public static final SpanKind.Field REACH = KIND.add(KIND.trackReach);

    public static final int S_CHORD = KIND.slot("chord", "Chords", "minecraft:gray_concrete", true);
    public static final int S_DIAGONAL = KIND.slot("diagonal", "Diagonals", "minecraft:gray_concrete", false);
    public static final int S_VERTICAL = KIND.slot("vertical", "Verticals", "minecraft:gray_concrete", false);
    public static final int S_BRACING = KIND.slot("bracing", "Bracing", "minecraft:gray_concrete", false);
    public static final int S_BEAM = KIND.slot("beam", "Floor beams", "minecraft:gray_concrete", false);
    public static final int S_DECK = KIND.slot("floor", "Deck floor", "minecraft:smooth_stone", false);
    public static final int S_PIER = KIND.slot("pier", "Piers", "minecraft:stone_bricks", false);

    private static final int P_CHORD = 0, P_VERTICAL = 1, P_DIAGONAL = 2, P_BEAM = 3, P_BRACE = 4, P_DECK = 5, P_PIER = 6;

    static {
        KIND.engine = TrussEngine::plan;
        KIND.preset("Steel through Pratt", s -> steel(s, "minecraft:gray_concrete"));
        KIND.preset("Timber Howe", s -> {
            s.allMaterials("minecraft:spruce_planks");
            s.material(S_VERTICAL, "minecraft:iron_bars"); // a Howe's verticals are iron rods
            s.material(S_PIER, "minecraft:cobblestone");
            s.set(WEB, HOWE).set(HEIGHT, 8).set(PANEL, 6).set(BRACING, BRACE_STRUTS).set(DECK_MODE, DECK_FULL);
        });
        KIND.preset("NYC riveted through truss", s -> {
            steel(s, "minecraft:green_terracotta");
            s.material(S_PIER, "minecraft:stone_bricks");
            s.set(WEB, LATTICE).set(HEIGHT, 9).set(PANEL, 9).set(WIDTH, 2).set(END_POSTS, false);
        });
        KIND.preset("Black Warren pony truss", s -> {
            steel(s, "minecraft:polished_blackstone");
            s.set(TYPE, PONY).set(WEB, WARREN).set(VERTICALS, false).set(HEIGHT, 4).set(PANEL, 4);
        });
        KIND.preset("Parker long span", s -> {
            steel(s, "minecraft:light_gray_concrete");
            s.set(CHORD, 1).set(HEIGHT, 14).set(PANEL, 9);
        });
        KIND.preset("Deck truss viaduct", s -> {
            steel(s, "minecraft:gray_concrete");
            s.material(S_PIER, "minecraft:smooth_stone");
            s.set(TYPE, DECK).set(WEB, WARREN).set(VERTICALS, true).set(HEIGHT, 8).set(PANEL, 8)
                    .set(SPAN_LENGTH, 48).set(PIERS, PIER_LEGS).set(DECK_MODE, DECK_FULL).set(KIND.sideGap, 2);
        });
        KIND.preset("Red lattice through truss", s -> {
            steel(s, "minecraft:red_terracotta");
            s.set(WEB, LATTICE).set(HEIGHT, 8).set(PANEL, 8);
        });
    }

    private static void steel(SpanSpec s, String block) {
        s.allMaterials(block);
        s.material(S_DECK, "minecraft:smooth_stone");
        s.material(S_PIER, "minecraft:stone_bricks");
    }

    private TrussEngine() {
    }

    public static SpanCore.Plan plan(SpanCore.Terrain terrain, SweepGeometry.PathFn path, double trackMin, double trackMax,
                                     SpanSpec spec, boolean[] slotOn) {
        spec.clamp();
        return new Run(terrain, path, trackMin, trackMax, spec, slotOn).run();
    }

    private static final class Run {
        final SpanSpec spec;
        final SpanCore.Frame f;
        final boolean[] slotOn;
        final int type, web, w, sign;
        int height;
        int spans, n, e, hEnd;
        double spanLength, p;
        boolean curved, inclined;

        Run(SpanCore.Terrain terrain, SweepGeometry.PathFn path, double trackMin, double trackMax, SpanSpec spec, boolean[] slotOn) {
            this.spec = spec;
            this.slotOn = slotOn;
            type = spec.i(TYPE);
            web = spec.i(WEB);
            w = spec.i(WIDTH);
            sign = type == DECK ? -1 : 1;
            height = spec.i(HEIGHT);
            f = new SpanCore.Frame(terrain, path, trackMin, trackMax, spec.i(TRIM_START), spec.i(TRIM_END), spec.i(GAP),
                    w + 1, spec.i(CLEARANCE), slotOn, MAX_CELLS);
        }

        /** Far-chord distance from the deck chord at local panel point k. */
        double h(int k) {
            if (!curved) {
                return height;
            }
            double half = n / 2.0 - e;
            if (half <= 0) {
                return height;
            }
            double x = Math.max(-1, Math.min(1, (k - n / 2.0) / half));
            return hEnd + (height - hEnd) * (1 - x * x);
        }

        /** The same between panel points: straight from point to point (a polygonal chord). */
        double hAt(double sj, double s) {
            double q = Math.max(0, Math.min(n, (s - sj) / p));
            int k = Math.min(n - 1, (int) Math.floor(q));
            double t = q - k;
            return h(k) * (1 - t) + h(k + 1) * t;
        }

        int farAt(double sj, int k) {
            return f.deckY(sj + k * p) + sign * (int) Math.round(h(k));
        }

        SpanCore.Plan run() {
            if (f.span < 8) {
                return SpanCore.Plan.empty("Span too short — under 8 blocks after the trims");
            }
            if (!slotOn[S_CHORD]) {
                return SpanCore.Plan.empty("No chord material");
            }
            int clearance = spec.i(CLEARANCE);
            if (type == THROUGH && height < clearance + 1) {
                height = clearance + 1;
                f.warnings.add("Truss raised to " + height + " so trains clear the top bracing (or use a pony truss)");
            }
            int wanted = spec.i(SPAN_LENGTH);
            spans = wanted > 0 ? Math.max(1, (int) Math.round(f.span / wanted)) : 1;
            spanLength = f.span / spans;
            n = evenPanels(spanLength, spec.i(PANEL));
            p = spanLength / n;
            inclined = spec.on(END_POSTS) && n >= 4;
            e = inclined ? 1 : 0;
            hEnd = type == THROUGH ? Math.max(clearance + 1, (int) Math.round(height * 0.6)) : Math.max(2, (int) Math.round(height * 0.5));
            curved = spec.i(CHORD) == 1 && height > hEnd && n / 2.0 - e >= 1;
            if (spec.i(CHORD) == 1 && !curved) {
                f.warnings.add("Too low or too few panels for a curved chord — it stays flat");
            }

            double[] points = new double[spans * n + 1];
            for (int i = 0; i < points.length; i++) {
                points[i] = f.s0 + i * p;
            }
            int[] pointOf = f.pointCols(points);
            int bracing = type == PONY ? BRACE_NONE : spec.i(BRACING);
            // X laterals over several panels where the panels are short, so an X runs near 45°
            int braceStep = Math.max(1, (int) Math.round((f.faceR - f.faceL + 1) * 0.8 / p));
            int deck = spec.i(DECK_MODE);
            boolean verticals = web != WARREN || spec.on(VERTICALS);
            boolean portals = type == THROUGH && spec.on(PORTALS);

            for (SpanCore.Col c : f.cols) {
                double s = c.s;
                if (s < f.s0 - 0.5 || s > f.s1 + 0.5) {
                    continue;
                }
                int j = Math.max(0, Math.min(spans - 1, (int) Math.floor((s - f.s0) / spanLength)));
                double sj = f.s0 + j * spanLength;
                int dk = f.deckY(s);
                int pt = pointOf[c.index];
                int ptSpan = pt < 0 ? 0 : Math.min(spans - 1, pt / n);
                int ptK = pt < 0 ? 0 : pt - ptSpan * n;
                double ptSj = f.s0 + ptSpan * spanLength;
                if (c.side != SpanCore.BETWEEN) {
                    if (c.lane >= w) {
                        continue;
                    }
                    f.put(c, dk, S_CHORD, P_CHORD);
                    // far chord
                    double a = sj + e * p, b = sj + spanLength - e * p;
                    if (s + c.hs > a && s - c.hs < b) {
                        double h1 = hAt(sj, Math.max(a, s - c.hs)), h2 = hAt(sj, Math.max(a, Math.min(b, s))),
                                h3 = hAt(sj, Math.min(b, s + c.hs));
                        int lo = (int) Math.round(Math.min(h1, Math.min(h2, h3))), hi = (int) Math.round(Math.max(h1, Math.max(h2, h3)));
                        f.fill(c, dk + sign * lo, dk + sign * hi, S_CHORD, P_CHORD);
                    }
                    // diagonals of every panel this column touches
                    int k0 = Math.max(0, (int) Math.floor((s - c.hs - sj) / p));
                    int k1 = Math.min(n - 1, (int) Math.floor((s + c.hs - sj) / p));
                    for (int k = k0; k <= k1; k++) {
                        diagonals(c, sj, k);
                    }
                    // verticals and end posts
                    if (pt >= 0) {
                        boolean support = ptK == 0 || pt == spans * n;
                        if (support) {
                            if (!inclined) {
                                int yn = f.deckY(points[pt]);
                                f.fill(c, yn, yn + sign * (int) Math.round(h(0)), S_CHORD, P_CHORD);
                            }
                        } else if (verticals) {
                            f.fill(c, f.deckY(points[pt]), farAt(ptSj, ptK), S_VERTICAL, P_VERTICAL);
                        }
                    }
                    continue;
                }
                if (s < f.s0 || s > f.s1) {
                    continue;
                }
                if (deck == DECK_FULL) {
                    f.put(c, dk, S_DECK, P_DECK);
                }
                if (deck != DECK_NONE && pt >= 0) {
                    f.put(c, dk, S_BEAM, P_BEAM);
                }
                boolean farHere = pt >= 0 && ((ptK >= e && ptK <= n - e && pt < spans * n) || (pt == spans * n && e == 0));
                if (bracing != BRACE_NONE && farHere) {
                    f.put(c, pt == spans * n ? farAt(ptSj, n) : farAt(ptSj, ptK), S_BRACING, P_BRACE);
                }
                if (bracing == BRACE_CROSS) {
                    double q = (s - sj) / p;
                    int bay = (int) Math.floor((q - e) / braceStep);
                    int ka = e + bay * braceStep, kb = Math.min(ka + braceStep, n - e);
                    if (q >= e && ka < kb) {
                        double sa = sj + ka * p, sb = sj + kb * p;
                        if (SpanCore.onSegment(s, c.u, sa, f.faceL, sb, f.faceR) || SpanCore.onSegment(s, c.u, sa, f.faceR, sb, f.faceL)) {
                            f.put(c, dk + sign * (int) Math.round(hAt(sj, s)), S_BRACING, P_BRACE);
                        }
                    }
                }
                if (portals && pt >= 0 && pt < spans * n + 1) {
                    boolean last = pt == spans * n;
                    int k = last ? n : ptK;
                    boolean portal = k == e || k == n - e || (ptK == 0 && e == 0);
                    // a joint between two spans with inclined posts: the point belongs to both
                    if (portal) {
                        int top = last ? farAt(ptSj, n) : farAt(ptSj, k);
                        int edge = Math.min(c.lane, f.lanesBetween - 1 - c.lane);
                        f.put(c, top, S_BRACING, P_BRACE);
                        f.put(c, top - 1, S_BRACING, P_BRACE);
                        if (edge == 0) {
                            f.fill(c, top - 3, top - 2, S_BRACING, P_BRACE);
                        } else if (edge == 1) {
                            f.put(c, top - 2, S_BRACING, P_BRACE);
                        }
                    }
                }
            }
            int piers = spec.i(PIERS);
            if (piers != PIER_NONE && slotOn[S_PIER]) {
                piers(piers);
            }

            SpanCore.Plan plan = f.finish();
            String shape = (curved ? "curved " : "") + KIND.fields.get(WEB.index).options[web] + " "
                    + KIND.fields.get(TYPE.index).options[type].toLowerCase(Locale.ROOT) + " truss";
            plan.info.add(String.format(Locale.ROOT, "Span %.0f · %s · %d blocks", f.span, shape, plan.cells.size()));
            plan.info.add(String.format(Locale.ROOT, "%s%d panels of %.1f · %d high",
                    spans > 1 ? spans + " spans of " + Math.round(spanLength) + " · " : "", n, p, height));
            return plan;
        }

        /** The web of local panel k of the span starting at sj, in this column. */
        void diagonals(SpanCore.Col c, double sj, int k) {
            double sa = sj + k * p, sb = sa + p;
            boolean up, down;
            if (inclined && k == 0) {
                up = true;
                down = false;
            } else if (inclined && k == n - 1) {
                up = false;
                down = true;
            } else {
                boolean left = k < n / 2;
                switch (web) {
                    case WARREN -> up = k % 2 == 0;
                    case HOWE -> up = (type == DECK) != left;
                    case LATTICE -> up = true;
                    default -> up = (type == DECK) == left; // Pratt: tension diagonals fall toward the middle
                }
                down = web == LATTICE || !up;
            }
            boolean endPost = inclined && (k == 0 || k == n - 1);
            int slot = endPost ? S_CHORD : S_DIAGONAL;
            int priority = endPost ? P_CHORD : P_DIAGONAL;
            if (up) {
                // from the deck chord at sa to the far chord at sb
                f.segment(c, sa, f.deckY(sa), sb, farAt(sj, k + 1), 1, slot, priority);
            }
            if (down) {
                f.segment(c, sa, farAt(sj, k), sb, f.deckY(sb), 1, slot, priority);
            }
        }

        void piers(int mode) {
            boolean ends = spec.on(END_PIERS);
            boolean noGround = false;
            for (int i = 0; i <= spans; i++) {
                if ((i == 0 || i == spans) && !ends) {
                    continue;
                }
                double sp = f.s0 + i * spanLength;
                double centre = i == 0 ? sp + 1.5 : i == spans ? sp - 1.5 : sp;
                // a truss with vertical ends bears on its far chord, one with inclined ends on the deck chord
                int top = f.deckY(sp) - 1 - (type == DECK && !inclined ? (int) Math.round(h(0)) : 0);
                for (SpanCore.Col c : f.cols) {
                    double d = c.s - centre;
                    if (d < -1.5 || d >= 1.5) {
                        continue;
                    }
                    if (c.side == SpanCore.BETWEEN && mode == PIER_LEGS) {
                        f.put(c, top, S_PIER, P_PIER); // the cap between the legs
                    } else if (!f.pier(c, top, S_PIER, P_PIER)) {
                        noGround = true;
                    }
                }
            }
            if (noGround) {
                f.warnings.add("No ground found under part of a pier");
            }
        }

        static int evenPanels(double length, int panel) {
            int n = Math.max(2, (int) Math.round(length / panel));
            if (n % 2 == 1) {
                int lower = Math.max(2, n - 1), upper = n + 1;
                n = Math.abs(length / lower - panel) <= Math.abs(length / upper - panel) ? lower : upper;
            }
            return n;
        }
    }
}
