package com.stationannouncer.client.render;

import com.stationannouncer.StationAnnouncer;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.render.BufferBuilder;
import net.minecraft.client.render.RenderLayer;
import net.minecraft.client.render.TexturedRenderLayers;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.texture.SpriteAtlasTexture;
import net.minecraft.util.Identifier;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The vertex buffers every world overlay of this mod draws into (ghosts,
 * range rings, link beams, markers, labels), instead of
 * {@code WorldRenderContext.consumers()} / the client's entity buffers.
 *
 * <p>Why: Iris (installed in Thomas's packs) swaps those shared buffers for
 * its own batching buffer even with shaders OFF, and draws the batch later in
 * the frame. The overlay's vertices are already in camera space when we write
 * them, so drawing them later, under different matrices, put them in the
 * wrong place, and the error changed with every camera move: previews "slid"
 * over the world. These buffers are ours alone and are drawn at the end of the
 * same render phase, with the matrices the vertices were made for.
 *
 * <p>Use {@link #get()} in a {@code AFTER_ENTITIES} / {@code AFTER_TRANSLUCENT}
 * listener; everything still in it is drawn by a listener registered in a
 * later phase of the same event. A renderer may also call {@link #flush()}
 * itself.
 */
@Environment(EnvType.CLIENT)
public final class OverlayBuffers {
    private static final Identifier FLUSH_PHASE = StationAnnouncer.id("overlay_flush");
    private static final VertexConsumerProvider.Immediate IMMEDIATE;

    static {
        // Layers we draw a lot get a buffer of their own, so switching between
        // them (quads, then text) never flushes or invalidates another layer.
        Map<RenderLayer, BufferBuilder> layers = new LinkedHashMap<>();
        for (RenderLayer layer : new RenderLayer[]{
                RenderLayer.getDebugQuads(),
                RenderLayer.getLines(),
                RenderLayer.getEntityTranslucent(SpriteAtlasTexture.BLOCK_ATLAS_TEXTURE),
                TexturedRenderLayers.getEntitySolid(),
                TexturedRenderLayers.getEntityCutout(),
                TexturedRenderLayers.getEntityTranslucentCull(),
                RenderLayer.getTranslucentMovingBlock()}) {
            layers.put(layer, new BufferBuilder(layer.getExpectedBufferSize()));
        }
        IMMEDIATE = VertexConsumerProvider.immediate(layers, new BufferBuilder(1 << 16));
    }

    private OverlayBuffers() {
    }

    /** The overlay buffers. Draws happen at the end of the current render phase. */
    public static VertexConsumerProvider.Immediate get() {
        return IMMEDIATE;
    }

    /** Draws everything written so far, now. */
    public static void flush() {
        IMMEDIATE.draw();
    }

    /** Draws the overlay buffers after every other listener of the two phases our overlays use. Client init. */
    public static void register() {
        WorldRenderEvents.AFTER_ENTITIES.addPhaseOrdering(net.fabricmc.fabric.api.event.Event.DEFAULT_PHASE, FLUSH_PHASE);
        WorldRenderEvents.AFTER_ENTITIES.register(FLUSH_PHASE, context -> flush());
        WorldRenderEvents.AFTER_TRANSLUCENT.addPhaseOrdering(net.fabricmc.fabric.api.event.Event.DEFAULT_PHASE, FLUSH_PHASE);
        WorldRenderEvents.AFTER_TRANSLUCENT.register(FLUSH_PHASE, context -> flush());
    }
}
