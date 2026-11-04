package com.stationannouncer.client.cctv.mixin;

import net.minecraft.client.render.Camera;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The camera's tick-lerped eye height, which it adds on top of the focused entity's y. */
@Mixin(Camera.class)
public interface CameraAccessor {
    @Accessor("cameraY")
    float stationannouncer$getCameraY();

    @Accessor("lastCameraY")
    float stationannouncer$getLastCameraY();
}
