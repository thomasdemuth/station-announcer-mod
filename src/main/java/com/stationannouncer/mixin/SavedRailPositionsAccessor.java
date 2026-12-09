package com.stationannouncer.mixin;

import org.mtr.core.data.Position;
import org.mtr.core.generated.data.SavedRailBaseSchema;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * <b>What:</b> the two rail ends of a platform or siding ({@code protected final position1/position2} in
 * FABRIC-4.0.1+1.20.4 {@code SavedRailBaseSchema}, javap), so manual route choice can find the rail of another
 * platform of the same station ({@link com.stationannouncer.mtraddon.signal.RouteChoice}). Simulator thread.
 */
@Mixin(value = SavedRailBaseSchema.class, remap = false)
public interface SavedRailPositionsAccessor {
    @Accessor("position1")
    Position stationAnnouncer$position1();

    @Accessor("position2")
    Position stationAnnouncer$position2();
}
