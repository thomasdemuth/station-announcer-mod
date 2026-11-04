package com.stationannouncer.mtr;

import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Hand placement of a curved platform edge that CONTINUES the edge beside it.
 *
 * <p>The neighbouring edge (curved, curved gap filler, or a straight platform
 * edge = a flush cut) gives a line segment in world space. That line is carried
 * on past its end — straight, or ("keep bending") turning at the same rate as
 * the last two blocks of edge did — and the new block's cut is measured against
 * it exactly the way the Curved Platform Creator measures against the rail's
 * edge line: facing = the axis nearest the track side there, depths from rays
 * into the block at its two track-face corners. So hand-placed blocks meet the
 * neighbour at the shared corner, and continue a Creator-built curve.</p>
 *
 * <p>Pure world reads, run identically on client and server.</p>
 */
public final class CurvedEdgeAuto {
    public record Result(Direction facing, int index) {
    }

    /**
     * One block's edge line (block units): left end, right end, the unit vector toward
     * the track, and whether each end is exact — not clamped at the stored range's
     * limit (−16 or 24 px), where the real line lies further out. A neighbour with an
     * exact end is preferred, and clamped ends stay out of the bend fit.
     */
    private record Seg(BlockPos pos, double lx, double lz, double rx, double rz, double sx, double sz,
                       boolean leftExact, boolean rightExact) {
        double length() {
            return Math.hypot(rx - lx, rz - lz);
        }
    }

    /** Distance from (x, z) to the nearer end of {@code seg}, plus a block for an inexact end. */
    private static double endScore(Seg seg, double x, double z) {
        double l = Math.hypot(seg.lx - x, seg.lz - z) + (seg.leftExact ? 0 : 1);
        double r = Math.hypot(seg.rx - x, seg.rz - z) + (seg.rightExact ? 0 : 1);
        return Math.min(l, r);
    }

    private static final double STEP = 0.25;
    private static final int STEPS = 16;
    /** Tightest bend auto will extrapolate: radius 2.5 blocks. */
    private static final double MAX_CURVATURE = 1 / 2.5;

    private CurvedEdgeAuto() {
    }

    /** The cut for a new edge block at {@code pos}, or null when nothing beside it gives an edge to follow. */
    public static @Nullable Result continueAt(BlockView world, BlockPos pos, boolean straight) {
        double pcx = pos.getX() + 0.5, pcz = pos.getZ() + 0.5;
        Seg best = null;
        double bestD = Double.MAX_VALUE;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                Seg seg = segAt(world, pos.add(dx, 0, dz));
                if (seg == null) {
                    continue;
                }
                double d = endScore(seg, pcx, pcz);
                if (d < bestD) {
                    bestD = d;
                    best = seg;
                }
            }
        }
        if (best == null) {
            return null;
        }
        boolean leftNear = Math.hypot(best.lx - pcx, best.lz - pcz) <= Math.hypot(best.rx - pcx, best.rz - pcz);
        double nearX = leftNear ? best.lx : best.rx, nearZ = leftNear ? best.lz : best.rz;
        double farX = leftNear ? best.rx : best.lx, farZ = leftNear ? best.rz : best.lz;
        double len = Math.hypot(nearX - farX, nearZ - farZ);
        if (len < 1e-6) {
            return null;
        }
        double tx = (nearX - farX) / len, tz = (nearZ - farZ) / len;
        // Which side of the edge the track is on, relative to the direction of travel.
        double sigma = Math.signum(tx * best.sz - tz * best.sx);
        if (sigma == 0) {
            return null;
        }

        double curvature = 0;
        if (!straight) {
            // Fit a circle through the edge's corner points over the last few blocks: one
            // block's cut is rounded to 2 px, far too coarse to read a gentle bend from,
            // but over several blocks the rounding averages out.
            List<double[]> pts = chainPoints(world, best, pos, farX, farZ, nearX, nearZ);
            double[] circle = pts.size() >= 3 ? fitCircle(pts) : null;
            if (circle != null && circle[2] < 2000) {
                double cx = circle[0], cz = circle[1], r = circle[2];
                double rx = nearX - cx, rz = nearZ - cz;
                double rl = Math.hypot(rx, rz);
                if (rl > 1e-6) {
                    // tangent at the near end, pointing the way the edge was going
                    double ntx = -rz / rl, ntz = rx / rl;
                    double[] back = pts.get(Math.max(0, pts.size() - 3));
                    if (ntx * (nearX - back[0]) + ntz * (nearZ - back[1]) < 0) {
                        ntx = -ntx;
                        ntz = -ntz;
                    }
                    tx = ntx;
                    tz = ntz;
                    double turn = Math.signum(tx * (cz - nearZ) - tz * (cx - nearX));
                    curvature = Math.max(-MAX_CURVATURE, Math.min(MAX_CURVATURE, turn / r));
                }
            }
        }

        // The edge carried on: the neighbour's own segment, then STEPS steps past its end.
        List<double[]> line = new ArrayList<>();
        line.add(new double[]{farX, farZ});
        line.add(new double[]{nearX, nearZ});
        double heading = Math.atan2(tz, tx);
        double x = nearX, z = nearZ;
        for (int i = 0; i < STEPS; i++) {
            heading += curvature * STEP / 2;
            x += Math.cos(heading) * STEP;
            z += Math.sin(heading) * STEP;
            heading += curvature * STEP / 2;
            line.add(new double[]{x, z});
        }

        // Facing: the axis nearest the track side where the line passes this cell.
        int nearest = 0;
        double nd = Double.MAX_VALUE;
        for (int i = 0; i + 1 < line.size(); i++) {
            double mx = (line.get(i)[0] + line.get(i + 1)[0]) / 2, mz = (line.get(i)[1] + line.get(i + 1)[1]) / 2;
            double d = Math.hypot(mx - pcx, mz - pcz);
            if (d < nd) {
                nd = d;
                nearest = i;
            }
        }
        double[] p0 = line.get(nearest), p1 = line.get(nearest + 1);
        double sl = Math.hypot(p1[0] - p0[0], p1[1] - p0[1]);
        double stx = (p1[0] - p0[0]) / sl, stz = (p1[1] - p0[1]) / sl;
        double sideX = sigma * -stz, sideZ = sigma * stx; // toward the track
        Direction facing = Direction.getFacing(sideX, 0, sideZ);
        if (!facing.getAxis().isHorizontal()) {
            return null;
        }

        float[] left = GapFillerBlock.rotateXZ(facing, 0, 0);
        float[] right = GapFillerBlock.rotateXZ(facing, 16, 0);
        double wx = -facing.getOffsetX(), wz = -facing.getOffsetZ(); // into the block
        Double da = depth(pos.getX() + left[0] / 16.0, pos.getZ() + left[1] / 16.0, wx, wz, line);
        Double db = depth(pos.getX() + right[0] / 16.0, pos.getZ() + right[1] / 16.0, wx, wz, line);
        if (da == null || db == null) {
            return null;
        }
        double a = da * 16, b = db * 16;
        if (Math.min(a, b) > 24 || Math.max(a, b) < -24) {
            return null; // well into the gap, or well behind the edge: nothing to continue
        }
        // At the boundary (only a hair of platform or strip in this cell, or none): the
        // nearest shape, so a row placed by hand never jumps to the item's own pick
        // halfway along a curve.
        return new Result(facing, CurvedCut.indexFor(CurvedPlatformEdgeBlock.cutFor((float) a),
                CurvedPlatformEdgeBlock.cutFor((float) b)));
    }

    /** How many blocks of edge back the bend is read from. */
    private static final int CHAIN = 8;

    /**
     * The edge's corner points from up to {@link #CHAIN} blocks back to {@code near},
     * oldest first: walks predecessor to predecessor along the edge.
     */
    private static List<double[]> chainPoints(BlockView world, Seg seg, BlockPos placing, double farX, double farZ,
                                              double nearX, double nearZ) {
        List<double[]> reversed = new ArrayList<>();
        reversed.add(new double[]{nearX, nearZ});
        reversed.add(new double[]{farX, farZ});
        java.util.Set<BlockPos> seen = new java.util.HashSet<>();
        seen.add(seg.pos);
        seen.add(placing);
        Seg current = seg;
        double fx = farX, fz = farZ, nx = nearX, nz = nearZ;
        for (int i = 0; i < CHAIN; i++) {
            Seg pred = predecessor(world, current, seen, fx, fz, nx, nz);
            if (pred == null) {
                break;
            }
            seen.add(pred.pos);
            boolean leftAtFar = Math.hypot(pred.lx - fx, pred.lz - fz) <= Math.hypot(pred.rx - fx, pred.rz - fz);
            double ox = leftAtFar ? pred.rx : pred.lx, oz = leftAtFar ? pred.rz : pred.lz;
            if (leftAtFar ? pred.rightExact : pred.leftExact) {
                reversed.add(new double[]{ox, oz}); // a clamped end is not on the curve: walk past it
            }
            nx = fx;
            nz = fz;
            fx = ox;
            fz = oz;
            current = pred;
        }
        java.util.Collections.reverse(reversed);
        return reversed;
    }

    /** Least-squares (Kåsa) circle through the points: {cx, cz, r}, or null when they are a line. */
    private static double @Nullable [] fitCircle(List<double[]> pts) {
        // Centre the points first for numerical sanity.
        double mx = 0, mz = 0;
        for (double[] p : pts) {
            mx += p[0];
            mz += p[1];
        }
        mx /= pts.size();
        mz /= pts.size();
        double sxx = 0, sxz = 0, szz = 0, sx = 0, sz = 0, sxw = 0, szw = 0, sw = 0;
        int n = pts.size();
        for (double[] p : pts) {
            double x = p[0] - mx, z = p[1] - mz, w = x * x + z * z;
            sxx += x * x;
            sxz += x * z;
            szz += z * z;
            sx += x;
            sz += z;
            sxw += x * w;
            szw += z * w;
            sw += w;
        }
        // Solve [sxx sxz sx; sxz szz sz; sx sz n] [D E F]^T = -[sxw szw sw]
        double[][] m = {{sxx, sxz, sx, -sxw}, {sxz, szz, sz, -szw}, {sx, sz, n, -sw}};
        for (int col = 0; col < 3; col++) {
            int pivot = col;
            for (int r = col + 1; r < 3; r++) {
                if (Math.abs(m[r][col]) > Math.abs(m[pivot][col])) {
                    pivot = r;
                }
            }
            double[] tmp = m[col];
            m[col] = m[pivot];
            m[pivot] = tmp;
            if (Math.abs(m[col][col]) < 1e-9) {
                return null;
            }
            for (int r = 0; r < 3; r++) {
                if (r != col) {
                    double f = m[r][col] / m[col][col];
                    for (int c = col; c < 4; c++) {
                        m[r][c] -= f * m[col][c];
                    }
                }
            }
        }
        double d = m[0][3] / m[0][0], e = m[1][3] / m[1][1], f = m[2][3] / m[2][2];
        double cx = -d / 2, cz = -e / 2;
        double r2 = cx * cx + cz * cz - f;
        if (!(r2 > 0) || Double.isNaN(r2)) {
            return null;
        }
        return new double[]{cx + mx, cz + mz, Math.sqrt(r2)};
    }

    /** The edge block before {@code seg}: one beside it whose line ends where seg's far end is. */
    private static @Nullable Seg predecessor(BlockView world, Seg seg, java.util.Set<BlockPos> skip, double farX,
                                             double farZ, double nearX, double nearZ) {
        Seg best = null;
        double bestD = 0.3;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                BlockPos p = seg.pos.add(dx, 0, dz);
                if ((dx == 0 && dz == 0) || skip.contains(p)) {
                    continue;
                }
                Seg s = segAt(world, p);
                if (s == null) {
                    continue;
                }
                double dl = Math.hypot(s.lx - farX, s.lz - farZ);
                double dr = Math.hypot(s.rx - farX, s.rz - farZ);
                double d = Math.min(dl, dr) + ((dl <= dr ? s.leftExact : s.rightExact) ? 0 : 0.1);
                // Its other end must lie back along the edge, not toward the new block.
                double ox = dl <= dr ? s.rx : s.lx, oz = dl <= dr ? s.rz : s.lz;
                boolean behind = Math.hypot(ox - nearX, oz - nearZ) > Math.hypot(farX - nearX, farZ - nearZ);
                if (behind && d < bestD) {
                    bestD = d;
                    best = s;
                }
            }
        }
        return best;
    }

    private static @Nullable Seg segAt(BlockView world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        Direction facing;
        int a, b;
        if (state.getBlock() instanceof CurvedPlatformEdgeBlock || state.getBlock() instanceof CurvedGapFillerBlock) {
            facing = state.get(CurvedPlatformEdgeBlock.TRACK_SIDE);
            a = CurvedCut.a(state);
            b = CurvedCut.b(state);
        } else if (state.getBlock() instanceof PlatformEdgeBlock) {
            facing = state.get(PlatformEdgeBlock.TRACK_SIDE);
            a = 8;
            b = 8;
        } else {
            return null;
        }
        float[] l = GapFillerBlock.rotateXZ(facing, 0, CurvedPlatformEdgeBlock.depthPx(a));
        float[] r = GapFillerBlock.rotateXZ(facing, 16, CurvedPlatformEdgeBlock.depthPx(b));
        return new Seg(pos, pos.getX() + l[0] / 16.0, pos.getZ() + l[1] / 16.0,
                pos.getX() + r[0] / 16.0, pos.getZ() + r[1] / 16.0, facing.getOffsetX(), facing.getOffsetZ(),
                a > 0 && a < CurvedCut.VALUES - 1, b > 0 && b < CurvedCut.VALUES - 1);
    }

    /** Distance (blocks) along the ray to the polyline (nearest crossing, |t| ≤ 3); null = no crossing. */
    private static @Nullable Double depth(double cx, double cz, double wx, double wz, List<double[]> line) {
        Double best = null;
        for (int j = 0; j + 1 < line.size(); j++) {
            double[] p = line.get(j), q = line.get(j + 1);
            double sx = q[0] - p[0], sz = q[1] - p[1];
            double denom = wx * sz - wz * sx;
            if (Math.abs(denom) < 1e-9) {
                continue;
            }
            double qx = p[0] - cx, qz = p[1] - cz;
            double t = (qx * sz - qz * sx) / denom;
            double u = (qx * wz - qz * wx) / denom;
            if (u < -1e-6 || u > 1 + 1e-6 || Math.abs(t) > 3) {
                continue;
            }
            if (best == null || Math.abs(t) < Math.abs(best)) {
                best = t;
            }
        }
        return best;
    }
}
