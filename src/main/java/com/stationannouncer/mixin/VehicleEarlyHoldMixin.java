package com.stationannouncer.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.stationannouncer.mtraddon.AddonServerConfig;
import org.mtr.core.data.Siding;
import org.mtr.core.data.Vehicle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * <b>What:</b> limits how long an "early" train waits at one platform ({@code curves.maxEarlyWaitSeconds}).
 * MTR holds an early train's doors open until the timetable catches up, and measures lateness modulo the
 * departure interval: a train later than half the interval reads as EARLY and stood for minutes with the line
 * queued behind it, which made those trains late enough to do the same (soak test 2026-12-10: a queue of 14
 * behind one train "502 s early").
 *
 * <p><b>Hook</b> (javap, MTR 4.0.1 {@code Vehicle.simulateStopped}): its one
 * {@code Siding.getEarlyVehicleIncreaseDwellTime()} call, reached only for an early train with its doors open.
 * Calls less than 5 s apart are one wait (wall time: the sim clock can be rewound by Instant Deploy).</p>
 *
 * <p><b>Toggle:</b> 0 = MTR's rule; only while curve speeds or red holds are on.</p>
 */
@Mixin(value = Vehicle.class, remap = false)
public abstract class VehicleEarlyHoldMixin {
    @Unique
    private long stationAnnouncer$earlySince;
    @Unique
    private long stationAnnouncer$earlyLast;

    @WrapOperation(method = "simulateStopped", at = @At(value = "INVOKE",
            target = "Lorg/mtr/core/data/Siding;getEarlyVehicleIncreaseDwellTime()Z"))
    private boolean stationAnnouncer$limitEarlyWait(Siding siding, Operation<Boolean> original) {
        boolean wait = original.call(siding);
        AddonServerConfig config = AddonServerConfig.get();
        int limit = config.curves.maxEarlyWaitSeconds;
        if (!wait || limit <= 0 || !(config.curves.enabled || config.signals.enforceBlocks)) {
            return wait;
        }
        long now = System.currentTimeMillis();
        if (now - stationAnnouncer$earlyLast > 5000) {
            stationAnnouncer$earlySince = now;
        }
        stationAnnouncer$earlyLast = now;
        return now - stationAnnouncer$earlySince < limit * 1000L;
    }
}
