package com.stationannouncer;

import com.mojang.serialization.Dynamic;
import com.mojang.serialization.DynamicOps;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Converts saved block states whose properties changed meaning, as they load,
 * so placed blocks keep their exact look (the curved edge's cut has its own,
 * {@link com.stationannouncer.mtr.CurvedCut#rewriteLegacy}). Called from the
 * block-state codec (chunk palettes) and NbtHelper.toBlockState (structures,
 * falling blocks); every other state costs one map lookup.
 *
 * <p>Only properties that changed MEANING need an entry here. A property that
 * was simply dropped (nothing drew it) needs none: the codec ignores names a
 * block no longer has.</p>
 */
public final class LegacyStates {
    /** Block id → rewrite of its saved properties (return the same map when nothing changes). */
    private static final Map<String, UnaryOperator<Map<String, String>>> REWRITES = new HashMap<>();

    static {
        REWRITES.put("station_announcer:material_mixed_slab", LegacyStates::mixedSlab);
        // EdgeRunBlock courses with an inner-corner return (every one but the two doorways)
        for (String id : new String[]{"el_railing", "el_railing_sign", "el_wall", "el_wall_glass", "el_wall_sign",
                "el_wall_cream", "el_wall_green", "el_wall_window", "esi_railing", "esi_wall", "esi_wall_glass",
                "esi_wall_mesh", "esi_wall_steel", "esi_wall_art_glass"}) {
            REWRITES.put("station_announcer:" + id, LegacyStates::edgeRunInner);
        }
        for (String id : new String[]{"ramp_handrail_standing", "ramp_handrail_wall", "ramp_handrail_double",
                "ramp_handrail_floating", "ramp_railing_glass", "ramp_railing_pickets"}) {
            REWRITES.put("station_announcer:" + id, LegacyStates::rampRail);
        }
    }

    private LegacyStates() {
    }

    /**
     * Mixed slab (2026-10-29): FACING (the side the second half is on) became
     * positive-only. A second half down / north / west is the mirror split with
     * the two slots swapped.
     */
    private static Map<String, String> mixedSlab(Map<String, String> props) {
        String facing = props.get("facing");
        String opposite = switch (facing == null ? "" : facing) {
            case "down" -> "up";
            case "north" -> "south";
            case "west" -> "east";
            default -> null;
        };
        if (opposite == null) {
            return props;
        }
        Map<String, String> out = new HashMap<>(props);
        out.put("facing", opposite);
        swap(out, "mat_hi", "top_hi");
        swap(out, "mat_lo", "top_lo");
        return out;
    }

    /**
     * El / ESI wall and railing courses (2026-10-29): the two booleans
     * {@code inner_left} / {@code inner_right} (never both true) became one
     * {@code inner} = none | left | right.
     */
    private static Map<String, String> edgeRunInner(Map<String, String> props) {
        String left = props.get("inner_left");
        String right = props.get("inner_right");
        if (left == null && right == null) {
            return props;
        }
        Map<String, String> out = new HashMap<>(props);
        out.remove("inner_left");
        out.remove("inner_right");
        out.put("inner", "true".equals(left) ? "left" : "true".equals(right) ? "right" : "none");
        return out;
    }

    /**
     * Ramp rails (2026-10-29): {@code mode} (floor|on|beside) + {@code seg} (0..12)
     * became one {@code at} = floor | on_N | beside_N (a floor rail's segment was
     * always 0).
     */
    private static Map<String, String> rampRail(Map<String, String> props) {
        String mode = props.get("mode");
        if (mode == null) {
            return props;
        }
        Map<String, String> out = new HashMap<>(props);
        String seg = out.remove("seg");
        out.remove("mode");
        out.put("at", "on".equals(mode) || "beside".equals(mode) ? mode + "_" + (seg == null ? "0" : seg) : "floor");
        return out;
    }

    private static void swap(Map<String, String> map, String a, String b) {
        String va = map.getOrDefault(a, "0");
        String vb = map.getOrDefault(b, "0");
        map.put(a, vb);
        map.put(b, va);
    }

    /** A saved state ({@code {Name, Properties}}) in any format; untouched unless its block has a rewrite. */
    public static <T> T rewrite(DynamicOps<T> ops, T input) {
        try {
            Dynamic<T> dynamic = new Dynamic<>(ops, input);
            Optional<String> name = dynamic.get("Name").asString().result();
            UnaryOperator<Map<String, String>> rewrite = name.map(REWRITES::get).orElse(null);
            if (rewrite == null) {
                return input;
            }
            Dynamic<T> props = dynamic.get("Properties").orElseEmptyMap();
            Map<String, String> before = new HashMap<>();
            props.getMapValues().result().ifPresent(values -> values.forEach((k, v) ->
                    k.asString().result().ifPresent(key -> v.asString().result().ifPresent(value -> before.put(key, value)))));
            Map<String, String> after = rewrite.apply(before);
            if (after == before) {
                return input;
            }
            Dynamic<T> out = props.emptyMap();
            for (Map.Entry<String, String> e : after.entrySet()) {
                out = out.set(e.getKey(), out.createString(e.getValue()));
            }
            return dynamic.set("Properties", out).getValue();
        } catch (RuntimeException e) {
            return input;
        }
    }

    /** NbtHelper.toBlockState's path: the same rewrite on a compound (copied, never modified in place). */
    public static NbtCompound rewrite(NbtCompound nbt) {
        if (nbt == null || !nbt.contains("Name", NbtElement.STRING_TYPE)) {
            return nbt;
        }
        UnaryOperator<Map<String, String>> rewrite = REWRITES.get(nbt.getString("Name"));
        if (rewrite == null) {
            return nbt;
        }
        NbtCompound props = nbt.getCompound("Properties");
        Map<String, String> before = new HashMap<>();
        for (String key : props.getKeys()) {
            before.put(key, props.getString(key));
        }
        Map<String, String> after = rewrite.apply(before);
        if (after == before) {
            return nbt;
        }
        NbtCompound copy = nbt.copy();
        NbtCompound p = new NbtCompound();
        after.forEach(p::putString);
        copy.put("Properties", p);
        return copy;
    }
}
