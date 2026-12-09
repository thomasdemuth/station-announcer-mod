package com.stationannouncer.mixin;

import com.stationannouncer.client.mtr.points.RenderPoints;
import org.mtr.core.data.Rail;
import org.mtr.mapping.holder.BlockPos;
import org.mtr.mapping.holder.ClientWorld;
import org.mtr.mod.render.RenderRails;
import org.mtr.mod.resource.RailResource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>What:</b> inside a turnout, MTR's normal 3D rail segments are left out;
 * {@link RenderPoints} draws them instead (blades that move, frogs, bearers).
 *
 * <p><b>Hooks</b> (javap, MTR 4.0.1 {@code RenderRails}): the two lambdas of
 * {@code renderRailStandard}'s model branch. {@code lambda$renderRailStandard$17}
 * {@code (Rail, ClientWorld, boolean, boolean[], RailResource)} is the
 * per-style callback and tells us the rail; {@code lambda$renderRailStandard$16}
 * {@code (ClientWorld, RailResource, boolean, boolean[], BlockPos, 10 doubles)}
 * draws one segment and is cancelled when the segment's middle lies in a
 * turnout of that rail ({@code renderType[1] = true} = "something was drawn",
 * as the PR does). The lambda numbers are 4.0.1's; a different MTR build
 * fails this mixin loudly at start.</p>
 *
 * <p><b>Thread:</b> render thread.</p>
 */
@Mixin(value = RenderRails.class, remap = false)
public class RenderRailsPointsMixin {
    @Unique
    private static Rail stationAnnouncer$pointsRail;

    @Inject(method = "lambda$renderRailStandard$17", at = @At("HEAD"))
    private static void stationAnnouncer$pointsStyle(Rail rail, ClientWorld clientWorld, boolean flip, boolean[] renderType,
                                                     RailResource railResource, CallbackInfo ci) {
        stationAnnouncer$pointsRail = rail;
    }

    @Inject(method = "lambda$renderRailStandard$16", at = @At("HEAD"), cancellable = true)
    private static void stationAnnouncer$pointsSegment(ClientWorld clientWorld, RailResource railResource, boolean flip,
                                                       boolean[] renderType, BlockPos blockPos,
                                                       double x1, double z1, double x2, double z2, double x3, double z3,
                                                       double x4, double z4, double y1, double y2, CallbackInfo ci) {
        Rail rail = stationAnnouncer$pointsRail;
        if (rail != null && RenderPoints.isInTurnout(rail, (x1 + x3) / 2, (z1 + z3) / 2)) {
            renderType[1] = true;
            ci.cancel();
        }
    }
}
