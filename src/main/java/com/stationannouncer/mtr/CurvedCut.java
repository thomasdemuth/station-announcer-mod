package com.stationannouncer.mtr;

import com.mojang.serialization.Dynamic;
import com.mojang.serialization.DynamicOps;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.state.property.IntProperty;

import java.util.Optional;
import java.util.Set;

/**
 * The cut of a curved platform edge / curved gap filler, packed into the
 * blockstate.
 *
 * <p>A cut is two depths (px from the track face) at the block's left and right
 * end, each one of 21 values (−16..24 in 2 px steps). Stored as two separate
 * 21-value properties that is 441 combinations per facing, but only
 * {@link #COUNT} of them can occur: a cut steeper than 45° is always placed in the
 * neighbouring facing instead (the Creator picks the nearest axis), and a line
 * that misses the block and its strip draws nothing. Only those are kept, as an
 * index split over two small properties ({@link #CUT_HI} × {@link #CUT_LO} —
 * small properties keep each state's internal neighbour table small): 4 × 272
 * states instead of 4 × 441, same 2 px precision.</p>
 *
 * <p>Worlds saved before this (properties {@code cut_a}/{@code cut_b}) are
 * converted as they load ({@link #rewriteLegacy}, called from the state codec and
 * NbtHelper mixins), so placed curves keep their exact shape.</p>
 */
public final class CurvedCut {
    /** Stored cut values 0..20 = depth −16..24 px (see {@link CurvedPlatformEdgeBlock#depthPx}). */
    public static final int VALUES = 21;
    /**
     * Steepest cut in one facing: 45° is |b − a| = 16 px = 8 steps; one more step
     * because each end is rounded to 2 px on its own, so a cut right at 45° can
     * come out at 9 (the Creator makes those where a curve passes 45°).
     */
    public static final int MAX_STEP_DIFF = 9;
    public static final IntProperty CUT_HI = IntProperty.of("cut_hi", 0, 16);
    public static final IntProperty CUT_LO = IntProperty.of("cut_lo", 0, 15);

    private static final int[] A;
    private static final int[] B;
    /** (a, b) → index, −1 = not a valid cut. */
    private static final int[][] INDEX = new int[VALUES][VALUES];
    public static final int COUNT;
    /** The flush, straight cut (depth 0 at both ends): what a plain edge looks like. */
    public static final int FLAT;

    static {
        int[] a = new int[VALUES * VALUES];
        int[] b = new int[VALUES * VALUES];
        int n = 0;
        for (int i = 0; i < VALUES; i++) {
            for (int j = 0; j < VALUES; j++) {
                INDEX[i][j] = -1;
                if (valid(i, j)) {
                    a[n] = i;
                    b[n] = j;
                    INDEX[i][j] = n++;
                }
            }
        }
        A = java.util.Arrays.copyOf(a, n);
        B = java.util.Arrays.copyOf(b, n);
        COUNT = n;
        FLAT = INDEX[8][8];
        if (COUNT > 17 * 16) {
            throw new IllegalStateException("curved cut table overflows its properties: " + COUNT);
        }
    }

    private CurvedCut() {
    }

    /**
     * A cut that can occur: at most 45° plus rounding (steeper is the next facing), some body left
     * in the block (the line is not past the back at both ends: min depth < 16) and
     * some strip in it (the strip behind the line reaches in: max depth > −8).
     */
    public static boolean valid(int a, int b) {
        return Math.abs(a - b) <= MAX_STEP_DIFF && Math.min(a, b) < 16 && Math.max(a, b) > 4;
    }

    /** Stored value (0..20) of the left end. */
    public static int a(BlockState state) {
        return A[index(state)];
    }

    /** Stored value (0..20) of the right end. */
    public static int b(BlockState state) {
        return B[index(state)];
    }

    public static int index(BlockState state) {
        int i = state.get(CUT_HI) * 16 + state.get(CUT_LO);
        return i < COUNT ? i : FLAT;
    }

    public static int aOf(int index) {
        return A[index < 0 || index >= COUNT ? FLAT : index];
    }

    public static int bOf(int index) {
        return B[index < 0 || index >= COUNT ? FLAT : index];
    }

    /** The state with the cut (a, b) — stored values 0..20; an impossible cut snaps to the nearest one. */
    public static BlockState with(BlockState state, int a, int b) {
        return withIndex(state, indexFor(a, b));
    }

    public static BlockState withIndex(BlockState state, int index) {
        int i = index < 0 || index >= COUNT ? FLAT : index;
        return state.with(CUT_HI, i / 16).with(CUT_LO, i % 16);
    }

    /** Index of the cut nearest (a, b). */
    public static int indexFor(int a, int b) {
        a = Math.max(0, Math.min(VALUES - 1, a));
        b = Math.max(0, Math.min(VALUES - 1, b));
        if (INDEX[a][b] >= 0) {
            return INDEX[a][b];
        }
        int best = FLAT;
        int bestCost = Integer.MAX_VALUE;
        for (int i = 0; i < COUNT; i++) {
            int cost = Math.abs(A[i] - a) + Math.abs(B[i] - b);
            if (cost < bestCost) {
                bestCost = cost;
                best = i;
            }
        }
        return best;
    }

    // ------------------------------------------------------------ old worlds

    /** Blocks that stored {@code cut_a}/{@code cut_b} before the packing. */
    private static final Set<String> LEGACY_BLOCKS = Set.of(
            "station_announcer:curved_platform_edge",
            "station_announcer:curved_gap_filler",
            "station_announcer:curved_gap_filler_loop");

    /**
     * A saved block state ({@code {Name, Properties}}) from before the packing →
     * the same cut in {@code cut_hi}/{@code cut_lo}. Anything else is returned
     * untouched (cheaply: one map lookup for every other block).
     */
    public static <T> T rewriteLegacy(DynamicOps<T> ops, T input) {
        try {
            Dynamic<T> dynamic = new Dynamic<>(ops, input);
            Optional<String> name = dynamic.get("Name").asString().result();
            if (name.isEmpty() || !LEGACY_BLOCKS.contains(name.get())) {
                return input;
            }
            Dynamic<T> props = dynamic.get("Properties").orElseEmptyMap();
            Optional<String> oldA = props.get("cut_a").asString().result();
            Optional<String> oldB = props.get("cut_b").asString().result();
            if (oldA.isEmpty() || oldB.isEmpty()) {
                return input;
            }
            int index = indexFor(parse(oldA.get()), parse(oldB.get()));
            props = props.remove("cut_a").remove("cut_b")
                    .set("cut_hi", props.createString(Integer.toString(index / 16)))
                    .set("cut_lo", props.createString(Integer.toString(index % 16)));
            return dynamic.set("Properties", props).getValue();
        } catch (RuntimeException e) {
            return input;
        }
    }

    /** NbtHelper.toBlockState's path (structures, falling blocks): same conversion on a compound. */
    public static NbtCompound rewriteLegacy(NbtCompound nbt) {
        if (nbt == null || !nbt.contains("Name", NbtElement.STRING_TYPE)
                || !LEGACY_BLOCKS.contains(nbt.getString("Name"))) {
            return nbt;
        }
        NbtCompound props = nbt.getCompound("Properties");
        if (!props.contains("cut_a") || !props.contains("cut_b")) {
            return nbt;
        }
        NbtCompound copy = nbt.copy();
        NbtCompound p = copy.getCompound("Properties");
        int index = indexFor(parse(p.getString("cut_a")), parse(p.getString("cut_b")));
        p.remove("cut_a");
        p.remove("cut_b");
        p.putString("cut_hi", Integer.toString(index / 16));
        p.putString("cut_lo", Integer.toString(index % 16));
        copy.put("Properties", p);
        return copy;
    }

    private static int parse(String value) {
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 8;
        }
    }
}
