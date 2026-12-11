package com.stationannouncer.mixin;

import com.sk89q.worldedit.math.BlockVector3;
import com.sk89q.worldedit.util.SideEffectSet;
import com.sk89q.worldedit.util.concurrency.LazyReference;
import com.sk89q.worldedit.world.block.BaseBlock;
import com.sk89q.worldedit.world.block.BlockStateHolder;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import org.enginehub.linbus.tree.LinCompoundTag;
import org.enginehub.linbus.tree.LinIntTag;
import org.enginehub.linbus.tree.LinTagType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Method;

/**
 * WorldEdit (7.3, optional) reads and writes every block through its {@code FabricWorld}. A nudged
 * block is handed to it with its offset in the block's data ({@link Nudges#NBT_KEY}) — also a block
 * that has no block entity, WorldEdit keeps the data anyway — and a block written with that data gets
 * the offset where it lands. So //copy, //paste, //move, //stack, //undo, //redo and schematics keep
 * blocks where they were nudged; a block written without it sits on the grid.
 * //rotate and //flip: the offset turns with the block when the block's state shows which way it was turned
 * (the state it was copied from rides along); a block that looks the same from every side keeps its offset as it was.
 */
@Pseudo
@Mixin(targets = "com.sk89q.worldedit.fabric.FabricWorld", remap = false)
public abstract class WorldEditNudgeMixin {
    @Unique
    private static Method stationAnnouncer$getWorld;

    /** {@code FabricWorld.getWorld()}, by reflection: its return type is a Minecraft class this mixin cannot name for both dev and release. */
    @Unique
    private ServerWorld stationAnnouncer$world() {
        try {
            if (stationAnnouncer$getWorld == null) {
                stationAnnouncer$getWorld = getClass().getMethod("getWorld");
            }
            return stationAnnouncer$getWorld.invoke(this) instanceof ServerWorld server ? server : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    @Inject(method = "getFullBlock", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void stationAnnouncer$readNudge(BlockVector3 position, CallbackInfoReturnable<BaseBlock> cir) {
        ServerWorld world = stationAnnouncer$world();
        BaseBlock block = cir.getReturnValue();
        if (world == null || block == null || Nudge.none(world)) {
            return;
        }
        BlockPos pos = new BlockPos(position.getBlockX(), position.getBlockY(), position.getBlockZ());
        int packed = Nudges.offsetAt(world, pos, world.getBlockState(pos));
        if (packed == 0) {
            return;
        }
        LazyReference<LinCompoundTag> reference = block.getNbtReference();
        LinCompoundTag old = reference == null ? null : reference.getValue();
        LinCompoundTag tag = (old == null ? LinCompoundTag.builder() : old.toBuilder()).putInt(Nudges.NBT_KEY, packed)
                .putString(Nudges.NBT_STATE, Nudges.fingerprint(world.getBlockState(pos))).build();
        cir.setReturnValue(block.toBaseBlock(LazyReference.computed(tag)));
    }

    @SuppressWarnings("rawtypes")
    @Inject(method = "setBlock", at = @At("RETURN"), cancellable = true, remap = false, require = 0)
    private void stationAnnouncer$writeNudge(BlockVector3 position, BlockStateHolder block, SideEffectSet sideEffects,
                                             CallbackInfoReturnable<Boolean> cir) {
        ServerWorld world = stationAnnouncer$world();
        if (world == null) {
            return;
        }
        int packed = 0;
        String fingerprint = null;
        if (block instanceof BaseBlock base && base.getNbtReference() != null) {
            LinCompoundTag tag = base.getNbtReference().getValue();
            LinIntTag value = tag == null ? null : tag.findTag(Nudges.NBT_KEY, LinTagType.intTag());
            packed = value == null ? 0 : value.valueAsInt();
            org.enginehub.linbus.tree.LinStringTag from = tag == null ? null : tag.findTag(Nudges.NBT_STATE, LinTagType.stringTag());
            fingerprint = from == null ? null : from.value();
        }
        if (packed == 0 && Nudge.none(world)) {
            return;
        }
        BlockPos pos = new BlockPos(position.getBlockX(), position.getBlockY(), position.getBlockZ());
        Nudges.carry(world, pos, world.getBlockState(pos), packed, fingerprint);
        if (packed != 0 && !cir.getReturnValueZ()) {
            // WorldEdit reports "nothing changed" for data on a block without a block entity.
            cir.setReturnValue(true);
        }
    }
}
