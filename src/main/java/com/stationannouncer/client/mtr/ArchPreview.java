package com.stationannouncer.client.mtr;

import com.stationannouncer.mtr.ArchBuilder;
import com.stationannouncer.mtr.ArchSpec;
import com.stationannouncer.mtr.EarthworksBuilder;
import com.stationannouncer.mtr.SweepGeometry;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.Heightmap;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The client's picture of an arch before it is built: the pick (the exact
 * track points and track span the server will build with), the settings
 * being edited, and the planned blocks — computed with the SAME
 * {@link ArchBuilder} against the client's world, so the ghost is what Build places.
 */
@Environment(EnvType.CLIENT)
public final class ArchPreview {
    public record Cell(BlockPos pos, BlockState state) {
    }

    private static SweepGeometry.Polyline track;
    private static double trackMin, trackMax;
    private static ArchSpec spec;
    private static List<Cell> ghost = List.of();
    private static ArchBuilder.Result result;
    private static String key = "";
    private static int version;
    private static int pickId;

    private ArchPreview() {
    }

    public static SweepGeometry.Polyline track() {
        return track;
    }

    public static double trackMin() {
        return trackMin;
    }

    public static double trackMax() {
        return trackMax;
    }

    public static void setPick(SweepGeometry.Polyline line, double min, double max) {
        track = line;
        trackMin = min;
        trackMax = max;
        pickId++;
        key = "";
    }

    public static void clear() {
        track = null;
        ghost = List.of();
        result = null;
        pickId++;
        key = "";
        version++;
    }

    public static ArchSpec spec() {
        return spec;
    }

    public static void setSpec(ArchSpec s) {
        spec = s;
    }

    public static List<Cell> ghost() {
        return ghost;
    }

    public static int version() {
        return version;
    }

    public static ArchBuilder.Result result() {
        return result;
    }

    /** Lines describing the planned arch (empty while nothing is picked). */
    public static List<String> summary() {
        List<String> out = new ArrayList<>();
        if (track == null || result == null) {
            return out;
        }
        describe(result, out);
        return out;
    }

    static void describe(ArchBuilder.Result r, List<String> out) {
        if (r.tooBig()) {
            out.add("Too big — over " + ArchBuilder.MAX_CHANGES + " blocks");
        }
        if (r.span() > 0) {
            out.add(String.format(Locale.ROOT, "Span %.0f · %d panels · %d blocks", r.span(), r.panels(), r.changes().size()));
            out.add(String.format(Locale.ROOT, "Crown %+d over the rail · feet %+d / %+d",
                    r.crown() - r.railMid(), r.footA() - r.railMid(), r.footB() - r.railMid()));
        }
        if (r.kept() > 0) {
            out.add("Keeps " + r.kept() + " existing blocks (terrain, builds)");
        }
        for (ArchSpec.Slot s : r.badMaterials()) {
            out.add("⚠ " + s.label + ": unknown block");
        }
        for (String w : r.warnings()) {
            out.add("⚠ " + w);
        }
    }

    /** Recomputes the plan when the pick or settings changed. Render thread. */
    public static void update() {
        if (track == null || spec == null) {
            return;
        }
        String k = pickId + "|" + spec.toNbt();
        if (k.equals(key)) {
            return;
        }
        key = k;
        version++;
        ghost = List.of();
        result = null;
        ClientWorld world = MinecraftClient.getInstance().world;
        if (world == null) {
            return;
        }
        ArchBuilder.Result r;
        try {
            r = ArchBuilder.plan(new WorldView(world), track, trackMin, trackMax, spec.copy());
        } catch (RuntimeException e) {
            return;
        }
        List<Cell> cells = new ArrayList<>(r.changes().size());
        for (Map.Entry<BlockPos, BlockState> e : r.changes().entrySet()) {
            cells.add(new Cell(e.getKey(), e.getValue()));
        }
        ghost = Collections.unmodifiableList(cells);
        result = r;
    }

    /** The client's world as the builder's view (unloaded chunks read as air). */
    record WorldView(ClientWorld world) implements EarthworksBuilder.View {
        @Override
        public BlockState get(BlockPos pos) {
            return world.getBlockState(pos);
        }

        @Override
        public int bottomY() {
            return world.getBottomY();
        }

        @Override
        public int topY() {
            return world.getTopY();
        }

        @Override
        public int surface(int x, int z) {
            return world.getTopY(Heightmap.Type.MOTION_BLOCKING_NO_LEAVES, x, z) - 1;
        }
    }
}
