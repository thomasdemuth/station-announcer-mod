package com.stationannouncer.client.cctv.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.stationannouncer.client.cctv.CctvFeeds;
import net.minecraft.client.gl.Framebuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps the GL viewport on the feed's own size whenever the feed framebuffer is bound.
 *
 * <p>Halfway through a world render vanilla clears the window-sized entity outline
 * framebuffer (which sets the viewport to the WINDOW's size) and then rebinds the main
 * framebuffer with {@code beginWrite(false)}, which leaves the viewport alone. In the
 * player's pass both are the same size, so nothing shows; in a feed pass every entity,
 * MTR rail and train and block entity after that point was drawn ~5x too big into the
 * feed's corner.</p>
 */
@Mixin(Framebuffer.class)
public abstract class CctvFramebufferMixin {
    @Inject(method = "beginWrite", at = @At("TAIL"))
    private void stationannouncer$feedViewport(boolean setViewport, CallbackInfo ci) {
        Framebuffer self = (Framebuffer) (Object) this;
        if (self == CctvFeeds.activeFramebuffer()) {
            RenderSystem.viewport(0, 0, self.viewportWidth, self.viewportHeight);
        }
    }
}
