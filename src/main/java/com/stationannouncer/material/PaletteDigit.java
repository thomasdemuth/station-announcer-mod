package com.stationannouncer.material;

import net.minecraft.util.StringIdentifiable;

/**
 * One octal digit of a {@link MaterialPalette} slot ({@code mat_hi}/{@code mat_lo},
 * the mixed slab's {@code top_hi}/{@code top_lo}), as an ENUM rather than an int
 * property, for boot time: Minecraft builds every block's states through a map
 * whose key hash is the sum of the property values' hashes, and small integers
 * (and booleans) make those sums pile up in a few buckets — the mixed slab's
 * 24,576 states took ~2 s of a server boot. Enum constants hash by identity, so
 * the sums spread out. Saved names are the plain digits, exactly what the int
 * property wrote, so old saves load unchanged (same trick as
 * {@link com.stationannouncer.mtr.EdgeSurface}).
 */
public enum PaletteDigit implements StringIdentifiable {
    D0, D1, D2, D3, D4, D5, D6, D7;

    private static final PaletteDigit[] VALUES = values();

    public static PaletteDigit of(int value) {
        return VALUES[Math.max(0, Math.min(VALUES.length - 1, value))];
    }

    @Override
    public String asString() {
        return Integer.toString(ordinal());
    }
}
