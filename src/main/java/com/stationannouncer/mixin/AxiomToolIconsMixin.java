package com.stationannouncer.mixin;

import com.stationannouncer.client.axiom.AxiomMenu;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Axiom (optional): its tool switcher draws icons from a fixed sprite sheet; ours are drawn over it ({@link AxiomMenu}). */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.screen.SwitchBuilderToolScreen", remap = false)
public abstract class AxiomToolIconsMixin {
    /** {@code Screen.render} under the name the installed game gives it (Axiom only exists there). */
    @Inject(method = "method_25394(Lnet/minecraft/class_332;IIF)V", at = @At("TAIL"), remap = false, require = 0)
    private void stationAnnouncer$icons(DrawContext context, int mouseX, int mouseY, float delta, CallbackInfo ci) {
        Screen screen = (Screen) (Object) this;
        AxiomMenu.drawSwitcher(context, screen.width, screen.height);
    }
}
