package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.stationannouncer.client.mtraddon.crew.ConductorClient;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.data.VehicleExtension;
import org.mtr.mod.render.RenderVehicles;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>Two-part doors</b> (CONDUCTOR_PLAN.md §3.2): the conductor closes the REAR part of the train
 * first, then the FRONT part. MTR has one door value per train, so a closed part is drawn shut
 * here, on every client: MTR decides each car's open doorways on the client
 * ({@code RenderVehicles}' per-car lambda builds {@code openDoorways} from the doorways next to a
 * platform) and that list feeds both the car model's door animation and where riders may walk
 * out. For a car in a closed part the list is emptied right after it is built.
 *
 * <p>Target verified with javap against MTR FABRIC-4.0.1+1.20.4: {@code lambda$render$14} is the
 * per-car lambda; its first {@code int} argument (slot 6) is the car number (it feeds
 * {@code getCachedVehicleResource(I,I,Z)} and {@code getOscillation(I)}), local 28 is
 * {@code openDoorways}, and the first {@code PersistentVehicleData.getOscillation(I)} call (offset
 * 384) comes right after every branch that fills it. {@code require = 0}: a different MTR build
 * simply loses the drawing, never the game.</p>
 *
 * <p>Cost: one map lookup per car per frame while a door part is closed somewhere nearby;
 * {@link ConductorClient#anyPartsClosed()} keeps it to one boolean otherwise.</p>
 */
@Mixin(value = RenderVehicles.class, remap = false)
public abstract class RenderVehiclesDoorPartsMixin {
    @Inject(method = "lambda$render$14", require = 0,
            at = @At(value = "INVOKE", ordinal = 0,
                    target = "Lorg/mtr/mod/data/PersistentVehicleData;getOscillation(I)Lorg/mtr/mod/client/Oscillation;"))
    private static void stationAnnouncer$closedDoorParts(CallbackInfo ci,
                                                         @Local(argsOnly = true) VehicleExtension vehicle,
                                                         @Local(argsOnly = true, ordinal = 0) int carNumber,
                                                         @Local(index = 28) ObjectArrayList<?> openDoorways) {
        if (!ConductorClient.anyPartsClosed() || openDoorways == null || openDoorways.isEmpty()) {
            return;
        }
        if (ConductorClient.carClosed(vehicle.getId(), carNumber, vehicle.getReversed())) {
            openDoorways.clear();
        }
    }
}
