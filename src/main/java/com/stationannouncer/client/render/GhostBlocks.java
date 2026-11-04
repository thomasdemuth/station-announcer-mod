package com.stationannouncer.client.render;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.render.LightmapTextureManager;
import net.minecraft.client.render.OverlayTexture;
import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.render.WorldRenderer;
import net.minecraft.client.render.model.BakedQuad;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.math.BlockPos;
import org.joml.Vector3f;

/**
 * Draws block models as a see-through "ghost" that still reads as part of the
 * world: each face is shaded the way the chunk renderer shades real blocks
 * (top bright, sides darker, bottom darkest) and lit by the world's light at
 * that face, with a floor so a ghost stays visible at night.
 *
 * <p>The first ghosts were full-bright with every face the same colour. With
 * nothing to tell their faces or distance apart they read as a flat sticker
 * on the screen, so anything floating above the ground seemed to slide over
 * the terrain whenever the camera moved.
 */
@Environment(EnvType.CLIENT)
public final class GhostBlocks {
    /** Minimum block light (0..15) a ghost face is drawn with. */
    private static final int MIN_BLOCK_LIGHT = 10;

    private GhostBlocks() {
    }

    /** Light for one face of a ghost block: the world's light in front of it, never darker than {@link #MIN_BLOCK_LIGHT}. */
    public static int light(ClientWorld world, BlockPos pos, BakedQuad quad) {
        BlockPos at = quad.getFace() == null ? pos : pos.offset(quad.getFace());
        int packed = WorldRenderer.getLightmapCoordinates(world, at);
        int block = Math.max(LightmapTextureManager.getBlockLightCoordinates(packed), MIN_BLOCK_LIGHT);
        return LightmapTextureManager.pack(block, LightmapTextureManager.getSkyLightCoordinates(packed));
    }

    /**
     * Emits one baked quad of {@code state} at {@code pos} (the matrix entry
     * already translated to the block), shaded and lit like a real block.
     */
    public static void quad(ClientWorld world, VertexConsumer out, MatrixStack.Entry entry, BlockState state,
                            BlockPos pos, BakedQuad quad, float tr, float tg, float tb) {
        float r = tr, g = tg, b = tb;
        if (quad.hasColor()) {
            int c = MinecraftClient.getInstance().getBlockColors().getColor(state, world, pos, quad.getColorIndex());
            r *= (c >> 16 & 255) / 255f;
            g *= (c >> 8 & 255) / 255f;
            b *= (c & 255) / 255f;
        }
        float shade = world.getBrightness(quad.getFace(), quad.hasShade());
        out.quad(entry, quad, r * shade, g * shade, b * shade, light(world, pos, quad), OverlayTexture.DEFAULT_UV);
    }

    /**
     * Wraps the entity-translucent buffer: alpha scaled down, and every normal
     * replaced by "up" in view space, so the entity shader's own two-light
     * shading stays at full strength and does not stack on top of {@link #quad}'s
     * block shading.
     */
    public static VertexConsumer faded(VertexConsumer delegate, float alpha, MatrixStack cameraMatrices) {
        Vector3f up = cameraMatrices.peek().getNormalMatrix().transform(new Vector3f(0, 1, 0));
        return new Faded(delegate, alpha, up.x(), up.y(), up.z());
    }

    private record Faded(VertexConsumer delegate, float alpha, float nx, float ny, float nz) implements VertexConsumer {
        @Override
        public VertexConsumer vertex(double x, double y, double z) {
            delegate.vertex(x, y, z);
            return this;
        }

        @Override
        public VertexConsumer color(int red, int green, int blue, int a) {
            delegate.color(red, green, blue, (int) (a * alpha));
            return this;
        }

        @Override
        public VertexConsumer texture(float u, float v) {
            delegate.texture(u, v);
            return this;
        }

        @Override
        public VertexConsumer overlay(int u, int v) {
            delegate.overlay(u, v);
            return this;
        }

        @Override
        public VertexConsumer light(int u, int v) {
            delegate.light(u, v);
            return this;
        }

        @Override
        public VertexConsumer normal(float x, float y, float z) {
            delegate.normal(nx, ny, nz);
            return this;
        }

        @Override
        public void next() {
            delegate.next();
        }

        @Override
        public void vertex(float x, float y, float z, float red, float green, float blue, float a, float u, float v,
                           int overlay, int light, float normalX, float normalY, float normalZ) {
            delegate.vertex(x, y, z, red, green, blue, a * alpha, u, v, overlay, light, nx, ny, nz);
        }

        @Override
        public void fixedColor(int red, int green, int blue, int a) {
            delegate.fixedColor(red, green, blue, (int) (a * alpha));
        }

        @Override
        public void unfixColor() {
            delegate.unfixColor();
        }
    }
}
