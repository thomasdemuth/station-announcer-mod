package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.stationannouncer.mtraddon.signal.PointsEngine;
import org.mtr.core.data.Data;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Position;
import org.mtr.core.data.TransportMode;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.data.VehiclePosition;
import org.mtr.core.generated.data.VehicleSchema;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectAVLTreeMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * <b>What:</b> makes trains wait for points ({@link PointsEngine}): a switch
 * that is still moving, or locked for another train, reads to MTR as track
 * blocked just short of it.
 *
 * <p><b>Hooks</b> (javap, MTR 4.0.1 {@code Vehicle}): HEAD of
 * {@code simulateMoving} / {@code simulateStopped}, and every call of the
 * private {@code railBlockedDistance(IDDLObjectArrayList;ZZ)D} in those two
 * (one while moving, four while stopped). It answers "how far ahead is the
 * track blocked", {@code < 0} = clear; a moving train brakes to that point, a
 * stopped one only starts on {@code < 0}. Manual and automatic trains both go
 * through it.</p>
 *
 * <p><b>Thread:</b> the vehicle's simulator thread (clientside vehicles get a
 * null record). <b>Toggle:</b> {@code points.enabled}.</p>
 */
@Mixin(value = Vehicle.class, remap = false)
public abstract class VehiclePointsMixin extends VehicleSchema {
    private static final String SIMULATE = "(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V";
    private static final String BLOCKED = "Lorg/mtr/core/data/Vehicle;railBlockedDistance(IDDLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;ZZ)D";

    @Shadow
    @Final
    public VehicleExtraData vehicleExtraData;

    @Unique
    private PointsEngine.Rec stationAnnouncer$pointsRec;

    protected VehiclePointsMixin(TransportMode transportMode, Data data) {
        super(transportMode, data);
    }

    @Inject(method = "simulateMoving" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$pointsMoving(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        stationAnnouncer$pointsRec = PointsEngine.track(stationAnnouncer$pointsRec, getId(), vehicleExtraData,
                railProgress, speed, data, currentIndex);
    }

    @Inject(method = "simulateStopped" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$pointsStopped(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        PointsEngine.Rec rec = PointsEngine.track(stationAnnouncer$pointsRec, getId(), vehicleExtraData,
                railProgress, 0, data, currentIndex);
        stationAnnouncer$pointsRec = rec;
        // A train at a platform sets its route a few seconds before the doors close, not after.
        if (rec != null && currentIndex >= 1 && currentIndex < vehicleExtraData.immutablePath.size()
                && !vehicleExtraData.getIsCurrentlyManual()
                && railProgress == vehicleExtraData.immutablePath.get(currentIndex).getStartDistance()) {
            long dwell = vehicleExtraData.immutablePath.get(currentIndex - 1).getDwellTime();
            if (dwell > 0 && dwell - elapsedDwellTime <= PointsEngine.EARLY_MILLIS) {
                PointsEngine.early(rec, vehicleExtraData, data);
            }
        }
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE", target = BLOCKED))
    private double stationAnnouncer$pointsAheadMoving(double original) {
        PointsEngine.Rec rec = stationAnnouncer$pointsRec;
        return rec == null ? original : PointsEngine.gate(rec, vehicleExtraData, data, false, original);
    }

    @ModifyExpressionValue(method = "simulateStopped" + SIMULATE, at = @At(value = "INVOKE", target = BLOCKED))
    private double stationAnnouncer$pointsAheadStopped(double original) {
        PointsEngine.Rec rec = stationAnnouncer$pointsRec;
        if (rec == null) {
            return original;
        }
        boolean atNode = false;
        int index = rec.index();
        if (index >= 0 && index < vehicleExtraData.immutablePath.size()) {
            PathData pathData = vehicleExtraData.immutablePath.get(index);
            atNode = railProgress == pathData.getStartDistance();
        }
        return PointsEngine.gate(rec, vehicleExtraData, data, atNode, original);
    }
}
