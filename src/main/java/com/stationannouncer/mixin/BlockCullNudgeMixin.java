package com.stationannouncer.mixin;

import com.stationannouncer.block.Nudge;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.BlockView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A neighbour must not hide its face against a nudged block: the block is no longer
 * where it covered that face (a raised slab left a hole in the floor under it).
 * Vanilla's test caches per pair of STATES, so the answer is given before it.
 * Sodium / Indium ask their own cache: {@link SodiumOcclusionNudgeMixin}.
 */
@Mixin(Block.class)
public abstract class BlockCullNudgeMixin {
    @Inject(method = "shouldDrawSide(Lnet/minecraft/block/BlockState;Lnet/minecraft/world/BlockView;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/util/math/Direction;Lnet/minecraft/util/math/BlockPos;)Z",
            at = @At("HEAD"), cancellable = true)
    private static void stationAnnouncer$drawBesideNudged(BlockState state, BlockView world, BlockPos pos, Direction side,
                                                          BlockPos otherPos, CallbackInfoReturnable<Boolean> cir) {
        Long2LongMap nudges = Nudge.CLIENT;
        if (nudges != null && nudges.get(otherPos.asLong()) != 0
                && Nudge.value(nudges, otherPos, world.getBlockState(otherPos)) != 0) {
            cir.setReturnValue(true);
        }
    }
}
