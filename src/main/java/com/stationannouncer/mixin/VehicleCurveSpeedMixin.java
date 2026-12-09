package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.stationannouncer.mtraddon.AddonServerConfig;
import com.stationannouncer.mtraddon.signal.CurveSpeed;
import org.mtr.core.data.Data;
import org.mtr.core.data.Position;
import org.mtr.core.data.TransportMode;
import org.mtr.core.data.Vehicle;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.core.data.VehiclePosition;
import org.mtr.core.generated.data.VehicleSchema;
import org.mtr.core.simulation.Simulator;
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
 * <b>What:</b> curve and switch speed limits ({@link CurveSpeed}).
 *
 * <p><b>Hooks</b> (javap, MTR 4.0.1 {@code Vehicle.simulateMoving(JLObjectArrayList;I)V}): HEAD works out the limits
 * for this tick; the automatic branch's single {@code Siding.getUpcomingSlowerSpeed} (speed to brake for, -1 = none)
 * and {@code PathData.getSpeedLimitMetersPerMillisecond} (speed to run at) are lowered to them; the manual branch's
 * three {@code VehicleExtraData.getMaxManualSpeed} calls are lowered to the limit + 3 km/h, so MTR's own
 * max-manual-speed brake slows a driver who takes a curve too fast. The same calls are modified by
 * {@link VehicleSignalMixin} (timers); MixinExtras chains both.</p>
 *
 * <p><b>Thread:</b> the simulator thread; clientside vehicles skip (no {@link Simulator}). <b>Toggle:</b>
 * {@code curves.enabled}, {@code curves.limitManual}.</p>
 */
@Mixin(value = Vehicle.class, remap = false, priority = 1000)
public abstract class VehicleCurveSpeedMixin extends VehicleSchema {
    private static final String SIMULATE = "(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V";
    private static final double MANUAL_MARGIN = 3 / 3600.0;

    @Shadow
    @Final
    public VehicleExtraData vehicleExtraData;

    /** MTR's catch-up factor for a late train (up to 1 + the siding's delayed-speed %): multiplies every target. */
    @Shadow
    private double deviationSpeedAdjustment;

    @Unique
    private CurveSpeed.Rec stationAnnouncer$curveRec;

    /** A curve cap divided by the catch-up factor MTR multiplies it by afterwards: a curve is not driven faster late. */
    @Unique
    private double stationAnnouncer$beforeCatchUp(double cap) {
        return deviationSpeedAdjustment > 1 ? cap / deviationSpeedAdjustment : cap;
    }

    protected VehicleCurveSpeedMixin(TransportMode transportMode, Data data) {
        super(transportMode, data);
    }

    @Inject(method = "simulateMoving" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$curvesMoving(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        stationAnnouncer$curveRec = data instanceof Simulator && transportMode == TransportMode.TRAIN
                ? CurveSpeed.track(stationAnnouncer$curveRec, vehicleExtraData, railProgress, speed, data, currentIndex)
                : null;
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/Siding;getUpcomingSlowerSpeed(Lorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectList;IDDD)D"))
    private double stationAnnouncer$curveAhead(double original) {
        CurveSpeed.Rec rec = stationAnnouncer$curveRec;
        if (rec == null || rec.capAhead < 0) {
            return original;
        }
        double cap = stationAnnouncer$beforeCatchUp(rec.capAhead);
        return original < 0 ? cap : Math.min(original, cap);
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/PathData;getSpeedLimitMetersPerMillisecond()D"))
    private double stationAnnouncer$curveNow(double original) {
        CurveSpeed.Rec rec = stationAnnouncer$curveRec;
        return rec == null || rec.capNow >= CurveSpeed.NONE ? original
                : Math.min(original, stationAnnouncer$beforeCatchUp(rec.capNow));
    }

    /**
     * After MTR has set this tick's speed: an automatic train still over its curve limit (MTR's approach-to-stop
     * branch follows its stopping curve and reads no limit at all) service-brakes toward it.
     */
    @Inject(method = "simulateMoving" + SIMULATE, at = @At(value = "FIELD", target = "Lorg/mtr/core/data/Vehicle;speed:D",
            opcode = org.objectweb.asm.Opcodes.PUTFIELD, shift = At.Shift.AFTER))
    private void stationAnnouncer$curveBrake(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        CurveSpeed.Rec rec = stationAnnouncer$curveRec;
        if (rec == null || vehicleExtraData.getIsCurrentlyManual()) {
            return;
        }
        double target = Math.min(rec.capNow, rec.allowed);
        if (target >= CurveSpeed.NONE || speed <= target) {
            return;
        }
        speed = Math.max(target, speed - vehicleExtraData.getDeceleration() * Math.max(0, millisElapsed));
    }

    @ModifyExpressionValue(method = "simulateMoving" + SIMULATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/VehicleExtraData;getMaxManualSpeed()D"))
    private double stationAnnouncer$curveManual(double original) {
        CurveSpeed.Rec rec = stationAnnouncer$curveRec;
        if (rec == null || rec.capNow >= CurveSpeed.NONE || !AddonServerConfig.get().curves.limitManual) {
            return original;
        }
        return Math.min(original, rec.capNow + MANUAL_MARGIN);
    }
}
