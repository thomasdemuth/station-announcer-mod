package com.stationannouncer.client.cctv.mixin;

import com.stationannouncer.client.cctv.CctvFeeds;
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.GameRenderer;
import com.llamalad7.mixinextras.injector.WrapWithCondition;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * CCTV live feeds: one camera view is rendered at the start of a frame,
 * before the player's own world pass. While it renders, the field of view is
 * the camera's zoom, the projection has the feed's aspect ratio (the window
 * size is never touched: Axiom's editor overrides the window getters), and
 * the "what is the player looking at" pick is skipped at its call site, so
 * other mods' hooks inside that method never run half-way.
 */
@Mixin(GameRenderer.class)
public abstract class CctvGameRendererMixin {
    @Inject(method = "render(FJZ)V", at = @At("HEAD"))
    private void stationannouncer$cctvBeforeFrame(float tickDelta, long startTime, boolean tick, CallbackInfo ci) {
        CctvFeeds.beforeFrame(tickDelta);
    }

    @Inject(method = "getFov", at = @At("HEAD"), cancellable = true)
    private void stationannouncer$cctvFov(Camera camera, float tickDelta, boolean changingFov,
                                          CallbackInfoReturnable<Double> cir) {
        if (CctvFeeds.isRendering()) {
            cir.setReturnValue(CctvFeeds.renderingFov());
        }
    }

    @Inject(method = "getBasicProjectionMatrix", at = @At("HEAD"), cancellable = true)
    private void stationannouncer$cctvProjection(double fov, CallbackInfoReturnable<Matrix4f> cir) {
        if (CctvFeeds.isRendering()) {
            cir.setReturnValue(new Matrix4f().setPerspective((float) Math.toRadians(fov),
                    (float) CctvFeeds.WIDTH / CctvFeeds.HEIGHT, 0.05f, ((GameRenderer) (Object) this).getFarPlaneDistance()));
        }
    }

    @WrapWithCondition(method = "renderWorld", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/render/GameRenderer;updateTargetedEntity(F)V"))
    private boolean stationannouncer$cctvKeepTarget(GameRenderer self, float tickDelta) {
        return !CctvFeeds.isRendering();
    }
}
