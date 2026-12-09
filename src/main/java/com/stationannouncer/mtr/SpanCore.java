package com.stationannouncer.mtr;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.DoubleUnaryOperator;

/**
 * What the span tools (Arch, Truss and Suspension Bridge Creators) share —
 * PURE JAVA, no Minecraft types, so the engines run offline
 * ({@code tools/bridge_test/BridgeTypesTest.java}).
 *
 * <p><b>Frame.</b> Every world column near the picked track gets a distance
 * along it ({@code s}) and a sideways offset ({@code u}, + = right of travel)
 * from {@link SweepGeometry#columns} — world → structure, so everything
 * FOLLOWS the curve without gaps. Each column is then filed into a
 * <i>side</i> (left band / between the bands / right band) and a <i>lane</i>
 * (one block wide strip counted outward from the band's inner face, or from
 * the left face between them). A truss plane, a cable or a tower leg is a
 * lane; on a curve a lane is the deck-edge polyline.</p>
 *
 * <p><b>Members.</b> Sloping members are stepped lines: a column takes every
 * cell the line passes through across its own stretch of track
 * ({@link Frame#segment}, {@link Frame#curve}) — the approach the arch's
 * lacing uses. Members at one point of the track (verticals, hangers, struts)
 * go into the ONE column per lane that is nearest to the point
 * ({@link Frame#pointCols}), so they never double up on the outside of a
 * curve or drop out on the inside.</p>
 *
 * <p><b>Safety.</b> {@link Frame#put} refuses the train envelope (tracks
 * ± 1.5 sideways, rail .. rail + clearance); the caller only writes into
 * replaceable cells. {@link #groundBelow} finds real ground looking through a
 * thin existing deck.</p>
 */
public final class SpanCore {
    public static final int NO_GROUND = Integer.MIN_VALUE;
    public static final int GROUND_SCAN = 160;

    private SpanCore() {
    }

    /** The world as the engines see it: is this cell ground (solid, not a fluid, not a tree)? */
    public interface Terrain {
        boolean ground(int x, int y, int z);

        int bottomY();

        int topY();
    }

    /**
     * Top ground block of a column at or below {@code fromY}. A thin solid
     * layer just under the rail with open space below it is a DECK (an
     * existing viaduct, the Bridge Creator's deck), not ground: the search
     * carries on under it.
     */
    public static int groundBelow(Terrain t, int x, int z, int fromY, int scan) {
        int bottom = Math.max(t.bottomY(), fromY - scan);
        int deckZone = fromY - 7;
        for (int y = Math.min(fromY, t.topY() - 1); y >= bottom; y--) {
            if (!t.ground(x, y, z)) {
                continue;
            }
            if (y >= deckZone) {
                int open = -1;
                for (int d = 1; d <= 6 && y - d >= bottom; d++) {
                    if (!t.ground(x, y - d, z)) {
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

    /** Horizontal unit tangent of a path at s. */
    public static double[] tangent(SweepGeometry.PathFn path, double length, double s) {
        double[] a = path.at(Math.max(0, s - 0.5));
        double[] b = path.at(Math.min(length, s + 0.5));
        double tx = b[0] - a[0], tz = b[2] - a[2];
        double len = Math.sqrt(tx * tx + tz * tz);
        return len < 1e-9 ? new double[]{1, 0} : new double[]{tx / len, tz / len};
    }

    /** Within ~half a block of the segment a → b (any two coordinates). */
    public static boolean onSegment(double s, double u, double sa, double ua, double sb, double ub) {
        double ds = sb - sa, du = ub - ua;
        double len2 = ds * ds + du * du;
        double t = len2 <= 0 ? 0 : Math.max(0, Math.min(1, ((s - sa) * ds + (u - ua) * du) / len2));
        double es = sa + ds * t - s, eu = ua + du * t - u;
        return es * es + eu * eu <= 0.25;
    }

    /** x 26 bits · z 26 bits · y 12 bits — the same layout as {@code BlockPos.asLong}. */
    public static long pack(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }

    public static int unpackX(long p) {
        return (int) (p >> 38);
    }

    public static int unpackY(long p) {
        return (int) (p << 52 >> 52);
    }

    public static int unpackZ(long p) {
        return (int) (p << 26 >> 38);
    }

    public static final int LEFT = -1, BETWEEN = 0, RIGHT = 1;

    /** One world column of the frame. */
    public static final class Col {
        public final int x, z, index;
        /** Distance along the track / sideways offset (+ = right of travel) of the column centre. */
        public final double s, u;
        /** {@link #LEFT} band, {@link #BETWEEN} the bands, {@link #RIGHT} band. */
        public final int side;
        /** Bands: 0 = against the inner face, counting outward. Between: 0 = against the left band. */
        public final int lane;
        /** Half the stretch of track this column stands for (0.5 on a straight, more on the inside of a curve). */
        public double hs = 0.5;

        Col(int x, int z, int index, double s, double u, int side, int lane) {
            this.x = x;
            this.z = z;
            this.index = index;
            this.s = s;
            this.u = u;
            this.side = side;
            this.lane = lane;
        }
    }

    /** What an engine hands back: cell → slot, plus what to tell the player. */
    public static final class Plan {
        /** {@link #pack}ed cell → material slot. */
        public final Map<Long, Integer> cells;
        public final List<String> info = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
        public final double span;
        public boolean tooBig;

        public Plan(Map<Long, Integer> cells, double span) {
            this.cells = cells;
            this.span = span;
        }

        public static Plan empty(String warning) {
            Plan p = new Plan(new HashMap<>(), 0);
            p.warnings.add(warning);
            return p;
        }
    }

    public static class Frame {
        public final Terrain terrain;
        public final SweepGeometry.PathFn path;
        public final double length, trackMin, trackMax;
        /** The span along the track (after the trims). */
        public final double s0, s1, span;
        /** Inner faces of the two bands. */
        public final double faceL, faceR;
        /** Lanes between the two bands. */
        public final int lanesBetween;
        public final int clearance;
        public final List<Col> cols = new ArrayList<>();
        public final List<String> warnings = new ArrayList<>();
        public boolean tooBig;
        private final boolean[] slotOn;
        private final int maxCells;
        private final Map<Long, Integer> cells = new HashMap<>();
        private final Map<Long, Integer> prio = new HashMap<>();
        private final Map<Long, List<Col>> lanes = new HashMap<>();

        /**
         * @param sideGap   blocks between the outermost rail and each band's inner face
         * @param bandLanes lanes each band needs (the widest member plus its footing)
         * @param slotOn    which material slots have a block (the others are never claimed)
         */
        public Frame(Terrain terrain, SweepGeometry.PathFn path, double trackMin, double trackMax, int trimStart,
                     int trimEnd, int sideGap, int bandLanes, int clearance, boolean[] slotOn, int maxCells) {
            this.terrain = terrain;
            this.path = path;
            this.trackMin = Math.min(0, trackMin);
            this.trackMax = Math.max(0, trackMax);
            this.clearance = clearance;
            this.slotOn = slotOn;
            this.maxCells = maxCells;
            length = path.length();
            s0 = Math.min(length, trimStart);
            s1 = Math.max(s0, length - trimEnd);
            span = s1 - s0;
            faceL = this.trackMin - sideGap + 0.5;
            faceR = this.trackMax + sideGap - 0.5;
            lanesBetween = (int) Math.floor(faceR - faceL) + 1;
            if (span <= 0) {
                return;
            }
            Map<Long, SweepGeometry.Column> raw = SweepGeometry.columns(path, faceL - bandLanes - 1.0, faceR + bandLanes + 1.0);
            List<SweepGeometry.Column> sorted = new ArrayList<>(raw.values());
            // a fixed order, so the same pick always plans the same blocks
            sorted.sort(Comparator.<SweepGeometry.Column>comparingInt(c -> c.x).thenComparingInt(c -> c.z));
            for (SweepGeometry.Column c : sorted) {
                int side, lane;
                if (c.u < faceL) {
                    side = LEFT;
                    lane = (int) Math.floor(faceL - c.u);
                } else if (c.u > faceR) {
                    side = RIGHT;
                    lane = (int) Math.floor(c.u - faceR);
                } else {
                    side = BETWEEN;
                    lane = (int) Math.floor(c.u - faceL);
                }
                if (side != BETWEEN && lane >= bandLanes) {
                    continue;
                }
                Col col = new Col(c.x, c.z, cols.size(), c.s, c.u, side, lane);
                cols.add(col);
                lanes.computeIfAbsent(laneKey(side, lane), k -> new ArrayList<>()).add(col);
            }
            for (List<Col> lane : lanes.values()) {
                lane.sort(Comparator.comparingDouble(c -> c.s));
                for (int i = 0; i < lane.size(); i++) {
                    double gap = 1;
                    if (i > 0) {
                        gap = Math.max(gap, lane.get(i).s - lane.get(i - 1).s);
                    }
                    if (i + 1 < lane.size()) {
                        gap = Math.max(gap, lane.get(i + 1).s - lane.get(i).s);
                    }
                    lane.get(i).hs = Math.min(1.0, gap / 2);
                }
            }
        }

        private static long laneKey(int side, int lane) {
            return ((long) (side + 1) << 32) | (lane & 0xFFFFFFFFL);
        }

        public double railY(double s) {
            return path.at(Math.max(0, Math.min(length, s)))[1];
        }

        /** The block the rail lies on (deck level) at s. */
        public int deckY(double s) {
            return (int) Math.floor(railY(s)) - 1;
        }

        /**
         * For each column, the index of the point it carries (−1 = none): per
         * lane, the ONE column nearest each point (within a block of it).
         */
        public int[] pointCols(double[] points) {
            int[] out = new int[cols.size()];
            java.util.Arrays.fill(out, -1);
            if (points.length == 0) {
                return out;
            }
            double mid = (s0 + s1) / 2;
            for (List<Col> lane : lanes.values()) {
                Col[] best = new Col[points.length];
                for (Col c : lane) {
                    int k = nearest(points, c.s);
                    double d = Math.abs(c.s - points[k]);
                    if (d > 1.0) {
                        continue;
                    }
                    Col b = best[k];
                    if (b == null) {
                        best[k] = c;
                        continue;
                    }
                    double bd = Math.abs(b.s - points[k]);
                    // ties go to the column nearer mid-span, so both halves of a bridge agree
                    if (d < bd - 1e-6 || (Math.abs(d - bd) <= 1e-6 && Math.abs(c.s - mid) < Math.abs(b.s - mid))) {
                        best[k] = c;
                    }
                }
                for (int k = 0; k < best.length; k++) {
                    if (best[k] != null) {
                        out[best[k].index] = k;
                    }
                }
            }
            return out;
        }

        private static int nearest(double[] sorted, double s) {
            int lo = 0, hi = sorted.length - 1;
            while (hi - lo > 1) {
                int m = (lo + hi) >>> 1;
                if (sorted[m] <= s) {
                    lo = m;
                } else {
                    hi = m;
                }
            }
            return Math.abs(sorted[lo] - s) <= Math.abs(sorted[hi] - s) ? lo : hi;
        }

        /** The train envelope: over the tracks (± 1.5), from rail level up to the clearance. */
        public boolean protectedCell(Col c, int y) {
            if (c.u < trackMin - 1.5 || c.u > trackMax + 1.5) {
                return false;
            }
            int rail = (int) Math.floor(railY(c.s));
            return y >= rail && y < rail + clearance;
        }

        /** Claims a cell for a slot; the lowest priority number wins a contested cell. */
        public void put(Col c, int y, int slot, int priority) {
            if (!slotOn[slot] || y < terrain.bottomY() || y >= terrain.topY() || protectedCell(c, y)) {
                return;
            }
            long pos = pack(c.x, y, c.z);
            Integer had = prio.get(pos);
            if (had != null && had <= priority) {
                return;
            }
            if (had == null && cells.size() >= maxCells) {
                tooBig = true;
                return;
            }
            prio.put(pos, priority);
            cells.put(pos, slot);
        }

        public void fill(Col c, int fromY, int toY, int slot, int priority) {
            for (int y = Math.min(fromY, toY); y <= Math.max(fromY, toY); y++) {
                put(c, y, slot, priority);
            }
        }

        /**
         * A straight member from cell height {@code ya} at {@code sa} to
         * {@code yb} at {@code sb}: this column's share of it (every cell the
         * line crosses over the column's stretch of track), {@code thick} cells tall.
         */
        public void segment(Col c, double sa, double ya, double sb, double yb, int thick, int slot, int priority) {
            if (sb < sa) {
                segment(c, sb, yb, sa, ya, thick, slot, priority);
                return;
            }
            if (c.s + c.hs <= sa + 1e-9 || c.s - c.hs >= sb - 1e-9) {
                return;
            }
            double a = Math.max(sa, c.s - c.hs), b = Math.min(sb, c.s + c.hs);
            double len = sb - sa;
            double y1 = len <= 0 ? ya : ya + (yb - ya) * (a - sa) / len;
            double y2 = len <= 0 ? yb : ya + (yb - ya) * (b - sa) / len;
            int lo = (int) Math.floor(Math.min(y1, y2) + 0.5), hi = (int) Math.floor(Math.max(y1, y2) + 0.5);
            fill(c, lo, hi + thick - 1, slot, priority);
        }

        /** Lowest cell a curve of cell heights passes through across this column. */
        public int lo(Col c, DoubleUnaryOperator f) {
            return (int) Math.floor(Math.min(f.applyAsDouble(c.s), Math.min(f.applyAsDouble(c.s - c.hs), f.applyAsDouble(c.s + c.hs))) + 0.5);
        }

        public int hi(Col c, DoubleUnaryOperator f) {
            return (int) Math.floor(Math.max(f.applyAsDouble(c.s), Math.max(f.applyAsDouble(c.s - c.hs), f.applyAsDouble(c.s + c.hs))) + 0.5);
        }

        /** This column's share of a curved member (cell heights from {@code f}), {@code thick} cells tall. */
        public void curve(Col c, DoubleUnaryOperator f, int thick, int slot, int priority) {
            fill(c, lo(c, f), hi(c, f) + thick - 1, slot, priority);
        }

        /**
         * Fills a column from {@code top} down to real ground (a pier, a tower
         * leg, an anchorage). False when there is no ground under it.
         */
        public boolean pier(Col c, int top, int slot, int priority) {
            int g = groundBelow(terrain, c.x, c.z, (int) Math.floor(railY(c.s)) + 2, GROUND_SCAN);
            if (g == NO_GROUND) {
                return false;
            }
            for (int y = top; y > g; y--) {
                put(c, y, slot, priority);
            }
            return true;
        }

        public Plan finish() {
            Plan p = new Plan(cells, span);
            p.tooBig = tooBig;
            p.warnings.addAll(warnings);
            return p;
        }
    }
}
