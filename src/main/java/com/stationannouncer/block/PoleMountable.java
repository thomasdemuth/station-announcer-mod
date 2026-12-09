package com.stationannouncer.block;

/**
 * A block that clamps onto an upright pole: clicking the SIDE of a vertical
 * {@link PoleBlock} with its item replaces that pole segment with the block,
 * which then draws the pole through its own cell (signals, car-stop markers).
 * Clicking the pole's top or bottom still places it above or below as usual.
 */
public interface PoleMountable {
}
