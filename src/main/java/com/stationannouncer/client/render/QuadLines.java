package com.stationannouncer.client.render;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.render.VertexConsumer;
import org.joml.Matrix4f;

/**
 * World overlay lines drawn as thin solid bars (two crossed, double-sided
 * ribbons) on {@code RenderLayer.getDebugQuads()}, to be drawn from
 * {@code WorldRenderEvents.AFTER_ENTITIES}. Vanilla's {@code RenderLayer.getLines()}
 * breaks up and flickers in a world overlay (the PA link beams had the same bug).
 */
@Environment(EnvType.CLIENT)
public final class QuadLines {
    private QuadLines() {
    }

    /** One bar from (x1,y1,z1) to (x2,y2,z2), half-thickness t, in any direction. */
    public static void segment(Matrix4f m, VertexConsumer b, double x1, double y1, double z1,
                               double x2, double y2, double z2, double t, float r, float g, float bl) {
        double dx = x2 - x1, dy = y2 - y1, dz = z2 - z1;
        double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-6) {
            return;
        }
        dx /= len;
        dy /= len;
        dz /= len;
        // first side: direction × up (or × east when the bar is nearly vertical)
        double ax, ay, az;
        if (Math.abs(dy) > 0.9) {
            ax = 0;
            ay = dz;
            az = -dy;
        } else {
            ax = -dz;
            ay = 0;
            az = dx;
        }
        double al = Math.sqrt(ax * ax + ay * ay + az * az);
        ax = ax / al * t;
        ay = ay / al * t;
        az = az / al * t;
        // second side: direction × first
        double bx = dy * az - dz * ay, by = dz * ax - dx * az, bz = dx * ay - dy * ax;
        ribbon(m, b, x1, y1, z1, x2, y2, z2, ax, ay, az, r, g, bl);
        ribbon(m, b, x1, y1, z1, x2, y2, z2, bx, by, bz, r, g, bl);
    }

    /** The twelve edges of a box. */
    public static void box(Matrix4f m, VertexConsumer b, double x0, double y0, double z0,
                           double x1, double y1, double z1, double t, float r, float g, float bl) {
        for (double y : new double[]{y0, y1}) {
            for (double z : new double[]{z0, z1}) {
                segment(m, b, x0, y, z, x1, y, z, t, r, g, bl);
            }
        }
        for (double x : new double[]{x0, x1}) {
            for (double z : new double[]{z0, z1}) {
                segment(m, b, x, y0, z, x, y1, z, t, r, g, bl);
            }
            for (double y : new double[]{y0, y1}) {
                segment(m, b, x, y, z0, x, y, z1, t, r, g, bl);
            }
        }
    }

    private static void ribbon(Matrix4f m, VertexConsumer b, double x1, double y1, double z1,
                               double x2, double y2, double z2, double sx, double sy, double sz,
                               float r, float g, float bl) {
        quad(m, b, x1 + sx, y1 + sy, z1 + sz, x2 + sx, y2 + sy, z2 + sz,
                x2 - sx, y2 - sy, z2 - sz, x1 - sx, y1 - sy, z1 - sz, r, g, bl);
        quad(m, b, x1 - sx, y1 - sy, z1 - sz, x2 - sx, y2 - sy, z2 - sz,
                x2 + sx, y2 + sy, z2 + sz, x1 + sx, y1 + sy, z1 + sz, r, g, bl);
    }

    private static void quad(Matrix4f m, VertexConsumer b,
                             double x1, double y1, double z1, double x2, double y2, double z2,
                             double x3, double y3, double z3, double x4, double y4, double z4,
                             float r, float g, float bl) {
        b.vertex(m, (float) x1, (float) y1, (float) z1).color(r, g, bl, 1.0f).next();
        b.vertex(m, (float) x2, (float) y2, (float) z2).color(r, g, bl, 1.0f).next();
        b.vertex(m, (float) x3, (float) y3, (float) z3).color(r, g, bl, 1.0f).next();
        b.vertex(m, (float) x4, (float) y4, (float) z4).color(r, g, bl, 1.0f).next();
    }
}
