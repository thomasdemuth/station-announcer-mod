package com.stationannouncer.mixin;

import org.mtr.core.data.PathData;
import org.mtr.core.generated.data.VehicleExtraDataSchema;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * <b>What:</b> the baked-path fields of a vehicle (FABRIC-4.0.1+1.20.4 {@code VehicleExtraDataSchema}, javap:
 * {@code protected final} {@code path}, {@code totalDistance}, {@code repeatIndex1/2}) for manual route choice.
 * {@code path} is what {@code copy()} sends clients; {@code totalDistance} is where a looping path jumps back
 * ({@code Vehicle.simulateMoving}: {@code railProgress >= totalDistance} → back to {@code path[repeatIndex1]}).
 *
 * <p><b>Thread:</b> the vehicle's simulator thread, from {@link VehicleRouteChoiceMixin}.</p>
 */
@Mixin(value = VehicleExtraDataSchema.class, remap = false)
public interface VehicleExtraDataSchemaPathAccessor {
    @Accessor("path")
    ObjectArrayList<PathData> stationAnnouncer$path();

    @Accessor("totalDistance")
    double stationAnnouncer$totalDistance();

    @Mutable
    @Accessor("totalDistance")
    void stationAnnouncer$setTotalDistance(double value);

    @Accessor("repeatIndex1")
    long stationAnnouncer$repeatIndex1();

    @Mutable
    @Accessor("repeatIndex1")
    void stationAnnouncer$setRepeatIndex1(long value);

    @Accessor("repeatIndex2")
    long stationAnnouncer$repeatIndex2();

    @Mutable
    @Accessor("repeatIndex2")
    void stationAnnouncer$setRepeatIndex2(long value);
}
