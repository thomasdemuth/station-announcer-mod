package com.stationannouncer.mixin;

import com.mojang.datafixers.util.Pair;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.stationannouncer.LegacyStates;
import com.stationannouncer.mtr.CurvedCut;
import net.minecraft.state.State;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Function;

/**
 * Loads curved platform edges / curved gap fillers saved before their cut was
 * packed ({@code cut_a}/{@code cut_b} → {@code cut_hi}/{@code cut_lo}): the
 * block-state codec (chunk palettes) rewrites those properties on decode, so
 * placed curves keep their shape; {@link LegacyStates} does the same for other
 * blocks whose properties changed meaning. Every other state passes straight through.
 */
@Mixin(State.class)
public abstract class StateCodecCurvedCutMixin {
    @SuppressWarnings({"unchecked", "rawtypes"})
    @Inject(method = "createCodec", at = @At("RETURN"), cancellable = true)
    private static void station_announcer$legacyCurvedCut(Codec owner, Function toState, CallbackInfoReturnable<Codec> cir) {
        Codec inner = cir.getReturnValue();
        cir.setReturnValue(new Codec<Object>() {
            @Override
            public <T> DataResult<Pair<Object, T>> decode(DynamicOps<T> ops, T input) {
                return inner.decode(ops, LegacyStates.rewrite(ops, CurvedCut.rewriteLegacy(ops, input)));
            }

            @Override
            public <T> DataResult<T> encode(Object input, DynamicOps<T> ops, T prefix) {
                return inner.encode(input, ops, prefix);
            }

            @Override
            public String toString() {
                return inner.toString();
            }
        });
    }
}
