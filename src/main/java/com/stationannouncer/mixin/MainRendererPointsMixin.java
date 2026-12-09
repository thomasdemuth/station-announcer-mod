package com.stationannouncer.mixin;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.mtr.points.RenderPoints;
import org.mtr.mapping.holder.Vector3d;
import org.mtr.mapping.mapper.GraphicsHolder;
import org.mtr.mod.render.MainRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>What:</b> runs the turnout renderer inside MTR's frame: which turnouts
 * are in view is worked out just BEFORE {@code RenderRails.render()} (so
 * {@code RenderRailsPointsMixin} can leave their rail segments out), and they
 * are queued for drawing just AFTER it. Same two lines MTR PR 1526 adds to
 * {@code MainRenderer.render}. <b>Thread:</b> render thread.
 */
@Mixin(value = MainRenderer.class, remap = false)
public class MainRendererPointsMixin {
    private static final String RENDER = "render(Lorg/mtr/mapping/mapper/GraphicsHolder;Lorg/mtr/mapping/holder/Vector3d;)V";
    private static final String RAILS = "Lorg/mtr/mod/render/RenderRails;render()V";

    @Unique
    private static boolean stationAnnouncer$pointsFailed;

    @Inject(method = RENDER, at = @At(value = "INVOKE", target = RAILS))
    private static void stationAnnouncer$preparePoints(GraphicsHolder graphicsHolder, Vector3d offset, CallbackInfo ci) {
        if (stationAnnouncer$pointsFailed) {
            return;
        }
        try {
            RenderPoints.prepare();
        } catch (Throwable t) {
            stationAnnouncer$pointsFailed = true;
            StationAnnouncer.LOGGER.warn("[points] turnout rendering switched off after an error", t);
        }
    }

    @Inject(method = RENDER, at = @At(value = "INVOKE", target = RAILS, shift = At.Shift.AFTER))
    private static void stationAnnouncer$renderPoints(GraphicsHolder graphicsHolder, Vector3d offset, CallbackInfo ci) {
        if (stationAnnouncer$pointsFailed) {
            return;
        }
        try {
            RenderPoints.render();
        } catch (Throwable t) {
            stationAnnouncer$pointsFailed = true;
            StationAnnouncer.LOGGER.warn("[points] turnout rendering switched off after an error", t);
        }
    }
}
