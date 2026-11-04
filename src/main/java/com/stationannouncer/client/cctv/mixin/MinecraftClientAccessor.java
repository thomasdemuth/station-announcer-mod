package com.stationannouncer.client.cctv.mixin;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Lets a CCTV feed render the world into its own framebuffer (swapped back right after). */
@Mixin(MinecraftClient.class)
public interface MinecraftClientAccessor {
    @Mutable
    @Accessor("framebuffer")
    void stationannouncer$setFramebuffer(Framebuffer framebuffer);
}
