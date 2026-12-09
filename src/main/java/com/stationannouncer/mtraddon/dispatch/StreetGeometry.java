package com.stationannouncer.mtraddon.dispatch;

import org.mtr.libraries.com.google.gson.JsonArray;
import java.util.ArrayList;
import java.util.List;

/** Pure maths for street centrelines: a smooth curve through clicked points, then thinned. */
public final class StreetGeometry {
    private StreetGeometry() {
    }

    /**
     * A centripetal Catmull-Rom curve through the points (XZ), broken at sharp points
     * (straight in, straight out — City Builder Tools' rule), sampled about every
     * {@code step} blocks and thinned to within a block of the curve.
     */
    public static List<double[]> spline(List<double[]> points, List<Boolean> sharp, double step) {
        List<double[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 1; i < points.size(); i++) {
            boolean breakHere = i == points.size() - 1 || (sharp != null && i < sharp.size() && sharp.get(i));
            if (!breakHere) {
                continue;
            }
            List<double[]> run = points.subList(start, i + 1);
            List<double[]> curve = catmullRom(run, step);
            if (!out.isEmpty() && !curve.isEmpty()) {
                curve.remove(0);
            }
            out.addAll(curve);
            start = i;
        }
        return simplify(out, 1.0);
    }

    private static List<double[]> catmullRom(List<double[]> run, double step) {
        List<double[]> out = new ArrayList<>();
        if (run.size() == 2) {
            out.add(run.get(0).clone());
            out.add(run.get(1).clone());
            return out;
        }
        out.add(run.get(0).clone());
        for (int i = 0; i + 1 < run.size(); i++) {
            double[] p0 = run.get(Math.max(0, i - 1)), p1 = run.get(i), p2 = run.get(i + 1), p3 = run.get(Math.min(run.size() - 1, i + 2));
            double length = Math.hypot(p2[0] - p1[0], p2[1] - p1[1]);
            int n = Math.max(1, (int) Math.ceil(length / step));
            for (int k = 1; k <= n; k++) {
                out.add(centripetal(p0, p1, p2, p3, (double) k / n));
            }
        }
        return out;
    }

    /** Barry–Goldman form of the centripetal (alpha 0.5) Catmull-Rom between p1 and p2. */
    private static double[] centripetal(double[] p0, double[] p1, double[] p2, double[] p3, double u) {
        double t0 = 0;
        double t1 = t0 + knot(p0, p1);
        double t2 = t1 + knot(p1, p2);
        double t3 = t2 + knot(p2, p3);
        double t = t1 + (t2 - t1) * u;
        double[] a1 = lerp(p0, p1, t0, t1, t), a2 = lerp(p1, p2, t1, t2, t), a3 = lerp(p2, p3, t2, t3, t);
        double[] b1 = lerp(a1, a2, t0, t2, t), b2 = lerp(a2, a3, t1, t3, t);
        return lerp(b1, b2, t1, t2, t);
    }

    private static double knot(double[] a, double[] b) {
        return Math.max(1e-3, Math.sqrt(Math.hypot(b[0] - a[0], b[1] - a[1])));
    }

    private static double[] lerp(double[] a, double[] b, double ta, double tb, double t) {
        double span = tb - ta;
        if (Math.abs(span) < 1e-9) {
            return a.clone();
        }
        double f = (t - ta) / span;
        return new double[] {a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f};
    }

    /** Douglas–Peucker. */
    public static List<double[]> simplify(List<double[]> points, double tolerance) {
        if (points.size() < 3) {
            return new ArrayList<>(points);
        }
        boolean[] keep = new boolean[points.size()];
        keep[0] = keep[points.size() - 1] = true;
        dp(points, 0, points.size() - 1, tolerance, keep);
        List<double[]> out = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            if (keep[i]) {
                out.add(points.get(i));
            }
        }
        return out;
    }

    private static void dp(List<double[]> pts, int a, int b, double tol, boolean[] keep) {
        if (b <= a + 1) {
            return;
        }
        double[] p = pts.get(a), q = pts.get(b);
        double dx = q[0] - p[0], dz = q[1] - p[1], l2 = dx * dx + dz * dz;
        int best = -1;
        double bestD = tol;
        for (int i = a + 1; i < b; i++) {
            double[] r = pts.get(i);
            double t = l2 == 0 ? 0 : Math.max(0, Math.min(1, ((r[0] - p[0]) * dx + (r[1] - p[1]) * dz) / l2));
            double d = Math.hypot(p[0] + dx * t - r[0], p[1] + dz * t - r[1]);
            if (d > bestD) {
                bestD = d;
                best = i;
            }
        }
        if (best >= 0) {
            keep[best] = true;
            dp(pts, a, best, tol, keep);
            dp(pts, best, b, tol, keep);
        }
    }

    /** [[x, z], …] rounded to a tenth of a block. */
    public static JsonArray toJson(List<double[]> points) {
        JsonArray out = new JsonArray(points.size());
        for (double[] p : points) {
            JsonArray point = new JsonArray(2);
            point.add(Math.round(p[0] * 10) / 10.0);
            point.add(Math.round(p[1] * 10) / 10.0);
            out.add(point);
        }
        return out;
    }
}
