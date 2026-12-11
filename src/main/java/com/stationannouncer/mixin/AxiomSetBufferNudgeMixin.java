package com.stationannouncer.mixin;

import com.moulberry.axiom.render.regions.ChunkedBooleanRegion;
import com.moulberry.axiom.world_modification.BlockBuffer;
import com.stationannouncer.block.AxiomNudges;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Axiom (optional): after the server wrote one of Axiom's block buffers into the world, the offsets
 * that came with its blocks are applied ({@link AxiomNudges#applied}). The method has a different
 * argument list in Axiom 4 and 5; each handler names one of them and neither is required.
 */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.packets.AxiomServerboundSetBuffer", remap = false)
public abstract class AxiomSetBufferNudgeMixin {
    /** Axiom 5. */
    @Inject(method = "applyBlockBufferServer(Lcom/moulberry/axiom/world_modification/BlockBuffer;Lnet/minecraft/class_3218;Lcom/moulberry/axiom/render/regions/ChunkedBooleanRegion;Lnet/minecraft/class_3222;)V",
            at = @At("RETURN"), remap = false, require = 0)
    private static void stationAnnouncer$applied5(BlockBuffer buffer, ServerWorld world, ChunkedBooleanRegion region,
                                                  ServerPlayerEntity player, CallbackInfo ci) {
        AxiomNudges.applied(buffer, world);
    }

    /** Axiom 4, multiplayer. */
    @Inject(method = "applyBlockBufferServer(Lcom/moulberry/axiom/world_modification/BlockBuffer;Lnet/minecraft/class_3218;)V",
            at = @At("RETURN"), remap = false, require = 0)
    private static void stationAnnouncer$applied4(BlockBuffer buffer, ServerWorld world, CallbackInfo ci) {
        AxiomNudges.applied(buffer, world);
    }
}
