package com.stationannouncer.mixin;

import org.mtr.core.data.PathData;
import org.mtr.core.data.VehicleExtraData;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectImmutableList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * <b>What:</b> lets manual route choice ({@link com.stationannouncer.mtraddon.signal.RouteChoice}) replace a
 * running train's {@code immutablePath} (public final in FABRIC-4.0.1+1.20.4, javap; built from {@code path}
 * in the constructor). The other path fields live on the schema: {@link VehicleExtraDataSchemaPathAccessor}.
 *
 * <p><b>Thread:</b> the vehicle's simulator thread, from {@link VehicleRouteChoiceMixin}.</p>
 */
@Mixin(value = VehicleExtraData.class, remap = false)
public interface VehicleExtraDataPathAccessor {
    @Mutable
    @Accessor("immutablePath")
    void stationAnnouncer$setImmutablePath(ObjectImmutableList<PathData> path);
}
