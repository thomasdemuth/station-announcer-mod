package com.stationannouncer.material;

import net.minecraft.block.enums.StairShape;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.List;

/**
 * Footprints of the thin edge panel ({@link MaterialPanelEdgeBlock}), shared by its
 * collision shapes and its client geometry. Plain data: no block classes, so the
 * offline geometry check (tools/material_test) can load it without a game.
 */
public final class PanelShapes {
    /** Panel thickness, px. */
    public static final int THICK = 2;

    private PanelShapes() {
    }

    /**
     * The footprint boxes {x0, z0, x1, z1} (px) of a shape in the NORTH frame
     * (wall on z 0..2, left = west = low x). Boxes never overlap; the client
     * geometry ({@code PanelGeometry}) draws exactly these.
     */
    public static List<int[]> boxes(StairShape shape) {
        List<int[]> out = new ArrayList<>(3);
        switch (shape) {
            case STRAIGHT -> out.add(new int[]{0, 0, 16, THICK});
            case INNER_LEFT -> {
                out.add(new int[]{0, 0, THICK, THICK});
                out.add(new int[]{THICK, 0, 16, THICK});
                out.add(new int[]{0, THICK, THICK, 16});
            }
            case INNER_RIGHT -> {
                out.add(new int[]{16 - THICK, 0, 16, THICK});
                out.add(new int[]{0, 0, 16 - THICK, THICK});
                out.add(new int[]{16 - THICK, THICK, 16, 16});
            }
            case OUTER_LEFT -> out.add(new int[]{0, 0, THICK, THICK});
            case OUTER_RIGHT -> out.add(new int[]{16 - THICK, 0, 16, THICK});
        }
        return out;
    }

    /** A north-frame footprint box turned to {@code facing} (blockstate y rotation: north → east → south → west). */
    public static int[] turn(int[] box, Direction facing) {
        int x0 = box[0], z0 = box[1], x1 = box[2], z1 = box[3];
        int steps = switch (facing) {
            case EAST -> 1;
            case SOUTH -> 2;
            case WEST -> 3;
            default -> 0;
        };
        for (int i = 0; i < steps; i++) {
            int nx0 = 16 - z1, nx1 = 16 - z0, nz0 = x0, nz1 = x1;
            x0 = nx0;
            x1 = nx1;
            z0 = nz0;
            z1 = nz1;
        }
        return new int[]{x0, z0, x1, z1};
    }
}
