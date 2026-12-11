package com.stationannouncer.mtr;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mtraddon.signal.PointsEngine;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.WorldSavePath;

import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Settings of switches that have no point machine block: throw time and which track goes first, set from the
 * brush orb drawn at every switch. Saved per world in {@code station-announcer-addon/switches.json}; kept applied
 * by touching {@link PointsEngine#touchSwitch} every second (server thread).
 */
public final class SwitchSettings {
    /** One switch: dimension, node, first exit end, settings ({@code -1} = server default / nearest train). */
    public static final class Entry {
        public String dimension;
        public long[] node;
        public long[] end;
        public int throwSeconds = -1;
        public int priority = -1;
        /** The branch that counts as straight for signals, -1 = the straightest. */
        public int normal = -1;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, Entry> ENTRIES = new ConcurrentHashMap<>();
    private static Path file;

    private SwitchSettings() {
    }

    private static String key(String dimension, long[] node, long[] end) {
        return dimension + "|" + node[0] + "," + node[1] + "," + node[2] + ">" + end[0] + "," + end[1] + "," + end[2];
    }

    public static void load(MinecraftServer server) {
        ENTRIES.clear();
        file = server.getSavePath(WorldSavePath.ROOT).resolve("station-announcer-addon").resolve("switches.json").normalize();
        if (!Files.isRegularFile(file)) {
            return;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            List<Entry> list = GSON.fromJson(reader, new TypeToken<List<Entry>>() { }.getType());
            if (list != null) {
                for (Entry entry : list) {
                    if (entry != null && entry.dimension != null && entry.node != null && entry.node.length == 3
                            && entry.end != null && entry.end.length == 3) {
                        ENTRIES.put(key(entry.dimension, entry.node, entry.end), entry);
                    }
                }
            }
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("[points] could not read {}", file, e);
        }
    }

    public static void clear() {
        ENTRIES.clear();
        file = null;
    }

    /** Stores (or, back at both defaults, forgets) one switch's settings and saves. */
    public static void set(String dimension, long[] node, long[] end, int throwSeconds, int priority, int normal) {
        String key = key(dimension, node, end);
        if (throwSeconds < 0 && priority < 0 && normal < 0) {
            ENTRIES.remove(key);
        } else {
            Entry entry = new Entry();
            entry.dimension = dimension;
            entry.node = node.clone();
            entry.end = end.clone();
            entry.throwSeconds = Math.min(throwSeconds, PointsEngine.MAX_THROW_SECONDS);
            entry.priority = Math.min(priority, PointsEngine.MAX_BRANCHES - 1);
            entry.normal = Math.min(normal, PointsEngine.MAX_BRANCHES - 1);
            ENTRIES.put(key, entry);
        }
        // Applied at once, so the reply to the player already shows them.
        PointsEngine.touchSwitch(dimension, node, end, throwSeconds, priority, normal);
        save();
    }

    /** Every second: keeps every saved switch's settings live in the engine. */
    public static void tick() {
        for (Entry entry : ENTRIES.values()) {
            PointsEngine.touchSwitch(entry.dimension, entry.node, entry.end, entry.throwSeconds, entry.priority, entry.normal);
        }
    }

    private static void save() {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Path temp = file.resolveSibling("switches.json.tmp");
            try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
                GSON.toJson(new ArrayList<>(ENTRIES.values()), writer);
            }
            Files.move(temp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("[points] could not save {}", file, e);
        }
    }
}
