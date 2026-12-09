package com.stationannouncer.mtraddon.dispatch;

import org.mtr.libraries.com.google.gson.JsonArray;
import org.mtr.libraries.com.google.gson.JsonObject;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mtr.Wayfinding;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtSizeTracker;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.dimension.DimensionType;

/**
 * Streets and named areas for Map+, gathered on the server thread and handed to the
 * simulator thread as immutable JSON (DispatchMapData adds {@code streets} and
 * {@code areas} to mapdata).
 *
 * <p>Sources, merged:
 * <ul>
 *   <li><b>City Builder Tools</b> (Thomas's city mod): its drawn roads (name, kind, lanes,
 *       waypoints → a smooth centreline), districts (name, type, outline) and cities.
 *       Read live through the mod's own {@code toNbt()} when it is loaded, else from its
 *       save file ({@code data/city_builder_tools.dat}). Soft: any failure = no streets.</li>
 *   <li>Our own named streets ({@link StreetStore}, the Street Namer tool).</li>
 *   <li>Roads the basemap scan detected come with the terrain tiles, not from here.</li>
 * </ul>
 * Refreshed every 10 s; a refresh is a few dozen reflective calls.
 */
public final class StreetData {
    private static final int REFRESH_TICKS = 200;
    /** CBT's own placeholder names ("Road", "Road 2", "Road Bridge", "Alley") name nothing. */
    private static final Pattern GENERIC = Pattern.compile(
            "(?i)^(road|road bridge|bridge|alley|street|avenue|lane|highway|parkway|viaduct)( \\d+)?$");
    /** City Builder Tools' automatic district names (CityPlanner.BASE_NAMES): a type, not a place. */
    private static final Pattern GENERIC_AREA = Pattern.compile(
            "(?i)^(station square|quarter|houses|downtown|midtown|rowhouses|suburb|industrial park|park|cemetery|golf club"
                    + "|greenbelt|farm|rail yard|civic block|hospital|public works|district)( \\d+)?$");
    /** A trailing duplicate counter ("5th Street 2" is the second piece of 5th Street). */
    private static final Pattern COUNTER = Pattern.compile("\\s+\\d+$");

    private record Snapshot(JsonArray streets, JsonArray areas) {
    }

    private static volatile Map<String, Snapshot> byDim = Map.of();
    private static int countdown;

    private StreetData() {
    }

    /** Server tick (AddonInit): refresh now and then. */
    public static void tick(MinecraftServer server) {
        if (--countdown > 0) {
            return;
        }
        countdown = REFRESH_TICKS;
        Map<String, Snapshot> next = new HashMap<>();
        for (ServerWorld world : server.getWorlds()) {
            try {
                JsonArray streets = new JsonArray();
                JsonArray areas = new JsonArray();
                readCityBuilder(world, streets, areas);
                StreetStore.appendJson(Wayfinding.mtrDim(world), streets);
                if (!streets.isEmpty() || !areas.isEmpty()) {
                    next.put(Wayfinding.mtrDim(world), new Snapshot(streets, areas));
                }
            } catch (Throwable throwable) {
                StationAnnouncer.LOGGER.warn("Map+ streets: {} skipped ({})", world.getRegistryKey().getValue(), throwable.toString());
            }
        }
        byDim = next;
    }

    /** Rebuild on the next server tick (the old copy keeps serving until then). */
    public static void clear() {
        countdown = 0;
    }

    /** Simulator thread: this world's streets (never null). */
    public static JsonArray streets(String mtrDim) {
        Snapshot snapshot = byDim.get(mtrDim);
        return snapshot == null ? new JsonArray() : snapshot.streets.deepCopy();
    }

    /** Simulator thread: this world's districts and cities (never null). */
    public static JsonArray areas(String mtrDim) {
        Snapshot snapshot = byDim.get(mtrDim);
        return snapshot == null ? new JsonArray() : snapshot.areas.deepCopy();
    }

    /** A road's name for the map: "" for CBT's placeholders, the counter dropped. */
    static String displayName(String raw) {
        String name = raw == null ? "" : raw.trim();
        if (name.isEmpty() || GENERIC.matcher(name).matches()) {
            return "";
        }
        return COUNTER.matcher(name).replaceFirst("");
    }

    // ------------------------------------------------------------ City Builder Tools

    private static void readCityBuilder(ServerWorld world, JsonArray streets, JsonArray areas) {
        List<NbtCompound> roads = new ArrayList<>(), districts = new ArrayList<>(), cities = new ArrayList<>();
        if (!readLive(world, roads, districts, cities)) {
            readFile(world, roads, districts, cities);
        }
        for (NbtCompound road : roads) {
            JsonObject json = roadJson(road);
            if (json != null) {
                streets.add(json);
            }
        }
        for (NbtCompound district : districts) {
            JsonObject json = polygonArea(district, "district", "cbt:d" + district.getLong("id"));
            if (json != null) {
                json.addProperty("type", district.getString("type"));
                areas.add(json);
            }
        }
        for (NbtCompound city : cities) {
            JsonArray parts = new JsonArray();
            for (NbtElement element : city.getList("parts", NbtElement.COMPOUND_TYPE)) {
                JsonArray poly = polygon(((NbtCompound) element).getCompound("region"));
                if (poly != null) {
                    parts.add(poly);
                }
            }
            String name = city.getString("name").trim();
            if (name.isEmpty() || parts.isEmpty()) {
                continue;
            }
            JsonObject json = new JsonObject();
            json.addProperty("id", "cbt:c" + city.getLong("id"));
            json.addProperty("kind", "city");
            json.addProperty("name", name);
            json.add("polys", parts);
            json.addProperty("src", "cbt");
            areas.add(json);
        }
    }

    /** The loaded mod's own data, through its public API; false when it is not there. */
    private static boolean readLive(ServerWorld world, List<NbtCompound> roads, List<NbtCompound> districts, List<NbtCompound> cities) {
        if (!net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("city_builder_tools")) {
            return false;
        }
        try {
            Class<?> type = Class.forName("com.citybuilder.data.CityData");
            Object data = type.getMethod("get", ServerWorld.class).invoke(null, world);
            collect(type, data, "roads", roads);
            collect(type, data, "districts", districts);
            collect(type, data, "cityList", cities);
            return true;
        } catch (Throwable throwable) {
            StationAnnouncer.LOGGER.debug("Map+ streets: City Builder Tools API not readable ({})", throwable.toString());
            return false;
        }
    }

    private static void collect(Class<?> type, Object data, String getter, List<NbtCompound> out) throws Exception {
        Object result = type.getMethod(getter).invoke(data);
        if (!(result instanceof Collection<?> items)) {
            return;
        }
        for (Object item : items) {
            Method toNbt = item.getClass().getMethod("toNbt");
            Object nbt = toNbt.invoke(item);
            if (nbt instanceof NbtCompound compound) {
                out.add(compound);
            }
        }
    }

    /** The mod is not loaded (or its API moved): its save file, if the world has one. */
    private static void readFile(ServerWorld world, List<NbtCompound> roads, List<NbtCompound> districts, List<NbtCompound> cities) {
        try {
            Path root = world.getServer().getSavePath(WorldSavePath.ROOT);
            Path file = DimensionType.getSaveDirectory(world.getRegistryKey(), root).resolve("data").resolve("city_builder_tools.dat");
            if (!Files.isRegularFile(file)) {
                return;
            }
            NbtCompound top = NbtIo.readCompressed(file, NbtSizeTracker.ofUnlimitedBytes());
            NbtCompound data = top.contains("data", NbtElement.COMPOUND_TYPE) ? top.getCompound("data") : top;
            for (NbtElement element : data.getList("roads", NbtElement.COMPOUND_TYPE)) roads.add((NbtCompound) element);
            for (NbtElement element : data.getList("districts", NbtElement.COMPOUND_TYPE)) districts.add((NbtCompound) element);
            for (NbtElement element : data.getList("cities", NbtElement.COMPOUND_TYPE)) cities.add((NbtCompound) element);
        } catch (Throwable throwable) {
            StationAnnouncer.LOGGER.debug("Map+ streets: City Builder Tools file not readable ({})", throwable.toString());
        }
    }

    private static JsonObject roadJson(NbtCompound road) {
        NbtList waypoints = road.getList("waypoints", NbtElement.COMPOUND_TYPE);
        if (waypoints.size() < 2) {
            return null;
        }
        List<double[]> points = new ArrayList<>();
        List<Boolean> sharp = new ArrayList<>();
        for (NbtElement element : waypoints) {
            NbtCompound waypoint = (NbtCompound) element;
            BlockPos pos = BlockPos.fromLong(waypoint.getLong("pos"));
            points.add(new double[] {pos.getX() + 0.5, pos.getZ() + 0.5});
            sharp.add(waypoint.getBoolean("sharp"));
        }
        NbtCompound style = road.getCompound("style");
        String kind = style.contains("kind") ? style.getString("kind").toLowerCase(Locale.ROOT) : "street";
        int lanes = style.contains("lanes") ? style.getInt("lanes") : 2;
        JsonObject json = new JsonObject();
        json.addProperty("id", "cbt:" + road.getLong("id"));
        String raw = road.getString("name");
        json.addProperty("rawName", raw);
        json.addProperty("name", displayName(raw));
        json.addProperty("kind", kind.isEmpty() ? "street" : kind);
        json.addProperty("lanes", lanes);
        json.addProperty("median", style.getBoolean("hasMedian"));
        json.add("pts", StreetGeometry.toJson(StreetGeometry.spline(points, sharp, 4.0)));
        json.addProperty("src", "cbt");
        return json;
    }

    private static JsonObject polygonArea(NbtCompound area, String kind, String id) {
        JsonArray poly = polygon(area.getCompound("polygon"));
        String name = area.getString("name").trim();
        if (poly == null || name.isEmpty()) {
            return null;
        }
        JsonObject json = new JsonObject();
        json.addProperty("id", id);
        json.addProperty("kind", kind);
        json.addProperty("rawName", name);
        json.addProperty("name", GENERIC_AREA.matcher(name).matches() ? "" : COUNTER.matcher(name).replaceFirst(""));
        JsonArray polys = new JsonArray();
        polys.add(poly);
        json.add("polys", polys);
        json.addProperty("src", "cbt");
        return json;
    }

    private static JsonArray polygon(NbtCompound polygon) {
        int[] xs = polygon.getIntArray("xs"), zs = polygon.getIntArray("zs");
        if (xs.length < 3 || xs.length != zs.length) {
            return null;
        }
        JsonArray out = new JsonArray(xs.length);
        for (int i = 0; i < xs.length; i++) {
            JsonArray point = new JsonArray(2);
            point.add(xs[i]);
            point.add(zs[i]);
            out.add(point);
        }
        return out;
    }
}
