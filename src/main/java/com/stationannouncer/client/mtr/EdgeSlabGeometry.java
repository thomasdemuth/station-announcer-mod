package com.stationannouncer.client.mtr;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.material.ClientMaterialPalette;
import com.stationannouncer.client.material.Geo;
import com.stationannouncer.client.material.ShapeModel;
import com.stationannouncer.mtr.PlatformEdgeMaterialSlabBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.BlockHalf;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Direction;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Geometry of {@link PlatformEdgeMaterialSlabBlock}: a half-height body in the
 * material, and the platform edge's tactile strip (10 px wide, 0.5 px proud)
 * along the track side. North frame, rotated by the track side.
 */
public final class EdgeSlabGeometry implements ShapeModel.Geometry {
    public static final Map<String, Identifier> TEXTURES =
            Map.of("strip", StationAnnouncer.id("block/platform_edge_strip"));
    private static final ShapeModel.Tex STRIP = new ShapeModel.Tex.Fixed("strip");
    private static final float WIDTH = 10f;
    private static final float RISE = 0.5f;

    @Override
    public @Nullable BlockState material(BlockState state) {
        return ClientMaterialPalette.curvedState(state.get(PlatformEdgeMaterialSlabBlock.MATERIAL));
    }

    @Override
    public List<ShapeModel.Face> faces(BlockState state) {
        boolean top = state.get(PlatformEdgeMaterialSlabBlock.HALF) == BlockHalf.TOP;
        float y0 = top ? 8 : 0, y1 = top ? 16 : 8;
        List<ShapeModel.Face> faces = new ArrayList<>(Geo.cube(0, y0, 0, 16, y1, 16, ShapeModel.Tex.MATERIAL));
        float s = y1 + RISE;
        // strip top: u along the block, v across the strip (texture rows 0..10)
        faces.add(Geo.quad(new float[]{0, s, 0, 0, s, WIDTH, 16, s, WIDTH, 16, s, 0}, 0, 1, 0, Direction.UP, null,
                STRIP, new float[]{0, 0, 0, WIDTH, 16, WIDTH, 16, 0}));
        // its 0.5 px edges: the thin row under the tactile field (v 10..10.5)
        float[] lip = {0, WIDTH, 16, WIDTH, 16, WIDTH + RISE, 0, WIDTH + RISE};
        faces.add(Geo.quad(new float[]{0, s, 0, 16, s, 0, 16, y1, 0, 0, y1, 0}, 0, 0, -1, Direction.NORTH, null, STRIP, lip));
        faces.add(Geo.quad(new float[]{0, s, WIDTH, 16, s, WIDTH, 16, y1, WIDTH, 0, y1, WIDTH}, 0, 0, 1, Direction.SOUTH, null, STRIP, lip));
        float[] end = {0, WIDTH, WIDTH, WIDTH, WIDTH, WIDTH + RISE, 0, WIDTH + RISE};
        faces.add(Geo.quad(new float[]{0, s, 0, 0, s, WIDTH, 0, y1, WIDTH, 0, y1, 0}, -1, 0, 0, Direction.WEST, null, STRIP, end));
        faces.add(Geo.quad(new float[]{16, s, 0, 16, s, WIDTH, 16, y1, WIDTH, 16, y1, 0}, 1, 0, 0, Direction.EAST, null, STRIP, end));
        int y = Geo.yFor(state.get(PlatformEdgeMaterialSlabBlock.TRACK_SIDE));
        List<ShapeModel.Face> out = new ArrayList<>(faces.size());
        for (ShapeModel.Face face : faces) {
            out.add(Geo.rotate(face, 0, y));
        }
        return out;
    }
}
