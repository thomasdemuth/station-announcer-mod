package com.stationannouncer.client.cctv.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.stationannouncer.client.cctv.CctvFeeds;
import net.minecraft.client.render.WorldRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Lets a CCTV feed show the local player. Vanilla's entity loop skips
 * {@code entity instanceof ClientPlayerEntity && camera.getFocusedEntity() != entity}
 * (the player is never drawn from a camera that is not theirs); in a feed pass that
 * test is answered "not the local player". Optional: if another mod changed the loop,
 * the injection is skipped and feeds simply don't show you.
 */
@Mixin(WorldRenderer.class)
public abstract class CctvWorldRendererMixin {
    @ModifyExpressionValue(method = "render", require = 0, at = @At(value = "CONSTANT",
            args = "classValue=net/minecraft/client/network/ClientPlayerEntity"))
    private boolean stationannouncer$cctvShowLocalPlayer(boolean isLocalPlayer) {
        return isLocalPlayer && !CctvFeeds.isRendering();
    }
}
