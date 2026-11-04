package com.stationannouncer.client.cctv;

import com.mojang.blaze3d.systems.RenderSystem;
import com.stationannouncer.StationAnnouncer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.CoreShaderRegistrationCallback;
import net.minecraft.client.gl.GlUniform;
import net.minecraft.client.gl.ShaderProgram;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.BufferRenderer;
import net.minecraft.client.render.VertexFormat;
import net.minecraft.client.render.VertexFormats;
import net.minecraft.util.Util;
import org.joml.Matrix4f;

/**
 * Draws one camera tile of a monitor's glass through the {@code cctv_crt}
 * core shader (black & white, scanlines, grain, vignette, or static when
 * there is no signal). The draw is immediate — the caller must not be
 * holding a batched vertex consumer across it.
 *
 * <p>Tile corners are given in the caller's frame: (x0, y0) is the
 * picture's TOP-LEFT as the viewer sees it, (x1, y1) its bottom-right, both
 * on one plane. {@code gx/gy} give the tile's place on the whole glass
 * (0..1) so tube effects span the screen, not each tile.</p>
 */
@Environment(EnvType.CLIENT)
public final class CctvPicture {
    private static ShaderProgram program;
    private static final BufferBuilder BUFFER = new BufferBuilder(256);

    private CctvPicture() {
    }

    public static void registerShader() {
        CoreShaderRegistrationCallback.EVENT.register(context -> context.register(StationAnnouncer.id("cctv_crt"),
                VertexFormats.POSITION_TEXTURE_COLOR, loaded -> program = loaded));
    }

    public static boolean ready() {
        return program != null;
    }

    /**
     * @param texture GL texture of the feed, or -1 for static
     * @param u0..v1  part of the feed to show (v measured from the bottom, GL style)
     * @param bw      black and white
     * @param tube    0 = flat panel .. 1 = full CRT effects
     * @param dim     brightness multiplier
     */
    public static void draw(Matrix4f m, float x0, float y0, float x1, float y1, float z,
                            float u0, float v0, float u1, float v1,
                            float gx0, float gy0, float gx1, float gy1,
                            int texture, boolean bw, float tube, float dim) {
        if (program == null) {
            return;
        }
        boolean signal = texture >= 0;
        RenderSystem.setShader(() -> program);
        RenderSystem.setShaderTexture(0, signal ? texture : 0);
        RenderSystem.setShaderColor(dim, dim, dim, 1);
        GlUniform params = program.getUniform("CctvParams");
        if (params != null) {
            params.set(bw ? 1f : 0f, tube, (Util.getMeasuringTimeMs() % 600_000L) / 1000f, signal ? 1f : 0f);
        }
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        BUFFER.begin(VertexFormat.DrawMode.QUADS, VertexFormats.POSITION_TEXTURE_COLOR);
        BUFFER.vertex(m, x0, y0, z).texture(u0, v1).color(gx0, gy0, 0, 1).next();
        BUFFER.vertex(m, x0, y1, z).texture(u0, v0).color(gx0, gy1, 0, 1).next();
        BUFFER.vertex(m, x1, y1, z).texture(u1, v0).color(gx1, gy1, 0, 1).next();
        BUFFER.vertex(m, x1, y0, z).texture(u1, v1).color(gx1, gy0, 0, 1).next();
        BufferRenderer.drawWithGlobalProgram(BUFFER.end());
        RenderSystem.enableCull();
        RenderSystem.setShaderColor(1, 1, 1, 1);
    }
}
