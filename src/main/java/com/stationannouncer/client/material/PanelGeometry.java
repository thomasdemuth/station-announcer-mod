package com.stationannouncer.client.material;

import com.stationannouncer.material.PanelShapes;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.enums.StairShape;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Faces of the thin material panels (centred / edge). Kept apart from
 * {@link MaterialGeometry} and free of block classes so the offline check
 * (tools/material_test/PanelGeometryDump + tools/check_material_panels.py) can
 * run this exact code without a game.
 */
@Environment(EnvType.CLIENT)
public final class PanelGeometry {
    private static final ShapeModel.Tex MAT = ShapeModel.Tex.MATERIAL;

    private PanelGeometry() {
    }

    /** The centred panel's faces for a set of joined sides. */
    public static List<ShapeModel.Face> centred(Set<Direction> joined) {
        List<ShapeModel.Face> out = new ArrayList<>();
        Direction side = Direction.NORTH;
        for (int i = 0; i < 4; i++, side = side.rotateYClockwise()) {
            if (!joined.contains(side)) {
                continue;
            }
            for (ShapeModel.Face face : part(7, 0, 0, 9, 16, 7, EnumSet.of(Direction.SOUTH))) {
                out.add(Geo.rotate(face, 0, i * 90));
            }
        }
        out.addAll(part(7, 0, 7, 9, 16, 9, joined));
        return out;
    }

    /**
     * The edge panel in the north frame: {@link PanelShapes#boxes} (never overlapping)
     * as boxes without the faces where two of them touch.
     */
    public static List<ShapeModel.Face> edge(StairShape shape) {
        List<int[]> boxes = PanelShapes.boxes(shape);
        List<ShapeModel.Face> out = new ArrayList<>();
        for (int[] b : boxes) {
            Set<Direction> omit = EnumSet.noneOf(Direction.class);
            for (int[] c : boxes) {
                if (c == b) {
                    continue;
                }
                boolean overlapX = c[0] < b[2] && c[2] > b[0];
                boolean overlapZ = c[1] < b[3] && c[3] > b[1];
                if (overlapZ && c[2] == b[0]) {
                    omit.add(Direction.WEST);
                }
                if (overlapZ && c[0] == b[2]) {
                    omit.add(Direction.EAST);
                }
                if (overlapX && c[3] == b[1]) {
                    omit.add(Direction.NORTH);
                }
                if (overlapX && c[1] == b[3]) {
                    omit.add(Direction.SOUTH);
                }
            }
            out.addAll(part(b[0], 0, b[1], b[2], 16, b[3], omit));
        }
        return out;
    }

    /** A box's faces, culled at the block sides they touch, minus {@code omit}. */
    private static List<ShapeModel.Face> part(float x0, float y0, float z0, float x1, float y1, float z1,
                                              Set<Direction> omit) {
        List<ShapeModel.Face> out = new ArrayList<>(6);
        for (ShapeModel.Face face : Geo.cube(x0, y0, z0, x1, y1, z1, MAT)) {
            if (!omit.contains(face.face())) {
                out.add(face);
            }
        }
        return out;
    }
}
