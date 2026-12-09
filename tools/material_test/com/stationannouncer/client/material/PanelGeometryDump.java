package com.stationannouncer.client.material;

import net.minecraft.block.enums.StairShape;
import net.minecraft.util.math.Direction;

import java.io.PrintWriter;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Dumps the REAL faces of the thin material panels (PanelGeometry.centred / edge
 * + Geo.rotate) as JSON for tools/check_material_panels.py, which checks
 * them and renders the previews. Usage: PanelGeometryDump <out.json>
 * (classpath = javac output + the loom classpath; same package for package access).
 */
public final class PanelGeometryDump {
    public static void main(String[] args) throws Exception {
        // No Bootstrap: these helpers only touch Direction / StairShape / block property constants.
        StringBuilder sb = new StringBuilder("{\n\"centre\": {");
        Direction[] sides = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
        for (int mask = 0; mask < 16; mask++) {
            Set<Direction> joined = EnumSet.noneOf(Direction.class);
            StringBuilder key = new StringBuilder();
            for (int i = 0; i < 4; i++) {
                if ((mask & (1 << i)) != 0) {
                    joined.add(sides[i]);
                    key.append("nesw".charAt(i));
                }
            }
            sb.append(mask == 0 ? "\n" : ",\n").append('"').append(key).append("\": ");
            faces(sb, PanelGeometry.centred(joined));
        }
        sb.append("\n},\n\"edge\": {");
        boolean first = true;
        for (Direction facing : sides) {
            for (StairShape shape : StairShape.values()) {
                sb.append(first ? "\n" : ",\n").append('"').append(facing.asString()).append('/').append(shape.asString()).append("\": ");
                first = false;
                List<ShapeModel.Face> turned = new java.util.ArrayList<>();
                for (ShapeModel.Face face : PanelGeometry.edge(shape)) {
                    turned.add(Geo.rotate(face, 0, Geo.yFor(facing)));
                }
                faces(sb, turned);
            }
        }
        sb.append("\n}\n}\n");
        try (PrintWriter out = new PrintWriter(args[0])) {
            out.print(sb);
        }
        System.exit(0);
    }

    private static void faces(StringBuilder sb, List<ShapeModel.Face> faces) {
        sb.append('[');
        for (int i = 0; i < faces.size(); i++) {
            ShapeModel.Face f = faces.get(i);
            sb.append(i == 0 ? "" : ",").append("{\"v\":[");
            for (int k = 0; k < 12; k++) {
                sb.append(k == 0 ? "" : ",").append(String.format(Locale.ROOT, "%.3f", f.v()[k]));
            }
            sb.append("],\"n\":[").append(String.format(Locale.ROOT, "%.0f,%.0f,%.0f", f.nx(), f.ny(), f.nz()))
                    .append("],\"face\":\"").append(f.face().asString()).append("\",\"cull\":")
                    .append(f.cull() == null ? "null" : "\"" + f.cull().asString() + "\"").append('}');
        }
        sb.append(']');
    }
}
