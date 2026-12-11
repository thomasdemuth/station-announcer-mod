package com.stationannouncer.mixin;

import com.stationannouncer.client.axiom.AxiomMenu;
import net.minecraft.client.gui.DrawContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Axiom (optional): the icon of the picked tool in its hotbar slot, for our two entries ({@link AxiomMenu}). */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.hooks.ScreenRenderHook", remap = false)
public abstract class AxiomHotbarIconMixin {
    @Inject(method = "renderHotbar(Lnet/minecraft/class_332;IIF)V", at = @At("TAIL"), remap = false, require = 0)
    private static void stationAnnouncer$icon(DrawContext context, int width, int height, float delta, CallbackInfo ci) {
        AxiomMenu.drawHotbar(context, width, height);
    }
}
