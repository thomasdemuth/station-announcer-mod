package com.stationannouncer.mixin;

import com.stationannouncer.block.combo.Combos;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemPlacementContext;
import net.minecraft.util.ActionResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * A block item whose cell is already taken is not refused when the block standing there may share
 * its cell: the two become one combined block ({@link Combos#place}). Only where vanilla would
 * have done nothing, and only after the clicked block had its own right-click.
 */
@Mixin(BlockItem.class)
public abstract class BlockItemComboMixin {
    @Inject(method = "place(Lnet/minecraft/item/ItemPlacementContext;)Lnet/minecraft/util/ActionResult;", at = @At("HEAD"), cancellable = true)
    private void stationAnnouncer$combine(ItemPlacementContext context, CallbackInfoReturnable<ActionResult> cir) {
        if (Combos.placeInside((BlockItem) (Object) this, context)
                || !context.canPlace() && Combos.place((BlockItem) (Object) this, context)) {
            cir.setReturnValue(ActionResult.success(context.getWorld().isClient));
        }
    }
}
