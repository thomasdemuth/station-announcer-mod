package com.stationannouncer.mixin;

import com.stationannouncer.client.render.AxiomCopy;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Axiom (optional): a copy it just took gets the offsets of the nudged blocks in it ({@link AxiomCopy}). */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.clipboard.SelectionBuffer$CopyResult", remap = false)
public abstract class AxiomCopyNudgeMixin {
    @Inject(method = "<init>", at = @At("RETURN"), remap = false, require = 0)
    private void stationAnnouncer$carryNudges(CallbackInfo ci) {
        AxiomCopy.copied(this);
    }
}
