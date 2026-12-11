package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.stationannouncer.block.Turns;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.BlockState;
import net.minecraft.util.BlockMirror;
import net.minecraft.util.BlockRotation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Our blocks turn and flip with the game's own {@code rotate} / {@code mirror} (Axiom, structure
 * blocks, /place): what the block's method left undone is filled in from its properties
 * ({@link Turns}). Any other mod's block: one byte read.
 */
@Mixin(AbstractBlock.AbstractBlockState.class)
public abstract class AbstractBlockStateTurnMixin {
    @Shadow
    protected abstract BlockState asBlockState();

    /** 0 = not looked up yet, 1 = someone else's block, 2 = ours. */
    @Unique
    private byte stationAnnouncer$ours;

    @Unique
    private boolean stationAnnouncer$ours() {
        byte ours = stationAnnouncer$ours;
        if (ours == 0) {
            stationAnnouncer$ours = ours = (byte) (Turns.ours(asBlockState().getBlock()) ? 2 : 1);
        }
        return ours == 2;
    }

    @ModifyReturnValue(method = "rotate(Lnet/minecraft/util/BlockRotation;)Lnet/minecraft/block/BlockState;", at = @At("RETURN"))
    private BlockState stationAnnouncer$turn(BlockState turned, BlockRotation rotation) {
        return stationAnnouncer$ours() ? Turns.rotate(asBlockState(), turned, rotation) : turned;
    }

    @ModifyReturnValue(method = "mirror(Lnet/minecraft/util/BlockMirror;)Lnet/minecraft/block/BlockState;", at = @At("RETURN"))
    private BlockState stationAnnouncer$flip(BlockState flipped, BlockMirror mirror) {
        return stationAnnouncer$ours() ? Turns.mirror(asBlockState(), flipped, mirror) : flipped;
    }
}
