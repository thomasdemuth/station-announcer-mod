package com.stationannouncer.client.mtraddon;

import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import java.util.Map;

/**
 * Client mirror of the server's route kinds (APM, bus), replaced wholesale by the
 * {@code addon_route_kinds} S2C packet (join + after every change), cleared on
 * disconnect. Read by the route screen's Type row.
 */
@Environment(EnvType.CLIENT)
public final class ClientRouteKinds {
    private static Map<Long, String> kinds = Map.of();

    private ClientRouteKinds() {
    }

    /** The route's kind id ("apm", "bus"), or "" for MTR's own route type. */
    public static String get(long routeId) {
        return kinds.getOrDefault(routeId, "");
    }

    static void replace(Map<Long, String> newKinds) {
        kinds = newKinds;
    }

    static void clear() {
        kinds = Map.of();
    }
}
