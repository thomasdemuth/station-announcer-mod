package com.stationannouncer.mtraddon;

import java.util.Locale;

/**
 * Route kinds MTR has no route type for: an automated people mover and a bus. A route
 * marked with one keeps its MTR route type (NORMAL) and is shown specially on Map+
 * (the web map reads it as the route's {@code routeType}). Stored per route id in
 * {@link AddonStore}, synced to clients for the route screen.
 */
public final class RouteKinds {
    public static final String APM = "apm";
    public static final String BUS = "bus";
    public static final int MAX_LENGTH = 16;

    private RouteKinds() {
    }

    /** A known kind id, or "" for anything else (MTR's own route type applies). */
    public static String normalise(String kind) {
        String id = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        return APM.equals(id) || BUS.equals(id) ? id : "";
    }
}
