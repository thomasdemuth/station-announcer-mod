package com.stationannouncer.client.cctv;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.cctv.CctvCameraBlock;
import com.stationannouncer.cctv.CctvCameraBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderer;
import net.minecraft.client.texture.Sprite;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationAxis;
import net.minecraft.util.math.Vec3d;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

/**
 * The camera housing at its real heading and tilt (the block model is only
 * the mount). Housing centre is the block centre for every mount: ceiling and
 * wall heads hang 2 px under the pivot, pole heads sit 2 px above it.
 * The camera whose picture is being rendered is not drawn, so its own body
 * never fills the lens.
 */
@Environment(EnvType.CLIENT)
public class CctvCameraRenderer implements BlockEntityRenderer<CctvCameraBlockEntity> {
    private static final Identifier BODY = StationAnnouncer.id("block/cctv_cam_body");
    private static final Identifier DARK = StationAnnouncer.id("block/cctv_cam_dark");
    private static final Identifier LENS = StationAnnouncer.id("block/cctv_cam_lens");

    @Override
    public void render(CctvCameraBlockEntity camera, float tickDelta, MatrixStack ms, VertexConsumerProvider consumers,
                       int light, int overlay) {
        if (camera.getPos().equals(CctvFeeds.renderingCamera())) {
            return;
        }
        BlockState state = camera.getCachedState();
        if (!state.contains(CctvCameraBlock.MOUNT)) {
            return;
        }
        var atlas = MinecraftClient.getInstance().getSpriteAtlas(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE);
        Sprite body = atlas.apply(BODY);
        Sprite dark = atlas.apply(DARK);
        Sprite lens = atlas.apply(LENS);
        VertexConsumer vc = consumers.getBuffer(RenderLayer.getSolid());
        CctvFeeds.View view = CctvFeeds.view(camera);
        boolean pole = state.get(CctvCameraBlock.MOUNT) == CctvCameraBlock.Mount.POLE;
        Vec3d pivot = CctvCameraBlock.pivot(state);

        ms.push();
        ms.translate(pivot.x, pivot.y, pivot.z);
        ms.scale(1 / 16f, 1 / 16f, 1 / 16f);
        // Housing authored pointing -z; Minecraft yaw 0 looks +z.
        ms.multiply(RotationAxis.POSITIVE_Y.rotationDegrees(180 - view.yaw()));
        if (pole) {
            box(ms, vc, dark, -1, -1, -1, 1, 0.6f, 1, light);           // swivel on the pole stem
            box(ms, vc, dark, -0.6f, 0.6f, -0.6f, 0.6f, 1, 0.6f, light); // neck into the housing
        } else {
            box(ms, vc, dark, -1, -0.5f, -1, 1, 1.5f, 1, light);        // swivel under the stem / arm
            box(ms, vc, dark, -0.6f, -1, -0.6f, 0.6f, -0.5f, 0.6f, light);
        }
        ms.translate(0, pole ? 2 : -2, 0);
        ms.multiply(RotationAxis.POSITIVE_X.rotationDegrees(view.tilt()));
        box(ms, vc, body, -2, -1.5f, -3.5f, 2, 1.5f, 3.5f, light);       // housing
        box(ms, vc, body, -2.4f, 1.5f, -4.6f, 2.4f, 1.9f, 3.8f, light);  // sun shield
        box(ms, vc, dark, -1.7f, -1.3f, -3.8f, 1.7f, 1.3f, -3.5f, light); // front bezel
        box(ms, vc, lens, -1.1f, -1.1f, -4.1f, 1.1f, 1.1f, -3.8f, light); // lens
        box(ms, vc, dark, -1.8f, -1.3f, 3.5f, 1.8f, 1.3f, 3.9f, light);  // rear cap / cable gland
        ms.pop();
    }

    @Override
    public int getRenderDistance() {
        return 96;
    }

    // ------------------------------------------------------------- cuboid --

    /** Textured cuboid in pixel units, shaded per face by world-space normal (1 px = 2 texels of a 32 px sprite). */
    static void box(MatrixStack ms, VertexConsumer vc, Sprite sprite,
                    float x0, float y0, float z0, float x1, float y1, float z1, int light) {
        Matrix4f m = ms.peek().getPositionMatrix();
        Matrix3f n = ms.peek().getNormalMatrix();
        float cx = (x0 + x1) / 2, cy = (y0 + y1) / 2, cz = (z0 + z1) / 2;
        float hx = (x1 - x0) / 2, hy = (y1 - y0) / 2, hz = (z1 - z0) / 2;
        face(m, n, vc, sprite, light, cx, cy, cz, 1, 0, 0, 0, 0, -1, 0, 1, 0, hx, hz, hy);
        face(m, n, vc, sprite, light, cx, cy, cz, -1, 0, 0, 0, 0, 1, 0, 1, 0, hx, hz, hy);
        face(m, n, vc, sprite, light, cx, cy, cz, 0, 1, 0, 1, 0, 0, 0, 0, -1, hy, hx, hz);
        face(m, n, vc, sprite, light, cx, cy, cz, 0, -1, 0, 1, 0, 0, 0, 0, 1, hy, hx, hz);
        face(m, n, vc, sprite, light, cx, cy, cz, 0, 0, 1, 1, 0, 0, 0, 1, 0, hz, hx, hy);
        face(m, n, vc, sprite, light, cx, cy, cz, 0, 0, -1, -1, 0, 0, 0, 1, 0, hz, hx, hy);
    }

    private static void face(Matrix4f m, Matrix3f n, VertexConsumer vc, Sprite sprite, int light,
                             float cx, float cy, float cz,
                             float nx, float ny, float nz, float ux, float uy, float uz, float vx, float vy, float vz,
                             float hn, float hu, float hv) {
        Vector3f wn = n.transform(new Vector3f(nx, ny, nz)).normalize();
        float shade = 0.6f * wn.x * wn.x + 0.8f * wn.z * wn.z + wn.y * wn.y * (wn.y > 0 ? 1.0f : 0.5f);
        float c = MathHelper.clamp(shade, 0.35f, 1f);
        float fx = cx + nx * hn, fy = cy + ny * hn, fz = cz + nz * hn;
        float u1 = Math.min(1f, 2 * hu / 16f), v1 = Math.min(1f, 2 * hv / 16f);
        float su0 = sprite.getFrameU(0.02f), su1 = sprite.getFrameU(Math.max(0.04f, u1 - 0.02f));
        float sv0 = sprite.getFrameV(0.02f), sv1 = sprite.getFrameV(Math.max(0.04f, v1 - 0.02f));
        vertex(m, n, vc, fx - ux * hu - vx * hv, fy - uy * hu - vy * hv, fz - uz * hu - vz * hv, su0, sv1, c, light, nx, ny, nz);
        vertex(m, n, vc, fx + ux * hu - vx * hv, fy + uy * hu - vy * hv, fz + uz * hu - vz * hv, su1, sv1, c, light, nx, ny, nz);
        vertex(m, n, vc, fx + ux * hu + vx * hv, fy + uy * hu + vy * hv, fz + uz * hu + vz * hv, su1, sv0, c, light, nx, ny, nz);
        vertex(m, n, vc, fx - ux * hu + vx * hv, fy - uy * hu + vy * hv, fz - uz * hu + vz * hv, su0, sv0, c, light, nx, ny, nz);
    }

    private static void vertex(Matrix4f m, Matrix3f n, VertexConsumer vc, float x, float y, float z,
                               float u, float v, float c, int light, float nx, float ny, float nz) {
        vc.vertex(m, x, y, z).color(c, c, c, 1f).texture(u, v).light(light).normal(n, nx, ny, nz).next();
    }
}
