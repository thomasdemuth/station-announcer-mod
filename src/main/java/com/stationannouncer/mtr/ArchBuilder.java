package com.stationannouncer.mtr;

import net.minecraft.block.BlockState;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Plans an arch bridge over a picked track. Runs the same on the server
 * (Build) and the client (the ghost), against an {@link EarthworksBuilder.View}.
 *
 * <p><b>Frame.</b> Every world column near the track gets a distance along it
 * ({@code s}) and a sideways offset ({@code u}, + = right of travel) from
 * {@link SweepGeometry#columns} — world → arch, so the ribs FOLLOW the curve
 * without gaps: the outer rib stretches, the inner one squeezes. Heights are
 * plain world y, so on a grade the arch keeps its own shape and only its feet
 * and the deck follow the ground and the rail.</p>
 *
 * <p><b>Ribs.</b> One rib each side of ALL the tracks (the clicked one plus its
 * parallel companions: {@code trackMin..trackMax} sideways), {@code sideGap}
 * blocks beyond the outermost rail, {@code width} blocks thick. The lower
 * chord is a rampant parabola through the two feet and the crown at mid-span:
 * {@code p(t) = yA(1−t) + yB·t + 4b·t(1−t)}, so the feet may sit at different
 * heights (a valley with one high side) and the curve stays smooth. The
 * upper chord is {@code depth−1} above it.</p>
 *
 * <p><b>Feet.</b> Half-through and deck arches drop each foot to real ground
 * at its end (the lower of the two ribs' ground, so neither floats); a
 * through arch springs from the deck girder. Footings fill down to ground
 * under each foot (piers into a riverbed work the same way).</p>
 *
 * <p><b>Members</b> at panel points (panels stretched to fit the span):
 * hangers from the lower chord down to the deck girder wherever the arch is
 * above the deck, posts from the upper chord up to it wherever it is below,
 * struts (and X bracing) across the tracks only where the lower chord clears
 * the rail by {@code clearance}.</p>
 *
 * <p><b>Safety.</b> Blocks only go into replaceable cells (air, water, plants,
 * snow) — terrain, trees, MTR blocks and your builds are left alone, so a rib
 * running into a hillside simply disappears into it — and nothing is ever
 * placed in the train envelope over the tracks.</p>
 */
public final class ArchBuilder {
    public static final int MAX_CHANGES = 400_000;
    private static final int GROUND_SCAN = 160;
    private static final int FOOTING_DEPTH = 64;
    private static final int NO_GROUND = Integer.MIN_VALUE;

    // member priority: the first (lowest) claim of a cell wins
    private static final int P_RIB = 0, P_LACING = 1, P_GIRDER = 2, P_HANGER = 3, P_POST = 4, P_BRACE = 5,
            P_DECK = 6, P_FOOTING = 7;

    public record Result(LinkedHashMap<BlockPos, BlockState> changes, double span, int footA, int footB, int crown,
                         int railMid, int panels, int kept, List<String> warnings, List<ArchSpec.Slot> badMaterials,
                         boolean tooBig) {
        static Result empty(String warning) {
            return new Result(new LinkedHashMap<>(), 0, 0, 0, 0, 0, 0, 0, List.of(warning), List.of(), false);
        }
    }

    private ArchBuilder() {
    }

    /**
     * @param path     the reference track, running from the first node clicked
     * @param trackMin sideways offset of the leftmost track (≤ 0), + = right of travel
     * @param trackMax sideways offset of the rightmost track (≥ 0)
     */
    public static Result plan(EarthworksBuilder.View view, SweepGeometry.PathFn path, double trackMin, double trackMax,
                              ArchSpec spec) {
        spec.clamp();
        return new Plan(view, path, trackMin, trackMax, spec).run();
    }

    private static final class Plan {
        final EarthworksBuilder.View view;
        final SweepGeometry.PathFn path;
        final ArchSpec spec;
        final double trackMin, trackMax;
        final double length, s0, s1, span;
        final double innerL, innerR;
        final int w;
        final boolean braced, single;
        final int d; // chord-to-chord offset (0 for a single line)
        final BlockState[] mat = new BlockState[ArchSpec.Slot.values().length];
        final List<ArchSpec.Slot> bad = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();
        final Map<BlockPos, BlockState> want = new HashMap<>();
        final Map<BlockPos, Integer> prio = new HashMap<>();
        double yA, yB, b;
        int n;
        double p;
        int braceStep = 1;
        int kept;
        boolean tooBig;

        Plan(EarthworksBuilder.View view, SweepGeometry.PathFn path, double trackMin, double trackMax, ArchSpec spec) {
            this.view = view;
            this.path = path;
            this.spec = spec;
            this.trackMin = Math.min(0, trackMin);
            this.trackMax = Math.max(0, trackMax);
            length = path.length();
            s0 = Math.min(length, spec.trimStart);
            s1 = Math.max(s0, length - spec.trimEnd);
            span = s1 - s0;
            innerL = this.trackMin - spec.sideGap;
            innerR = this.trackMax + spec.sideGap;
            w = spec.width;
            braced = spec.rib == ArchSpec.Rib.BRACED;
            single = spec.rib == ArchSpec.Rib.SINGLE;
            d = single ? 0 : spec.depth - 1;
            for (ArchSpec.Slot slot : ArchSpec.Slot.values()) {
                String m = spec.material(slot);
                BlockState st = BridgeSpec.parseMaterial(m);
                mat[slot.ordinal()] = st;
                if (st == null && m != null && !m.isBlank()) {
                    bad.add(slot);
                }
            }
        }

        double railY(double s) {
            return path.at(Math.max(0, Math.min(length, s)))[1];
        }

        int deckY(double s) {
            return (int) Math.floor(railY(s)) - 1;
        }

        /** Lower chord height at s (clamped to the span). */
        double lower(double s) {
            double t = span <= 0 ? 0 : Math.max(0, Math.min(1, (s - s0) / span));
            return yA * (1 - t) + yB * t + 4 * b * t * (1 - t);
        }

        double upper(double s) {
            return lower(s) + d;
        }

        double panelPoint(int k) {
            return s0 + k * p;
        }

        Result run() {
            if (span < 8) {
                return Result.empty("Span too short — under 8 blocks after the trims");
            }
            if (mat[ArchSpec.Slot.RIB.ordinal()] == null) {
                return Result.empty("No rib material");
            }
            n = Math.max(2, (int) Math.round(span / spec.panel));
            p = span / n;
            double sMid = (s0 + s1) / 2;
            int railMid = (int) Math.floor(railY(sMid));

            // ------------------------------------------------------- feet
            if (spec.type == ArchSpec.Type.THROUGH) {
                yA = deckY(s0);
                yB = deckY(s1);
            } else {
                yA = foot(s0);
                yB = foot(s1);
            }
            double upperCrown = spec.type == ArchSpec.Type.DECK
                    ? deckY(sMid) - 1 - spec.rise
                    : railMid + spec.rise;
            double lowerCrown = upperCrown - d;
            // the crown stays where it was asked for: a foot that would leave less than 3 blocks
            // of rise goes down into the ground instead (the rib simply meets the hillside lower)
            double maxFoot = lowerCrown - 3;
            if (yA > maxFoot || yB > maxFoot) {
                warnings.add(spec.type == ArchSpec.Type.DECK
                        ? "Valley shallow here — the feet go into the banks"
                        : "Crown barely above the feet — raise the crown");
                yA = Math.min(yA, maxFoot);
                yB = Math.min(yB, maxFoot);
            }
            b = Math.max(0, lowerCrown - (yA + yB) / 2);
            if (spec.type != ArchSpec.Type.DECK && lower(sMid) < railMid + spec.clearance && spec.bracing != ArchSpec.Bracing.NONE) {
                warnings.add("Arch too low for bracing over the tracks (needs " + spec.clearance + " above the rail)");
            }

            // ---------------------------------------------------- columns
            double uMin = innerL - w - 1.5, uMax = innerR + w + 1.5;
            Map<Long, SweepGeometry.Column> cols = SweepGeometry.columns(path, uMin, uMax);
            // struts every few panels, so the X between two struts runs at roughly 45° (every
            // panel over a wide line reads as a solid roof in full blocks); symmetric about mid-span
            braceStep = Math.max(1, (int) Math.ceil((innerR - innerL) * 0.7 / p));
            boolean[] bracedPoint = new boolean[n + 1];
            for (int k = 0; k <= n; k++) {
                double sk = panelPoint(k);
                bracedPoint[k] = spec.type != ArchSpec.Type.DECK && spec.bracing != ArchSpec.Bracing.NONE
                        && Math.floorMod(k - n / 2, braceStep) == 0
                        && lower(sk) >= Math.floor(railY(sk)) + spec.clearance;
            }
            for (SweepGeometry.Column c : cols.values()) {
                column(c, bracedPoint);
                if (tooBig) {
                    break;
                }
            }

            // ----------------------------------------------------- resolve
            LinkedHashMap<BlockPos, BlockState> changes = new LinkedHashMap<>();
            for (Map.Entry<BlockPos, BlockState> e : want.entrySet()) {
                BlockState now = view.get(e.getKey());
                if (now.isAir() || now.isReplaceable()) {
                    if (now != e.getValue()) {
                        changes.put(e.getKey(), e.getValue());
                    }
                } else {
                    kept++;
                }
            }
            return new Result(changes, span, (int) Math.round(yA), (int) Math.round(yB),
                    (int) Math.floor(upper(sMid)), railMid, n, kept, warnings, bad, tooBig);
        }

        /** Lower-chord height of a foot at path distance s: the lower ground of the two ribs, never above the deck. */
        int foot(double s) {
            double[] c = path.at(s);
            double[] t = tangent(s);
            int rail = (int) Math.floor(c[1]);
            int best = Integer.MAX_VALUE;
            for (double u : new double[]{innerL - (w - 1) / 2.0, innerR + (w - 1) / 2.0}) {
                int x = (int) Math.floor(c[0] - t[1] * u);
                int z = (int) Math.floor(c[2] + t[0] * u);
                int g = ground(x, z, rail + 2);
                if (g != NO_GROUND) {
                    best = Math.min(best, g + 1);
                }
            }
            if (best == Integer.MAX_VALUE) {
                warnings.add("No ground found under a foot — it stops " + (GROUND_SCAN / 4) + " below the rail");
                best = rail - GROUND_SCAN / 4;
            }
            return Math.min(best, rail - 2);
        }

        double[] tangent(double s) {
            double[] a = path.at(Math.max(0, s - 0.5));
            double[] b2 = path.at(Math.min(length, s + 0.5));
            double tx = b2[0] - a[0], tz = b2[2] - a[2];
            double len = Math.sqrt(tx * tx + tz * tz);
            return len < 1e-9 ? new double[]{1, 0} : new double[]{tx / len, tz / len};
        }

        /**
         * Top ground block of a column at or below {@code fromY}: solid, not a fluid, not a tree.
         * A thin solid layer just under the rail with open space below it is a DECK (an existing
         * viaduct, the Bridge Creator's deck), not ground: the search carries on under it.
         */
        int ground(int x, int z, int fromY) {
            int bottom = Math.max(view.bottomY(), fromY - GROUND_SCAN);
            int deckZone = fromY - 7;
            for (int y = Math.min(fromY, view.topY() - 1); y >= bottom; y--) {
                BlockState s = view.get(new BlockPos(x, y, z));
                if (!isGround(s)) {
                    continue;
                }
                if (y >= deckZone) {
                    int open = -1;
                    for (int d = 1; d <= 6 && y - d >= bottom; d++) {
                        if (!isGround(view.get(new BlockPos(x, y - d, z)))) {
                            open = y - d;
                            break;
                        }
                    }
                    if (open >= 0) {
                        y = open + 1;
                        continue;
                    }
                }
                return y;
            }
            return NO_GROUND;
        }

        static boolean isGround(BlockState s) {
            return !s.isAir() && !s.isReplaceable() && s.getFluidState().isEmpty()
                    && !s.isIn(BlockTags.LEAVES) && !s.isIn(BlockTags.LOGS);
        }

        // --------------------------------------------------------- per column

        void column(SweepGeometry.Column c, boolean[] bracedPoint) {
            double s = c.s, u = c.u;
            boolean inSpan = s >= s0 - 0.5 && s <= s1 + 0.5;
            boolean leftRib = u < innerL + 0.5 && u >= innerL - w + 0.5;
            boolean rightRib = u > innerR - 0.5 && u <= innerR + w - 0.5;
            boolean between = u >= innerL + 0.5 && u <= innerR - 0.5;
            boolean innermost = leftRib ? u > innerL - 0.5 : rightRib && u < innerR + 0.5;
            int k = nearestPanel(s);
            boolean atPanel = k >= 0;

            if ((leftRib || rightRib) && inSpan) {
                // chords / solid rib
                if (spec.rib == ArchSpec.Rib.SOLID) {
                    fill(c, lo(this::lower, s), hi(this::upper, s), ArchSpec.Slot.RIB, P_RIB);
                } else {
                    fill(c, lo(this::upper, s), hi(this::upper, s), ArchSpec.Slot.RIB, P_RIB);
                    if (braced) {
                        fill(c, lo(this::lower, s), hi(this::lower, s), ArchSpec.Slot.RIB, P_RIB);
                        lacing(c, s);
                    }
                }
                int deck = deckY(s);
                if (spec.deck != ArchSpec.Deck.NONE && s >= s0 && s <= s1) {
                    put(c, deck, ArchSpec.Slot.GIRDER, P_GIRDER);
                }
                if (atPanel) {
                    double sk = panelPoint(k);
                    int dk = deckY(sk);
                    int low = (int) Math.floor(lower(sk));
                    int up = (int) Math.floor(upper(sk));
                    if (spec.type != ArchSpec.Type.DECK && spec.hangers && innermost && k > 0 && k < n && low - 1 > dk) {
                        fill(c, dk + 1, low - 1, ArchSpec.Slot.HANGER, P_HANGER);
                    }
                    if (spec.type != ArchSpec.Type.THROUGH && up + 1 < dk) {
                        fill(c, up + 1, dk - 1, ArchSpec.Slot.POST, P_POST);
                    }
                }
            }
            if (between && s >= s0 && s <= s1) {
                if (spec.deck == ArchSpec.Deck.FULL) {
                    put(c, deckY(s), ArchSpec.Slot.DECK, P_DECK);
                }
                if (atPanel && bracedPoint[k] && k > 0 && k < n) {
                    put(c, (int) Math.floor(upper(panelPoint(k))), ArchSpec.Slot.BRACING, P_BRACE);
                }
                if (spec.bracing == ArchSpec.Bracing.CROSS) {
                    int j = (int) Math.floor((s - s0) / p);
                    int ja = j - Math.floorMod(j - n / 2, braceStep), jb = ja + braceStep;
                    if (ja >= 1 && jb <= n - 1 && bracedPoint[ja] && bracedPoint[jb]) {
                        double sa = panelPoint(ja), sb = panelPoint(jb);
                        if (onSegment(s, u, sa, innerL, sb, innerR) || onSegment(s, u, sa, innerR, sb, innerL)) {
                            put(c, (int) Math.floor(upper(s)), ArchSpec.Slot.BRACING, P_BRACE);
                        }
                    }
                }
            }
            // footings under each foot
            if (spec.footings && spec.type != ArchSpec.Type.THROUGH && u >= innerL - w - 0.5 && u <= innerR + w + 0.5
                    && !between) {
                for (int end = 0; end < 2; end++) {
                    double se = end == 0 ? s0 : s1;
                    double inward = end == 0 ? s - se : se - s;
                    if (inward >= -1.5 && inward <= 2.5) {
                        int top = (int) Math.floor(end == 0 ? yA : yB);
                        footing(c, top);
                    }
                }
            }
        }

        /** The panel point within half a block of s, or −1. */
        int nearestPanel(double s) {
            if (s < s0 - 0.5 || s > s1 + 0.5) {
                return -1;
            }
            int k = (int) Math.round((s - s0) / p);
            k = Math.max(0, Math.min(n, k));
            return Math.abs(s - panelPoint(k)) < 0.5 ? k : -1;
        }

        void lacing(SweepGeometry.Column c, double s) {
            int k = Math.max(0, Math.min(n - 1, (int) Math.floor((s - s0) / p)));
            double sa = panelPoint(k), sb = panelPoint(k + 1);
            boolean down = k % 2 == 0;
            java.util.function.DoubleUnaryOperator diag = x -> {
                double t = Math.max(0, Math.min(1, (x - sa) / (sb - sa)));
                double ya = down ? upper(sa) : lower(sa);
                double yb = down ? lower(sb) : upper(sb);
                return ya + (yb - ya) * t;
            };
            int floorY = lo(this::lower, s), ceilY = hi(this::upper, s);
            int a = Math.max(floorY, lo(diag, s)), z = Math.min(ceilY, hi(diag, s));
            fill(c, a, z, ArchSpec.Slot.LACING, P_LACING);
            if (spec.verticals && nearestPanel(s) >= 0) {
                fill(c, floorY, ceilY, ArchSpec.Slot.LACING, P_LACING);
            }
        }

        void footing(SweepGeometry.Column c, int top) {
            int bottom = Math.max(view.bottomY(), top - FOOTING_DEPTH);
            for (int y = top; y >= bottom; y--) {
                BlockState now = view.get(new BlockPos(c.x, y, c.z));
                if (isGround(now)) {
                    return;
                }
                put(c, y, ArchSpec.Slot.FOOTING, P_FOOTING);
            }
        }

        /** Within ~half a block of the segment (s,u) a → b. */
        static boolean onSegment(double s, double u, double sa, double ua, double sb, double ub) {
            double ds = sb - sa, du = ub - ua;
            double len2 = ds * ds + du * du;
            double t = len2 <= 0 ? 0 : Math.max(0, Math.min(1, ((s - sa) * ds + (u - ua) * du) / len2));
            double es = sa + ds * t - s, eu = ua + du * t - u;
            return es * es + eu * eu <= 0.25;
        }

        /** Lowest block a curve passes through across this column (±half a block along the track). */
        int lo(java.util.function.DoubleUnaryOperator f, double s) {
            return (int) Math.floor(Math.min(f.applyAsDouble(s), Math.min(f.applyAsDouble(s - 0.5), f.applyAsDouble(s + 0.5))));
        }

        int hi(java.util.function.DoubleUnaryOperator f, double s) {
            return (int) Math.floor(Math.max(f.applyAsDouble(s), Math.max(f.applyAsDouble(s - 0.5), f.applyAsDouble(s + 0.5))));
        }

        void fill(SweepGeometry.Column c, int fromY, int toY, ArchSpec.Slot slot, int priority) {
            for (int y = fromY; y <= toY; y++) {
                put(c, y, slot, priority);
            }
        }

        void put(SweepGeometry.Column c, int y, ArchSpec.Slot slot, int priority) {
            BlockState state = mat[slot.ordinal()];
            if (state == null || y < view.bottomY() || y >= view.topY()) {
                return;
            }
            if (protectedCell(c, y)) {
                return;
            }
            BlockPos pos = new BlockPos(c.x, y, c.z);
            Integer had = prio.get(pos);
            if (had != null && had <= priority) {
                return;
            }
            if (had == null && want.size() >= MAX_CHANGES) {
                tooBig = true;
                return;
            }
            prio.put(pos, priority);
            want.put(pos, state);
        }

        /** The train envelope: over the tracks (± 1.5), from rail level up to the clearance. */
        boolean protectedCell(SweepGeometry.Column c, int y) {
            if (c.u < trackMin - 1.5 || c.u > trackMax + 1.5) {
                return false;
            }
            int rail = (int) Math.floor(railY(c.s));
            return y >= rail && y < rail + spec.clearance;
        }
    }
}
