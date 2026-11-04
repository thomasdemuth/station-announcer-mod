package com.stationannouncer.mtr;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;

import java.util.List;

/**
 * The Arch Bridge Creator's settings, kept in the held item's NBT (key
 * {@link #KEY}). See {@link ArchBuilder} for what each one does to the shape.
 * Decisions (Thomas, 2026-10-30): ribs FOLLOW the curve either side of every
 * track, each foot drops to real ground at its end, three types.
 */
public final class ArchSpec {
    public static final String KEY = "Arch";

    public enum Type {
        /** Feet on the ground, arch rises through the deck and over the tracks (hangers in the middle, posts at the ends). */
        HALF_THROUGH("Half-through"),
        /** Feet at deck level, arch entirely over the tracks, tied by the deck girders. */
        THROUGH("Through"),
        /** Arch entirely under the deck, posts carry the deck. */
        DECK("Deck");

        public final String label;

        Type(String label) {
            this.label = label;
        }
    }

    public enum Rib {
        /** Two chords with zigzag lacing between them (the sketch). */
        BRACED("Braced"),
        /** One solid rib, the whole depth. */
        SOLID("Solid"),
        /** A single line, one block deep. */
        SINGLE("Single");

        public final String label;

        Rib(String label) {
            this.label = label;
        }
    }

    public enum Bracing {
        NONE("None"), STRUTS("Struts"), CROSS("Struts + X");

        public final String label;

        Bracing(String label) {
            this.label = label;
        }
    }

    public enum Deck {
        /** Nothing at deck level (the Bridge Creator builds the deck). */
        NONE("None"),
        /** A girder under each rib line (what the hangers/posts hold; the tie of a through arch). */
        GIRDERS("Girders"),
        /** Girders plus a floor between them. */
        FULL("Full deck");

        public final String label;

        Deck(String label) {
            this.label = label;
        }
    }

    public enum Slot {
        RIB("Rib"), LACING("Lacing"), HANGER("Hangers"), POST("Posts"), BRACING("Bracing"), GIRDER("Deck girder"),
        DECK("Deck floor"), FOOTING("Footings");

        public final String label;

        Slot(String label) {
            this.label = label;
        }
    }

    public enum TrackMode {
        /** The clicked track plus every parallel track of the line. */
        AUTO,
        /** Only the clicked track. */
        SINGLE
    }

    public static final int MAX_RISE = 64;
    public static final int MAX_DEPTH = 8;
    public static final int MAX_WIDTH = 3;
    public static final int MAX_GAP = 12;
    public static final int MAX_TRIM = 256;
    public static final int MIN_PANEL = 2, MAX_PANEL = 16;
    public static final int MAX_CLEARANCE = 16;

    public Type type = Type.HALF_THROUGH;
    public Rib rib = Rib.BRACED;
    /** Through / half-through: top of the rib at mid-span, blocks above the rail. Deck: blocks of gap under the deck girder. */
    public int rise = 18;
    /** Rib depth (chord to chord), blocks. */
    public int depth = 3;
    /** Rib thickness sideways, blocks. */
    public int width = 1;
    /** Blocks between the outermost rail and the rib's inner face. */
    public int sideGap = 3;
    /** Panel length (lacing, hangers, posts, struts), blocks. */
    public int panel = 5;
    /** Blocks above the rail kept free over the tracks (struts only above this). */
    public int clearance = 7;
    public boolean verticals;
    public Bracing bracing = Bracing.CROSS;
    public Deck deck = Deck.GIRDERS;
    public boolean hangers = true;
    public boolean footings = true;
    /** Blocks cut off the picked track at its first / last node (move the feet in). */
    public int trimStart;
    public int trimEnd;
    public TrackMode trackMode = TrackMode.AUTO;
    public int trackReach = 8;

    public String ribMaterial = "minecraft:polished_blackstone";
    public String lacing = "minecraft:polished_blackstone";
    public String hanger = "minecraft:chain";
    public String post = "minecraft:polished_blackstone";
    public String brace = "minecraft:polished_blackstone";
    public String girder = "minecraft:polished_blackstone";
    public String floor = "minecraft:smooth_stone";
    public String footing = "minecraft:stone_bricks";
    /** Which material a sneak-click on a block replaces. */
    public Slot pickTarget = Slot.RIB;

    public String material(Slot slot) {
        return switch (slot) {
            case RIB -> ribMaterial;
            case LACING -> lacing;
            case HANGER -> hanger;
            case POST -> post;
            case BRACING -> brace;
            case GIRDER -> girder;
            case DECK -> floor;
            case FOOTING -> footing;
        };
    }

    public void setMaterial(Slot slot, String value) {
        String v = value == null ? "" : value;
        switch (slot) {
            case RIB -> ribMaterial = v;
            case LACING -> lacing = v;
            case HANGER -> hanger = v;
            case POST -> post = v;
            case BRACING -> brace = v;
            case GIRDER -> girder = v;
            case DECK -> floor = v;
            case FOOTING -> footing = v;
        }
    }

    public void clamp() {
        if (type == null) type = Type.HALF_THROUGH;
        if (rib == null) rib = Rib.BRACED;
        if (bracing == null) bracing = Bracing.CROSS;
        if (deck == null) deck = Deck.GIRDERS;
        if (trackMode == null) trackMode = TrackMode.AUTO;
        if (pickTarget == null) pickTarget = Slot.RIB;
        rise = Math.max(0, Math.min(MAX_RISE, rise));
        depth = Math.max(2, Math.min(MAX_DEPTH, depth));
        width = Math.max(1, Math.min(MAX_WIDTH, width));
        sideGap = Math.max(2, Math.min(MAX_GAP, sideGap));
        panel = Math.max(MIN_PANEL, Math.min(MAX_PANEL, panel));
        clearance = Math.max(4, Math.min(MAX_CLEARANCE, clearance));
        trimStart = Math.max(0, Math.min(MAX_TRIM, trimStart));
        trimEnd = Math.max(0, Math.min(MAX_TRIM, trimEnd));
        trackReach = Math.max(BridgeSpec.MIN_REACH, Math.min(BridgeSpec.MAX_REACH, trackReach));
        for (Slot s : Slot.values()) {
            if (material(s) == null) setMaterial(s, "");
        }
    }

    public NbtCompound toNbt() {
        NbtCompound n = new NbtCompound();
        n.putString("Type", type.name());
        n.putString("Rib", rib.name());
        n.putInt("Rise", rise);
        n.putInt("Depth", depth);
        n.putInt("Width", width);
        n.putInt("SideGap", sideGap);
        n.putInt("Panel", panel);
        n.putInt("Clearance", clearance);
        n.putBoolean("Verticals", verticals);
        n.putString("Bracing", bracing.name());
        n.putString("Deck", deck.name());
        n.putBoolean("Hangers", hangers);
        n.putBoolean("Footings", footings);
        n.putInt("TrimStart", trimStart);
        n.putInt("TrimEnd", trimEnd);
        n.putString("TrackMode", trackMode.name());
        n.putInt("TrackReach", trackReach);
        NbtCompound m = new NbtCompound();
        for (Slot s : Slot.values()) {
            m.putString(s.name(), material(s));
        }
        n.put("Materials", m);
        n.putString("Pick", pickTarget.name());
        return n;
    }

    public static ArchSpec fromNbt(NbtCompound n) {
        ArchSpec s = new ArchSpec();
        if (n == null) {
            return s;
        }
        s.type = en(Type.class, n.getString("Type"), s.type);
        s.rib = en(Rib.class, n.getString("Rib"), s.rib);
        if (n.contains("Rise")) s.rise = n.getInt("Rise");
        if (n.contains("Depth")) s.depth = n.getInt("Depth");
        if (n.contains("Width")) s.width = n.getInt("Width");
        if (n.contains("SideGap")) s.sideGap = n.getInt("SideGap");
        if (n.contains("Panel")) s.panel = n.getInt("Panel");
        if (n.contains("Clearance")) s.clearance = n.getInt("Clearance");
        s.verticals = n.getBoolean("Verticals");
        s.bracing = en(Bracing.class, n.getString("Bracing"), s.bracing);
        s.deck = en(Deck.class, n.getString("Deck"), s.deck);
        if (n.contains("Hangers")) s.hangers = n.getBoolean("Hangers");
        if (n.contains("Footings")) s.footings = n.getBoolean("Footings");
        s.trimStart = n.getInt("TrimStart");
        s.trimEnd = n.getInt("TrimEnd");
        s.trackMode = en(TrackMode.class, n.getString("TrackMode"), s.trackMode);
        if (n.contains("TrackReach")) s.trackReach = n.getInt("TrackReach");
        if (n.contains("Materials")) {
            NbtCompound m = n.getCompound("Materials");
            for (Slot slot : Slot.values()) {
                if (m.contains(slot.name())) s.setMaterial(slot, m.getString(slot.name()));
            }
        }
        s.pickTarget = en(Slot.class, n.getString("Pick"), s.pickTarget);
        s.clamp();
        return s;
    }

    private static <E extends Enum<E>> E en(Class<E> type, String name, E fallback) {
        try {
            return name == null || name.isEmpty() ? fallback : Enum.valueOf(type, name);
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }

    public ArchSpec copy() {
        return fromNbt(toNbt());
    }

    public static ArchSpec read(ItemStack stack) {
        NbtCompound nbt = stack.getNbt();
        return fromNbt(nbt != null && nbt.contains(KEY) ? nbt.getCompound(KEY) : null);
    }

    public void write(ItemStack stack) {
        clamp();
        stack.getOrCreateNbt().put(KEY, toNbt());
    }

    // --------------------------------------------------------------- presets

    public record Preset(String name, ArchSpec spec) {
    }

    public static final List<Preset> PRESETS = List.of(
            new Preset("Black steel half-through", materials(base(Type.HALF_THROUGH, Rib.BRACED, 18, 3),
                    "minecraft:polished_blackstone", "minecraft:polished_blackstone", "minecraft:chain")),
            new Preset("Grey steel through arch", materials(base(Type.THROUGH, Rib.BRACED, 16, 3),
                    "minecraft:gray_concrete", "minecraft:gray_concrete", "minecraft:chain")),
            new Preset("Red steel half-through", materials(base(Type.HALF_THROUGH, Rib.BRACED, 20, 4),
                    "minecraft:red_concrete", "minecraft:red_terracotta", "minecraft:chain")),
            new Preset("Concrete deck arch", deckArch("minecraft:smooth_stone", "minecraft:smooth_stone")),
            new Preset("Stone deck arch", deckArch("minecraft:stone_bricks", "minecraft:stone_bricks")),
            new Preset("Slim tied arch", materials(base(Type.THROUGH, Rib.SINGLE, 12, 2),
                    "minecraft:white_concrete", "minecraft:white_concrete", "minecraft:iron_bars")));

    private static ArchSpec base(Type type, Rib rib, int rise, int depth) {
        ArchSpec s = new ArchSpec();
        s.type = type;
        s.rib = rib;
        s.rise = rise;
        s.depth = depth;
        return s;
    }

    private static ArchSpec materials(ArchSpec s, String main, String lacing, String hanger) {
        s.ribMaterial = main;
        s.lacing = lacing;
        s.post = main;
        s.brace = main;
        s.girder = main;
        s.hanger = hanger;
        return s;
    }

    private static ArchSpec deckArch(String main, String deck) {
        ArchSpec s = base(Type.DECK, Rib.SOLID, 0, 3);
        s.ribMaterial = main;
        s.lacing = main;
        s.post = main;
        s.brace = main;
        s.girder = main;
        s.floor = deck;
        s.deck = Deck.FULL;
        s.bracing = Bracing.NONE;
        s.panel = 4;
        s.sideGap = 2;
        return s;
    }

    /** A preset's shape and materials, keeping the tool's track selection and trims. */
    public ArchSpec withPreset(ArchSpec preset) {
        ArchSpec s = preset.copy();
        s.trackMode = trackMode;
        s.trackReach = trackReach;
        s.trimStart = trimStart;
        s.trimEnd = trimEnd;
        s.pickTarget = pickTarget;
        return s;
    }
}
