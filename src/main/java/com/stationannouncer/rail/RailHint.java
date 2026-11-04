package com.stationannouncer.rail;

import net.minecraft.item.ItemPlacementContext;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.jetbrains.annotations.Nullable;

/**
 * What a rail being shaped knows besides its surroundings.
 *
 * @param look       the player's horizontal facing (fallback direction)
 * @param hit        where the click landed, relative to the cell centre (side of the lane); null in a run
 * @param clickedFace the face that was clicked (wall rails hug it); null in a run
 * @param walk       direction of travel along the rail (runs, refreshes); null for a single click
 * @param walkRight  rail on the walker's right (true) or left (false); null = work it out
 * @param forced     sneaking: ignore neighbouring rails, follow the look direction
 */
public record RailHint(Direction look, @Nullable Vec3d hit, @Nullable Direction clickedFace,
                       @Nullable Direction walk, @Nullable Boolean walkRight, boolean forced) {

    public static RailHint of(ItemPlacementContext context) {
        Vec3d hit = context.getHitPos().subtract(Vec3d.ofCenter(context.getBlockPos()));
        boolean sneaking = context.getPlayer() != null && context.getPlayer().isSneaking();
        return new RailHint(context.getHorizontalPlayerFacing(), hit, context.getSide(), null, null, sneaking);
    }

    /** A step of a run: walking {@code walk}, rail on that side of the walker. */
    public static RailHint walking(Direction walk, boolean right) {
        return new RailHint(walk, null, null, walk, right, false);
    }

    /** Is the click on the right half of the cell, seen walking {@code facing}? Null without a click. */
    @Nullable
    public Boolean clickRight(Direction facing) {
        if (hit == null) {
            return null;
        }
        Direction right = facing.rotateYClockwise();
        double across = hit.x * right.getOffsetX() + hit.z * right.getOffsetZ();
        return across > 0;
    }
}
