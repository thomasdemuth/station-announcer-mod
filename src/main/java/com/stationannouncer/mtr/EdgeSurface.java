package com.stationannouncer.mtr;

import net.minecraft.util.StringIdentifiable;

/**
 * The curved platform edge's {@code surface} values 0..39 (see
 * {@link CurvedPlatformEdgeBlock#SURFACE}), as an ENUM rather than an int
 * property, for boot time: Minecraft indexes every state by a map whose hash is
 * the sum of its property values' hashes, and with only small integers those
 * sums pile up in a few hundred buckets — 43,520 states took 14 s to build.
 * Enum constants hash by identity, so the sums spread out. Saved names are the
 * plain numbers, exactly what an int property would write.
 */
public enum EdgeSurface implements StringIdentifiable {
    S0, S1, S2, S3, S4, S5, S6, S7, S8, S9, S10, S11, S12, S13, S14, S15, S16, S17, S18, S19,
    S20, S21, S22, S23, S24, S25, S26, S27, S28, S29, S30, S31, S32, S33, S34, S35, S36, S37, S38, S39;

    private static final EdgeSurface[] VALUES = values();

    public static EdgeSurface of(int value) {
        return VALUES[Math.max(0, Math.min(VALUES.length - 1, value))];
    }

    @Override
    public String asString() {
        return Integer.toString(ordinal());
    }
}
