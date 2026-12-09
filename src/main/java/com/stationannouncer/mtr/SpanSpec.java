package com.stationannouncer.mtr;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;

import java.util.Locale;

/**
 * A span tool's settings (see its {@link SpanKind} for what there is), kept
 * in the held item's NBT under {@link SpanKind#nbtKey}. Values are ints: a
 * number, 0/1 for a switch, the option index for a choice.
 */
public final class SpanSpec {
    public final SpanKind kind;
    private final int[] values;
    private final String[] materials;
    /** Which material a sneak-click on a block replaces. */
    public int pickTarget;

    public SpanSpec(SpanKind kind) {
        this.kind = kind;
        values = new int[kind.fields.size()];
        for (SpanKind.Field f : kind.fields) {
            values[f.index] = f.def;
        }
        materials = new String[kind.slots.size()];
        for (int i = 0; i < materials.length; i++) {
            materials[i] = kind.slots.get(i).def();
        }
    }

    public int i(SpanKind.Field f) {
        return values[f.index];
    }

    public boolean on(SpanKind.Field f) {
        return values[f.index] != 0;
    }

    public SpanSpec set(SpanKind.Field f, int value) {
        values[f.index] = Math.max(f.min, Math.min(f.max, value));
        return this;
    }

    public SpanSpec set(SpanKind.Field f, boolean value) {
        return set(f, value ? 1 : 0);
    }

    public String material(int slot) {
        return materials[slot];
    }

    public SpanSpec material(int slot, String value) {
        materials[slot] = value == null ? "" : value;
        return this;
    }

    /** Every slot the same block (presets start from this). */
    public SpanSpec allMaterials(String value) {
        java.util.Arrays.fill(materials, value);
        return this;
    }

    public void clamp() {
        for (SpanKind.Field f : kind.fields) {
            values[f.index] = Math.max(f.min, Math.min(f.max, values[f.index]));
        }
        pickTarget = Math.max(0, Math.min(materials.length - 1, pickTarget));
        for (int i = 0; i < materials.length; i++) {
            if (materials[i] == null) {
                materials[i] = "";
            }
        }
    }

    /**
     * A setting by name, as typed in {@code /<tool> set}: a number, true/false,
     * an option's name (spaces and case ignored) — or {@code mat_<slot>} for a block.
     */
    public boolean setByName(String key, String value) {
        String k = key.toLowerCase(Locale.ROOT);
        if (k.startsWith("mat_")) {
            int slot = kind.slotIndex(k.substring(4));
            if (slot < 0) {
                return false;
            }
            materials[slot] = "off".equalsIgnoreCase(value) ? "" : value;
            return true;
        }
        SpanKind.Field f = kind.field(k);
        if (f == null) {
            return false;
        }
        String v = value.trim();
        try {
            switch (f.type) {
                case BOOL -> {
                    if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false") && !v.equals("0") && !v.equals("1")) {
                        return false;
                    }
                    set(f, v.equalsIgnoreCase("true") || v.equals("1"));
                }
                case CHOICE -> {
                    int found = -1;
                    for (int i = 0; i < f.options.length; i++) {
                        if (norm(f.options[i]).equals(norm(v))) {
                            found = i;
                        }
                    }
                    if (found < 0) {
                        found = Integer.parseInt(v);
                        if (found < 0 || found >= f.options.length) {
                            return false;
                        }
                    }
                    set(f, found);
                }
                default -> set(f, Integer.parseInt(v));
            }
        } catch (NumberFormatException e) {
            return false;
        }
        return true;
    }

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    public SpanSpec copy() {
        SpanSpec s = new SpanSpec(kind);
        System.arraycopy(values, 0, s.values, 0, values.length);
        System.arraycopy(materials, 0, s.materials, 0, materials.length);
        s.pickTarget = pickTarget;
        return s;
    }

    /** A preset's design, keeping this tool's pick settings (trims, track selection). */
    public void applyPreset(SpanKind.Preset preset) {
        SpanSpec fresh = new SpanSpec(kind);
        preset.apply().accept(fresh);
        fresh.clamp();
        for (SpanKind.Field f : kind.fields) {
            if (!f.keep) {
                values[f.index] = fresh.values[f.index];
            }
        }
        System.arraycopy(fresh.materials, 0, materials, 0, materials.length);
    }

    /** Everything that changes the plan, as text (the previews' cache key). */
    public String signature() {
        return java.util.Arrays.toString(values) + java.util.Arrays.toString(materials);
    }

    // ------------------------------------------------------------------- NBT

    public NbtCompound toNbt() {
        NbtCompound n = new NbtCompound();
        for (SpanKind.Field f : kind.fields) {
            n.putInt(f.key, values[f.index]);
        }
        NbtCompound m = new NbtCompound();
        for (int i = 0; i < materials.length; i++) {
            m.putString(kind.slots.get(i).key(), materials[i]);
        }
        n.put("Materials", m);
        n.putInt("Pick", pickTarget);
        return n;
    }

    public static SpanSpec fromNbt(SpanKind kind, NbtCompound n) {
        SpanSpec s = new SpanSpec(kind);
        if (n == null) {
            return s;
        }
        for (SpanKind.Field f : kind.fields) {
            if (n.contains(f.key)) {
                s.values[f.index] = n.getInt(f.key);
            }
        }
        if (n.contains("Materials")) {
            NbtCompound m = n.getCompound("Materials");
            for (int i = 0; i < s.materials.length; i++) {
                String key = kind.slots.get(i).key();
                if (m.contains(key)) {
                    s.materials[i] = m.getString(key);
                }
            }
        }
        s.pickTarget = n.getInt("Pick");
        s.clamp();
        return s;
    }

    public static SpanSpec read(SpanKind kind, ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return fromNbt(kind, nbt != null && nbt.contains(kind.nbtKey) ? nbt.getCompound(kind.nbtKey) : null);
    }

    public void write(ItemStack stack) {
        clamp();
        stack.getOrCreateNbt().put(kind.nbtKey, toNbt());
    }
}
