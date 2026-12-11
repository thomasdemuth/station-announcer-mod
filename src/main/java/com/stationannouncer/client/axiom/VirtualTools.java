package com.stationannouncer.client.axiom;

import java.util.function.IntSupplier;

/**
 * A tool of ours "held" without being in the hand: picked in Axiom's builder-tool slot (the slot
 * left of the hotbar). The tools' overlays ask here as well as looking at the hand. No Axiom types:
 * {@link AxiomMenu} fills {@link #ACTIVE} in when Axiom is installed.
 */
public final class VirtualTools {
    public static final int NONE = 0;
    public static final int SHAPE_WAND = 1;
    public static final int NUDGE = 2;

    public static IntSupplier ACTIVE = () -> NONE;

    private VirtualTools() {
    }

    public static boolean shapeWand() {
        return ACTIVE.getAsInt() == SHAPE_WAND;
    }

    public static boolean nudge() {
        return ACTIVE.getAsInt() == NUDGE;
    }
}
