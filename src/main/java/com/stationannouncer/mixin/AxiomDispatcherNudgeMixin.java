package com.stationannouncer.mixin;

import com.moulberry.axiom.render.regions.ChunkedBooleanRegion;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.stationannouncer.block.AxiomNudges;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Axiom 4 (optional), singleplayer: it writes its block buffers into the integrated server's world here. */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.world_modification.Dispatcher", remap = false)
public abstract class AxiomDispatcherNudgeMixin {
    @Inject(method = "applyBlockBufferSingleplayer(Lcom/moulberry/axiom/world_modification/BlockBuffer;Lnet/minecraft/class_3218;Lcom/moulberry/axiom/render/regions/ChunkedBooleanRegion;)V",
            at = @At("RETURN"), remap = false, require = 0)
    private static void stationAnnouncer$applied(BlockBuffer buffer, ServerWorld world, ChunkedBooleanRegion region, CallbackInfo ci) {
        AxiomNudges.applied(buffer, world);
    }
}
