package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.stationannouncer.mtraddon.AddonServerConfig;
import com.stationannouncer.mtraddon.signal.CurveSpeed;
import org.mtr.core.data.PathData;
import org.mtr.core.data.Siding;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * <b>What:</b> pads MTR's timetable for our curve and switch speed limits ({@link CurveSpeed}). MTR works out every
 * trip's run time by driving the path once at the rails' own limits; trains held to curve limits then ran minutes
 * late on every trip, flipped to "early" past half the repeat interval and stood at platforms, and met the next
 * departure head-on at turnbacks (soak test, 2026-12-10: 33 trains standing after 8 min, none of them at a signal).
 *
 * <p><b>Hooks</b> (javap, MTR 4.0.1 {@code Siding.generatePathDistancesAndTimeSegments()V}): its one
 * {@code Siding.getUpcomingSlowerSpeed} call (speed to brake for, -1 = none) and its one
 * {@code PathData.getSpeedLimitMetersPerMillisecond} call (speed to run at) get the same limits the running trains
 * get. The loop steps one millisecond at a time, so the limits are worked out again only every 40 steps or on a
 * new path segment.</p>
 *
 * <p><b>Limits:</b> a timetable is rebuilt when MTR rebuilds the depot's path (world load, depot refresh), so a
 * change of {@code curves.realism} reaches the schedule only then. Train length is taken as the siding's length.
 * <b>Toggle:</b> {@code curves.enabled}, {@code curves.padTimetable}.</p>
 */
@Mixin(value = Siding.class, remap = false)
public abstract class SidingCurveTimetableMixin {
    private static final String GENERATE = "generatePathDistancesAndTimeSegments()V";

    @Unique
    private final CurveSpeed.Rec stationAnnouncer$rec = new CurveSpeed.Rec();
    @Unique
    private int stationAnnouncer$lastIndex = -1;
    @Unique
    private int stationAnnouncer$steps;

    @WrapOperation(method = GENERATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/Siding;getUpcomingSlowerSpeed(Lorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectList;IDDD)D"))
    private double stationAnnouncer$padAhead(ObjectList<PathData> path, int index, double railProgress, double speed,
                                             double deceleration, Operation<Double> original) {
        double result = original.call(path, index, railProgress, speed, deceleration);
        CurveSpeed.Rec rec = stationAnnouncer$rec;
        AddonServerConfig.Curves curves = AddonServerConfig.get().curves;
        if (!curves.enabled || !curves.padTimetable) {
            rec.capNow = CurveSpeed.NONE;
            return result;
        }
        if (index != stationAnnouncer$lastIndex || ++stationAnnouncer$steps >= 40) {
            stationAnnouncer$lastIndex = index;
            stationAnnouncer$steps = 0;
            try {
                CurveSpeed.scan(rec, path, index, railProgress, speed, Math.max(1.0e-7, deceleration),
                        ((Siding) (Object) this).getRailLength(), null, curves);
            } catch (RuntimeException e) {
                rec.capNow = CurveSpeed.NONE;
                rec.capAhead = -1;
            }
        }
        if (rec.capAhead >= 0 && rec.capAhead < speed) {
            CurveSpeed.padded();
            return result < 0 ? rec.capAhead : Math.min(result, rec.capAhead);
        }
        return result;
    }

    @WrapOperation(method = GENERATE, at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/PathData;getSpeedLimitMetersPerMillisecond()D"))
    private double stationAnnouncer$padNow(PathData pathData, Operation<Double> original) {
        double own = original.call(pathData);
        double cap = stationAnnouncer$rec.capNow;
        if (cap < own) {
            CurveSpeed.padded();
            return cap;
        }
        return own;
    }
}
