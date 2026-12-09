package com.stationannouncer.mixin;

import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Snug;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.render.block.entity.BlockEntityRenderDispatcher;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.util.math.Vec3d;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * What a block entity renderer draws (sign faces, PIDS text, signal heads…) moves with
 * its block when the block is nudged or snug: the matrix is translated around the
 * renderer. Render thread only; the bit stack survives a renderer that renders another
 * block entity through the dispatcher.
 */
@Mixin(BlockEntityRenderDispatcher.class)
public abstract class BlockEntityRenderDispatcherNudgeMixin {
    private static final String RENDER = "render(Lnet/minecraft/block/entity/BlockEntity;FLnet/minecraft/client/util/math/MatrixStack;Lnet/minecraft/client/render/VertexConsumerProvider;)V";

    @Unique
    private int stationAnnouncer$depth;
    @Unique
    private long stationAnnouncer$pushed;

    @Inject(method = RENDER, at = @At("HEAD"))
    private void stationAnnouncer$nudgeBefore(BlockEntity blockEntity, float tickDelta, MatrixStack matrices,
                                              VertexConsumerProvider vertexConsumers, CallbackInfo ci) {
        int depth = stationAnnouncer$depth++;
        if (depth >= 64 || blockEntity.getWorld() == null) {
            return;
        }
        BlockState state = blockEntity.getCachedState();
        Vec3d nudge = Nudge.offset(Nudge.CLIENT, blockEntity.getPos(), state);
        Vec3d snug = Snug.offset(blockEntity.getWorld(), blockEntity.getPos(), state);
        if (nudge == Vec3d.ZERO && snug == Vec3d.ZERO) {
            return;
        }
        matrices.push();
        matrices.translate(nudge.x + snug.x, nudge.y + snug.y, nudge.z + snug.z);
        stationAnnouncer$pushed |= 1L << depth;
    }

    @Inject(method = RENDER, at = @At("RETURN"))
    private void stationAnnouncer$nudgeAfter(BlockEntity blockEntity, float tickDelta, MatrixStack matrices,
                                             VertexConsumerProvider vertexConsumers, CallbackInfo ci) {
        int depth = --stationAnnouncer$depth;
        if (depth >= 0 && depth < 64 && (stationAnnouncer$pushed & (1L << depth)) != 0) {
            stationAnnouncer$pushed &= ~(1L << depth);
            matrices.pop();
        }
    }
}
