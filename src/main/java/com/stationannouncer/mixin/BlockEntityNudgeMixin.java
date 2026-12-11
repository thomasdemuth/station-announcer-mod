package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * A nudged block that has a block entity keeps its offset in the block entity's saved data
 * ({@link Nudges#NBT_KEY}) as well, so everything that copies block data — Axiom, WorldEdit,
 * /clone, structure blocks, schematics, blueprints — carries the offset to the copy.
 * The per-world table stays what shapes and meshes read; this only feeds it.
 */
@Mixin(BlockEntity.class)
public abstract class BlockEntityNudgeMixin {
    @Shadow
    protected World world;
    @Shadow
    @Final
    protected BlockPos pos;

    @Shadow
    public abstract BlockState getCachedState();

    /** An offset read before the block entity had a world; applied when it gets one. */
    @Unique
    private int stationAnnouncer$pendingNudge;
    @Unique
    private String stationAnnouncer$pendingNudgeState;

    @ModifyReturnValue(method = "createNbt()Lnet/minecraft/nbt/NbtCompound;", at = @At("RETURN"))
    private NbtCompound stationAnnouncer$writeNudge(NbtCompound nbt) {
        if (world instanceof ServerWorld server && !Nudge.none(server)) {
            int packed = Nudges.offsetAt(server, pos, getCachedState());
            if (packed != 0) {
                nbt.putInt(Nudges.NBT_KEY, packed);
                nbt.putString(Nudges.NBT_STATE, Nudges.fingerprint(getCachedState()));
            }
        }
        return nbt;
    }

    @Inject(method = "readNbt(Lnet/minecraft/nbt/NbtCompound;)V", at = @At("HEAD"))
    private void stationAnnouncer$readNudge(NbtCompound nbt, CallbackInfo ci) {
        if (!nbt.contains(Nudges.NBT_KEY, NbtElement.INT_TYPE)) {
            return;
        }
        int packed = nbt.getInt(Nudges.NBT_KEY);
        String state = nbt.getString(Nudges.NBT_STATE);
        if (world == null) {
            stationAnnouncer$pendingNudge = packed;
            stationAnnouncer$pendingNudgeState = state;
        } else {
            stationAnnouncer$carry(packed, state);
        }
    }

    @Inject(method = "setWorld(Lnet/minecraft/world/World;)V", at = @At("TAIL"))
    private void stationAnnouncer$applyPendingNudge(World world, CallbackInfo ci) {
        int packed = stationAnnouncer$pendingNudge;
        if (packed != 0) {
            stationAnnouncer$pendingNudge = 0;
            stationAnnouncer$carry(packed, stationAnnouncer$pendingNudgeState);
            stationAnnouncer$pendingNudgeState = null;
        }
    }

    @Unique
    private void stationAnnouncer$carry(int packed, String fingerprint) {
        if (!(world instanceof ServerWorld server)) {
            return;
        }
        BlockPos at = pos.toImmutable();
        BlockState state = getCachedState();
        if (server.getServer().isOnThread()) {
            Nudges.carry(server, at, state, packed, fingerprint);
        } else {
            server.getServer().execute(() -> Nudges.carry(server, at, state, packed, fingerprint));
        }
    }
}
