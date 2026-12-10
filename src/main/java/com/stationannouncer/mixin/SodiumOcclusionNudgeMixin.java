package com.stationannouncer.mixin;

import com.stationannouncer.block.Nudge;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@link BlockCullNudgeMixin} for Sodium 0.5 (and Indium, which asks the same cache):
 * {@code shouldDrawSide(BlockState self, BlockView view, BlockPos pos, Direction facing)}.
 * Optional: skipped when Sodium is absent or the method is not there.
 */
@Pseudo
@Mixin(targets = "me.jellysquid.mods.sodium.client.render.chunk.compile.pipeline.BlockOcclusionCache", remap = false)
public abstract class SodiumOcclusionNudgeMixin {
    @Inject(method = "shouldDrawSide", at = @At("HEAD"), cancellable = true, remap = false, require = 0)
    private void stationAnnouncer$drawBesideNudged(BlockState selfState, BlockView view, BlockPos pos, Direction facing,
                                                   CallbackInfoReturnable<Boolean> cir) {
        Long2LongMap nudges = Nudge.CLIENT;
        if (nudges == null) {
            return;
        }
        long other = BlockPos.offset(pos.asLong(), facing);
        if (nudges.get(other) != 0 && Nudge.value(nudges, BlockPos.fromLong(other), view.getBlockState(BlockPos.fromLong(other))) != 0) {
            cir.setReturnValue(true);
        }
    }
}
