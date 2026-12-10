package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Placement;
import com.stationannouncer.block.Snug;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Unique;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.ShapeContext;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/**
 * A nudged or snug block's outline and collision shapes move with it ({@link Placement#shift}).
 * Done on the RETURN value so vanilla's cached collision shapes are covered too.
 * This runs for every shape query in the game: for an ordinary block it is two field
 * reads and, only in a world that has nudged blocks, one hash lookup.
 */
@Mixin(AbstractBlock.AbstractBlockState.class)
public abstract class AbstractBlockStateNudgeMixin implements Nudge.Movable {
    @Shadow
    protected abstract BlockState asBlockState();

    /** 0 = not looked up yet, 1 = an ordinary block, 2 = a {@link Snug} block (registered before any world exists). */
    @Unique
    private byte stationAnnouncer$snug;

    @Unique
    private VoxelShape stationAnnouncer$place(VoxelShape shape, BlockView view, BlockPos pos) {
        if (!(view instanceof World world)) {
            return shape;
        }
        byte snug = stationAnnouncer$snug;
        if (snug == 0) {
            stationAnnouncer$snug = snug = (byte) (Snug.applies(asBlockState().getBlock()) ? 2 : 1);
        }
        if (snug == 1 && Nudge.none(world)) {
            return shape;
        }
        return Placement.shift(shape, world, pos, asBlockState(), snug == 2);
    }

    /**
     * 0 = not looked up yet, 1 = on the grid so far, 2 = may be moved: a {@link Snug} block, one of
     * ours, or any other block that HAS been nudged somewhere ({@link Nudge#mark}).
     */
    @Unique
    private volatile byte stationAnnouncer$movable;

    @Override
    public void stationAnnouncer$setMovable() {
        stationAnnouncer$movable = 2;
    }

    /**
     * Vanilla skips a block in the cells AROUND an entity unless its state says its shape can
     * stick out of its cell (fences). A moved block's shape does, so every block that may be
     * moved says so — found when an armour stand fell through a nudged fare machine.
     */
    @ModifyReturnValue(method = "exceedsCube()Z", at = @At("RETURN"))
    private boolean stationAnnouncer$movedShapesExceedCube(boolean exceeds) {
        if (exceeds) {
            return true;
        }
        byte movable = stationAnnouncer$movable;
        if (movable == 0) {
            net.minecraft.block.Block block = asBlockState().getBlock();
            movable = (byte) (Snug.applies(block) || Nudge.own(block) ? 2 : 1);
            if (stationAnnouncer$movable == 0) {
                stationAnnouncer$movable = movable;
            } else {
                movable = stationAnnouncer$movable;
            }
        }
        return movable == 2;
    }

    @ModifyReturnValue(method = "getOutlineShape(Lnet/minecraft/world/BlockView;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/ShapeContext;)Lnet/minecraft/util/shape/VoxelShape;",
            at = @At("RETURN"))
    private VoxelShape stationAnnouncer$nudgeOutline(VoxelShape shape, BlockView world, BlockPos pos, ShapeContext context) {
        return stationAnnouncer$place(shape, world, pos);
    }

    @ModifyReturnValue(method = "getCollisionShape(Lnet/minecraft/world/BlockView;Lnet/minecraft/util/math/BlockPos;Lnet/minecraft/block/ShapeContext;)Lnet/minecraft/util/shape/VoxelShape;",
            at = @At("RETURN"))
    private VoxelShape stationAnnouncer$nudgeCollision(VoxelShape shape, BlockView world, BlockPos pos, ShapeContext context) {
        return stationAnnouncer$place(shape, world, pos);
    }
}
