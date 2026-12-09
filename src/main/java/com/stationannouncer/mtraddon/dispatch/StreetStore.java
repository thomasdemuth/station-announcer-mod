package com.stationannouncer.mtraddon.dispatch;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.stationannouncer.StationAnnouncer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.WorldSavePath;

/**
 * Streets named by hand with the Street Namer (roads built without City Builder Tools):
 * {@code <save>/station-announcer-addon/streets.json}. Server thread writes; the map
 * reads a copy through {@link StreetData}.
 */
public final class StreetStore {
    public static final int MAX_NAME = 64;
    public static final int MAX_POINTS = 128;
    /** Kinds the map draws differently, widest first. */
    public static final List<String> KINDS = List.of("avenue", "street", "parkway", "highway", "alley", "path");

    /** One street: the points clicked along it (XZ), its name, kind and world. */
    public record Street(String id, String name, String kind, String mtrDim, List<double[]> points) {
    }

    private static final Object LOCK = new Object();
    private static final Map<String, Street> STREETS = new LinkedHashMap<>();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static Path path;
    private static boolean dirty;
    private static int saveCountdown;

    private StreetStore() {
    }

    public static String normaliseKind(String kind) {
        String id = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
        return KINDS.contains(id) ? id : "street";
    }

    public static List<Street> streets() {
        synchronized (LOCK) {
            return new ArrayList<>(STREETS.values());
        }
    }

    public static Street get(String id) {
        synchronized (LOCK) {
            return STREETS.get(id);
        }
    }

    public static String newId() {
        synchronized (LOCK) {
            String id;
            do {
                id = "s" + Long.toString(System.nanoTime() & 0xFFFFFFFFFFL, 36);
            } while (STREETS.containsKey(id));
            return id;
        }
    }

    public static void put(Street street) {
        synchronized (LOCK) {
            STREETS.put(street.id(), street);
            dirty = true;
        }
        StreetData.clear();
    }

    public static Street remove(String id) {
        Street removed;
        synchronized (LOCK) {
            removed = STREETS.remove(id);
            dirty |= removed != null;
        }
        StreetData.clear();
        return removed;
    }

    /** The streets of one world as map JSON (smoothed centrelines), appended to {@code out}. */
    static void appendJson(String mtrDim, org.mtr.libraries.com.google.gson.JsonArray out) {
        for (Street street : streets()) {
            if (!street.mtrDim().equals(mtrDim) || street.points().size() < 2) {
                continue;
            }
            org.mtr.libraries.com.google.gson.JsonObject json = new org.mtr.libraries.com.google.gson.JsonObject();
            json.addProperty("id", "sa:" + street.id());
            json.addProperty("rawName", street.name());
            json.addProperty("name", street.name());
            json.addProperty("kind", street.kind());
            json.addProperty("lanes", "avenue".equals(street.kind()) || "parkway".equals(street.kind()) || "highway".equals(street.kind()) ? 4 : 2);
            json.add("pts", StreetGeometry.toJson(StreetGeometry.spline(street.points(), null, 4.0)));
            json.addProperty("src", "named");
            out.add(json);
        }
    }

    // ------------------------------------------------------------------ persistence

    public static void load(MinecraftServer server) {
        Path file = server.getSavePath(WorldSavePath.ROOT).resolve("station-announcer-addon").resolve("streets.json").normalize();
        synchronized (LOCK) {
            path = file;
            STREETS.clear();
            dirty = false;
            try {
                if (Files.exists(file)) {
                    JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
                    JsonArray list = root.getAsJsonArray("streets");
                    if (list != null) {
                        for (JsonElement element : list) {
                            Street street = read(element.getAsJsonObject());
                            if (street != null) {
                                STREETS.put(street.id(), street);
                            }
                        }
                    }
                }
            } catch (Exception e) {
                StationAnnouncer.LOGGER.warn("Could not read {}", file, e);
            }
        }
        StreetData.clear();
    }

    private static Street read(JsonObject json) {
        try {
            List<double[]> points = new ArrayList<>();
            for (JsonElement element : json.getAsJsonArray("points")) {
                JsonArray p = element.getAsJsonArray();
                points.add(new double[] {p.get(0).getAsDouble(), p.get(1).getAsDouble()});
            }
            return new Street(json.get("id").getAsString(), json.get("name").getAsString(),
                    normaliseKind(json.has("kind") ? json.get("kind").getAsString() : ""),
                    json.has("mtrDim") ? json.get("mtrDim").getAsString() : "minecraft/overworld", points);
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Skipping a malformed street ({})", e.toString());
            return null;
        }
    }

    /** Server tick: write within ~5 s of a change. */
    public static void tick() {
        if (--saveCountdown > 0) {
            return;
        }
        saveCountdown = 100;
        String json;
        Path file;
        synchronized (LOCK) {
            if (!dirty || path == null) {
                return;
            }
            dirty = false;
            file = path;
            JsonArray list = new JsonArray();
            for (Street street : STREETS.values()) {
                JsonObject o = new JsonObject();
                o.addProperty("id", street.id());
                o.addProperty("name", street.name());
                o.addProperty("kind", street.kind());
                o.addProperty("mtrDim", street.mtrDim());
                JsonArray points = new JsonArray();
                for (double[] p : street.points()) {
                    JsonArray q = new JsonArray(2);
                    q.add(p[0]);
                    q.add(p[1]);
                    points.add(q);
                }
                o.add("points", points);
                list.add(o);
            }
            JsonObject root = new JsonObject();
            root.addProperty("version", 1);
            root.add("streets", list);
            json = GSON.toJson(root);
        }
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, json);
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not save {}", file, e);
        }
    }

    public static void unload() {
        saveCountdown = 0;
        tick();
        synchronized (LOCK) {
            STREETS.clear();
            path = null;
        }
        StreetData.clear();
    }
}
