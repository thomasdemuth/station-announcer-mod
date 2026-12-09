package com.stationannouncer.mixin;

import org.mtr.mod.generated.resource.RailResourceSchema;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** A rail style's model and texture file names, for the turnout renderer (which redraws the style's own rails). */
@Mixin(value = RailResourceSchema.class, remap = false)
public interface RailResourceSchemaAccessor {
    @Accessor("modelResource")
    String stationAnnouncer$modelResource();

    @Accessor("textureResource")
    String stationAnnouncer$textureResource();
}
