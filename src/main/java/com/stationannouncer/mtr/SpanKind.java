package com.stationannouncer.mtr;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * One span tool (Truss Bridge Creator, Suspension Bridge Creator): its
 * settings, material slots, presets and engine, as DATA — so one spec class,
 * one item class, one panel, one command and one set of packets serve every
 * tool. Pure Java (the engines run offline).
 */
public final class SpanKind {
    public enum Type {
        INT, BOOL, CHOICE
    }

    /** One setting. */
    public static final class Field {
        public final String key, label, group;
        public final Type type;
        public final int min, max, def;
        public final String[] options;
        public int index;
        /** Shown in the panel only when this holds (null = always). */
        public Predicate<SpanSpec> visible;
        /** Belongs to the pick, not the design: presets leave it alone. */
        public boolean keep;

        Field(String key, String label, String group, Type type, int min, int max, int def, String[] options) {
            this.key = key;
            this.label = label;
            this.group = group;
            this.type = type;
            this.min = min;
            this.max = max;
            this.def = def;
            this.options = options;
        }

        public Field when(Predicate<SpanSpec> visible) {
            this.visible = visible;
            return this;
        }

        Field keep() {
            keep = true;
            return this;
        }
    }

    /** One material slot. */
    public record Slot(String key, String label, String def, boolean required) {
    }

    public record Preset(String name, Consumer<SpanSpec> apply) {
    }

    public interface Engine {
        SpanCore.Plan plan(SpanCore.Terrain terrain, SweepGeometry.PathFn path, double trackMin, double trackMax,
                           SpanSpec spec, boolean[] slotOn);
    }

    /** "truss" / "suspension": packet tag, undo slot, dev-hook prefix. */
    public final String id;
    /** Item id path and the lang key's last part. */
    public final String itemId;
    public final String title;
    public final String command;
    /** Key of the settings in the item's NBT. */
    public final String nbtKey;
    /** What a pick is called in messages ("Truss bridge"). */
    public final String noun;
    /** Length of the panel's test valley. */
    public final int testLength;
    public final List<Field> fields = new ArrayList<>();
    public final List<Slot> slots = new ArrayList<>();
    public final List<Preset> presets = new ArrayList<>();
    public Engine engine;

    // the settings every span tool has
    public final Field sideGap, clearance, trimStart, trimEnd, trackMode, trackReach;

    public SpanKind(String id, String itemId, String title, String command, String nbtKey, String noun, int testLength) {
        this.id = id;
        this.itemId = itemId;
        this.title = title;
        this.command = command;
        this.nbtKey = nbtKey;
        this.noun = noun;
        this.testLength = testLength;
        sideGap = new Field("gap", "Gap beside tracks", "Shape", Type.INT, 2, 12, 3, null);
        clearance = new Field("clearance", "Train clearance", "Shape", Type.INT, 4, 16, 7, null);
        trimStart = new Field("trimstart", "Trim first node", "Span", Type.INT, 0, 512, 0, null).keep();
        trimEnd = new Field("trimend", "Trim second node", "Span", Type.INT, 0, 512, 0, null).keep();
        trackMode = new Field("tracks", "Tracks", "Span", Type.CHOICE, 0, 1, 0, new String[]{"Auto", "Clicked only"}).keep();
        trackReach = new Field("reach", "Track reach", "Span", Type.INT, BridgeLimits.MIN_REACH, BridgeLimits.MAX_REACH, 8, null).keep();
    }

    public Field add(Field f) {
        f.index = fields.size();
        fields.add(f);
        return f;
    }

    public Field integer(String key, String label, String group, int min, int max, int def) {
        return add(new Field(key, label, group, Type.INT, min, max, def, null));
    }

    public Field bool(String key, String label, String group, boolean def) {
        return add(new Field(key, label, group, Type.BOOL, 0, 1, def ? 1 : 0, null));
    }

    public Field choice(String key, String label, String group, int def, String... options) {
        return add(new Field(key, label, group, Type.CHOICE, 0, options.length - 1, def, options));
    }

    public int slot(String key, String label, String def, boolean required) {
        slots.add(new Slot(key, label, def, required));
        return slots.size() - 1;
    }

    public void preset(String name, Consumer<SpanSpec> apply) {
        presets.add(new Preset(name, apply));
    }

    public Field field(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        for (Field f : fields) {
            if (f.key.equals(k)) {
                return f;
            }
        }
        return null;
    }

    public int slotIndex(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        for (int i = 0; i < slots.size(); i++) {
            if (slots.get(i).key().equals(k)) {
                return i;
            }
        }
        return -1;
    }

    /** The track-reach limits (the Bridge Creator's, repeated here to keep this class free of Minecraft types). */
    static final class BridgeLimits {
        static final int MIN_REACH = 2, MAX_REACH = 16;

        private BridgeLimits() {
        }
    }
}
