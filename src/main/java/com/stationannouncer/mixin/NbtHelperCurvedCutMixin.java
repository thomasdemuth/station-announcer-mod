package com.stationannouncer.mixin;

import com.stationannouncer.LegacyStates;
import com.stationannouncer.mtr.CurvedCut;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Structures / falling blocks: old curved-edge cuts (and {@link LegacyStates}) converted like {@link StateCodecCurvedCutMixin}. */
@Mixin(NbtHelper.class)
public abstract class NbtHelperCurvedCutMixin {
    @ModifyVariable(method = "toBlockState", at = @At("HEAD"), argsOnly = true)
    private static NbtCompound station_announcer$legacyCurvedCut(NbtCompound nbt) {
        return LegacyStates.rewrite(CurvedCut.rewriteLegacy(nbt));
    }
}
