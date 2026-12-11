package com.stationannouncer.mixin;

import com.stationannouncer.client.axiom.AxiomMenu;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** Axiom (optional): its builder-tool list gets the Shape Wand and the Nudge Tool appended ({@link AxiomMenu}). */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.buildertools.BuilderToolManager", remap = false)
public abstract class AxiomToolsMixin {
    @Shadow(remap = false)
    @Final
    @Mutable
    private static List<Object> tools;

    @Inject(method = "<clinit>", at = @At("TAIL"), remap = false, require = 0)
    private static void stationAnnouncer$addTools(CallbackInfo ci) {
        tools = AxiomMenu.extend(tools);
    }
}
