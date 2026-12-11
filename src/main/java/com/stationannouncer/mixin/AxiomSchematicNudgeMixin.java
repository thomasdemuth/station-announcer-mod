package com.stationannouncer.mixin;

import com.moulberry.axiom.world_modification.CompressedBlockEntity;
import com.stationannouncer.block.AxiomNudges;
import net.minecraft.nbt.NbtList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Axiom (optional): its schematic export writes every per-block data entry as a block entity and
 * looks up the block entity type without checking for none. The entries made up to carry an offset
 * on a block without a block entity ({@link AxiomNudges}) are left out of the export.
 */
@Pseudo
@Mixin(targets = "com.moulberry.axiom.editor.windows.save_world.SaveSchematicAction", remap = false)
public abstract class AxiomSchematicNudgeMixin {
    @Inject(method = "lambda$runLegacy$2(Lnet/minecraft/class_2499;Ljava/lang/Long;Lcom/moulberry/axiom/world_modification/CompressedBlockEntity;)V",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void stationAnnouncer$skipLegacy(NbtList list, Long position, CompressedBlockEntity data, CallbackInfo ci) {
        if (data != null && AxiomNudges.madeUp(data)) {
            ci.cancel();
        }
    }

    @Inject(method = "lambda$runSpongeV2$0(Lnet/minecraft/class_2499;Ljava/lang/Long;Lcom/moulberry/axiom/world_modification/CompressedBlockEntity;)V",
            at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void stationAnnouncer$skipSponge(NbtList list, Long position, CompressedBlockEntity data, CallbackInfo ci) {
        if (data != null && AxiomNudges.madeUp(data)) {
            ci.cancel();
        }
    }
}
