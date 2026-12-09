package com.stationannouncer.mixin;

import org.mtr.mapping.holder.Identifier;
import org.mtr.mod.client.CustomResourceLoader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** MTR's resource reader (private in 4.0.1), for the turnout renderer's OBJ loading. */
@Mixin(value = CustomResourceLoader.class, remap = false)
public interface CustomResourceLoaderPointsInvoker {
    @Invoker("readResource")
    static String stationAnnouncer$readResource(Identifier identifier) {
        throw new AssertionError();
    }
}
