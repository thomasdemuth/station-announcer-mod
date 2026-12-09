package com.stationannouncer.mixin;

import com.stationannouncer.mtraddon.signal.RouteChoice;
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
 * <b>What:</b> carries out a manual route choice ({@link RouteChoice}) by writing the spliced path into the
 * running vehicle: {@code path} (sent to clients), {@code immutablePath} (what the simulation walks),
 * {@code totalDistance} and the loop indices, then has MTR work out the next stopping point again
 * ({@code private void setNextStoppingIndex()}, javap 4.0.1: from {@code railProgress}, the next dwell segment for
 * automatic running, the next reversal for manual running, and the stopping point).
 *
 * <p><b>Hooks</b> (javap, MTR 4.0.1 {@code Vehicle}): HEAD of {@code simulateMoving} / {@code simulateStopped}
 * ({@code (JLObjectArrayList;I)V}). Priority 800: before the points (1000) and signal (900) mixins read the
 * path in the same HEADs. The {@code currentIndex} argument stays valid: the splice never touches segments at
 * or before the train's front.</p>
 *
 * <p><b>Thread:</b> the vehicle's simulator thread; clientside vehicles never get a request.</p>
 */
@Mixin(value = Vehicle.class, remap = false, priority = 800)
public abstract class VehicleRouteChoiceMixin extends VehicleSchema {
    private static final String SIMULATE = "(JLorg/mtr/libraries/it/unimi/dsi/fastutil/objects/ObjectArrayList;I)V";

    @Shadow
    @Final
    public VehicleExtraData vehicleExtraData;

    @Shadow
    private void setNextStoppingIndex() {
    }

    protected VehicleRouteChoiceMixin(TransportMode transportMode, Data data) {
        super(transportMode, data);
    }

    @Inject(method = "simulateMoving" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$routeMoving(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        stationAnnouncer$route(speed, currentIndex);
    }

    @Inject(method = "simulateStopped" + SIMULATE, at = @At("HEAD"))
    private void stationAnnouncer$routeStopped(
            long millisElapsed,
            ObjectArrayList<Object2ObjectAVLTreeMap<Position, Object2ObjectAVLTreeMap<Position, VehiclePosition>>> vehiclePositions,
            int currentIndex, CallbackInfo ci) {
        stationAnnouncer$route(0, currentIndex);
    }

    @Unique
    private void stationAnnouncer$route(double speedNow, int currentIndex) {
        VehicleExtraDataSchemaPathAccessor schema = (VehicleExtraDataSchemaPathAccessor) (Object) vehicleExtraData;
        RouteChoice.Splice splice = RouteChoice.take(getId(), vehicleExtraData, railProgress, speedNow, currentIndex,
                (int) schema.stationAnnouncer$repeatIndex1(), (int) schema.stationAnnouncer$repeatIndex2(),
                schema.stationAnnouncer$totalDistance(), data);
        if (splice == null) {
            return;
        }
        ObjectArrayList<org.mtr.core.data.PathData> path = schema.stationAnnouncer$path();
        path.clear();
        path.addAll(splice.path());
        ((VehicleExtraDataPathAccessor) (Object) vehicleExtraData)
                .stationAnnouncer$setImmutablePath(splice.immutable());
        schema.stationAnnouncer$setTotalDistance(splice.totalDistance());
        schema.stationAnnouncer$setRepeatIndex1(splice.repeat1());
        schema.stationAnnouncer$setRepeatIndex2(splice.repeat2());
        // MTR's own: next dwell (automatic) / next reversal (manual) from railProgress, and the stopping point.
        setNextStoppingIndex();
    }
}
