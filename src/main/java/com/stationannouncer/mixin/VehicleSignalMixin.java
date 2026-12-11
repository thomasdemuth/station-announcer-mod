package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import org.mtr.core.data.Data;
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
 * <b>What:</b> tells {@link SignalEngine} where each train is (block aspects,
 * timer clocks) and holds automatic trains to a timer signal's posted speed.
 *
 * <p><b>Hooks</b> (javap, MTR 4.0.1 {@code Vehicle}): HEAD of
 * {@code simulateMoving} / {@code simulateStopped} (both
 * {@code (JLObjectArrayList;I)V}, the int is the path index of the train's
 * front); and inside {@code simulateMoving}'s automatic branch the single
 * calls of {@code Siding.getUpcomingSlowerSpeed} (the speed to brake for,
 * -1 = none) and {@code PathData.getSpeedLimitMetersPerMillisecond} (the
 * speed to run at). A manual train never reaches those two calls. Every call
 * of the private {@code railBlockedDistance} in both (the same target as
 * {@link VehiclePointsMixin}) goes through {@link SignalEngine#closeIn}: a
 * train holding a station-timer permit may close in on the train ahead. This
 * mixin has priority 900 so its handler sits INSIDE the points one: the points
 * gate sees the loosened distance and can still hold the train for a switch.
 * The same handler then applies {@link SignalEngine#stopAtRed}: an automatic
 * train stops short of a red block signal.</p>
 *
 * <p><b>Thread:</b> the vehicle's simulator thread; clientside vehicles get a
 * null record and every handler falls through. <b>Toggle:</b>
 * {@code signals.enabled}, {@code signals.enforceTimers},
 * {@code signals.tripManual}.</p>
 */
@Mixin(value = Vehicle.class, remap = false, priority = 900)
public abstract class VehicleSignalMixin extends VehicleSchema {
    private static final String SIMULATE = "(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V";
    private static final String BLOCKED = "Lorg/mtr/core/data/Vehicle;railBlockedDistance(IDDLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;ZZ)D";

    @Shadow
    @Final
    public VehicleExtraData vehicleExtraData;

    @Unique
    private SignalEngine.Rec stationAnnouncer$signalRec;

    protected VehicleSignalMixin(TransportMode transportMode, Data data) {
        super(transportMode, data);
    }

    @Inject(method = "simulateMoving" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$signalMoving(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        SignalEngine.Rec rec = SignalEngine.track(stationAnnouncer$signalRec, getId(), vehicleExtraData,
                railProgress, speed, data, currentIndex);
        stationAnnouncer$signalRec = rec;
        if (rec != null && rec.trip) {
            if (vehicleExtraData.getIsCurrentlyManual() && speed > 0) {
                ((VehicleExtraDataCrewInvoker) (Object) vehicleExtraData)
                        .stationAnnouncer$crewSetPowerLevel(-Vehicle.MAX_POWER_LEVEL - 1);
            } else {
                rec.trip = false;
            }
        }
    }

    @Inject(method = "simulateStopped" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$signalStopped(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        SignalEngine.Rec rec = SignalEngine.track(stationAnnouncer$signalRec, getId(), vehicleExtraData,
                railProgress, 0, data, currentIndex);
        stationAnnouncer$signalRec = rec;
        if (rec != null) {
            rec.trip = false;
        }
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/Siding;getUpcomingSlowerSpeed(Lorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectList;IDDD)D"))
    private double stationAnnouncer$timerAhead(double original) {
        SignalEngine.Rec rec = stationAnnouncer$signalRec;
        if (rec == null || rec.capAhead < 0) {
            return original;
        }
        return original < 0 ? rec.capAhead : Math.min(original, rec.capAhead);
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/PathData;getSpeedLimitMetersPerMillisecond()D"))
    private double stationAnnouncer$timerNow(double original) {
        SignalEngine.Rec rec = stationAnnouncer$signalRec;
        return rec == null ? original : Math.min(original, rec.capNow);
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE", target = BLOCKED))
    private double stationAnnouncer$closeInMoving(double original) {
        SignalEngine.Rec rec = stationAnnouncer$signalRec;
        return SignalEngine.stopAtRed(rec, vehicleExtraData.getIsCurrentlyManual(), false,
                SignalEngine.closeIn(rec, railProgress, false, original));
    }

    @ModifyExpressionValue(method = "simulateStopped" + SIMULATE, at = @At(value = "INVOKE", target = BLOCKED))
    private double stationAnnouncer$closeInStopped(double original) {
        SignalEngine.Rec rec = stationAnnouncer$signalRec;
        return SignalEngine.stopAtRed(rec, vehicleExtraData.getIsCurrentlyManual(), true,
                SignalEngine.closeIn(rec, railProgress, true, original));
    }
}
