package com.stationannouncer.block.shape;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtString;
import net.minecraft.registry.Registries;
import net.minecraft.util.Identifier;
import net.minecraft.util.function.BooleanBiFunction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What one Shape Block is: 16×16×16 pixels, each empty or wearing one of the block's
 * textures (any blocks, a small palette). Immutable — the chunk mesh threads read it
 * through the render attachment — and interned, so every block with the same content
 * shares one instance, one collision shape and one mesh.
 *
 * <p>Pixel (x, y, z) is bit {@code (y*16 + z)*16 + x}. A block with one texture stores
 * only the 4096 bits (512 bytes); the per-pixel palette index exists only when a block
 * mixes textures.</p>
 */
public final class ShapeData {
    public static final int X = 0;
    public static final int Y = 1;
    public static final int Z = 2;
    public static final int MAX_PALETTE = 64;

    private static final ConcurrentHashMap<ShapeData, ShapeData> INTERNED = new ConcurrentHashMap<>();
    private static final int INTERN_LIMIT = 8192;

    /** A new block: the lower half in smooth stone. */
    public static final ShapeData DEFAULT;

    static {
        Edit edit = new Edit();
        edit.fill(0, 0, 0, 16, 8, 16, Blocks.SMOOTH_STONE);
        DEFAULT = edit.build();
    }

    private final long[] bits;
    /** Palette index per pixel (valid where the bit is set); null when the palette has one entry. */
    private final byte[] index;
    private final Block[] palette;
    private final int hash;
    private final int count;

    private volatile VoxelShape voxel;
    private volatile long[][] layers;
    /** Client only: the cached mesh (owned by FreeShapeModel). */
    public volatile Object mesh;

    private ShapeData(long[] bits, byte[] index, Block[] palette) {
        this.bits = bits;
        this.index = index;
        this.palette = palette;
        int h = Arrays.hashCode(bits) * 31 + Arrays.hashCode(index);
        for (Block block : palette) {
            h = h * 31 + System.identityHashCode(block);
        }
        this.hash = h;
        int n = 0;
        for (long word : bits) {
            n += Long.bitCount(word);
        }
        this.count = n;
    }

    private static int bit(int x, int y, int z) {
        return (y * 16 + z) * 16 + x;
    }

    public boolean get(int x, int y, int z) {
        if ((x | y | z) < 0 || x > 15 || y > 15 || z > 15) {
            return false;
        }
        int i = bit(x, y, z);
        return (bits[i >> 6] >>> (i & 63) & 1L) != 0;
    }

    /** Palette index of a filled pixel (0 for an empty one). */
    public int materialIndex(int x, int y, int z) {
        return index == null ? 0 : index[bit(x, y, z)] & 0xFF;
    }

    public Block material(int i) {
        return palette[Math.min(i, palette.length - 1)];
    }

    public int paletteSize() {
        return palette.length;
    }

    /** The texture most of the block wears (its first palette entry). */
    public Block material() {
        return palette[0];
    }

    public boolean isEmpty() {
        return count == 0;
    }

    public boolean isFull() {
        return count == 4096;
    }

    public int filled() {
        return count;
    }

    /** True when every texture of the block hides what is behind it (then a covered end face can be skipped). */
    public boolean allOpaque() {
        for (Block block : palette) {
            if (!block.getDefaultState().isOpaque()) {
                return false;
            }
        }
        return true;
    }

    /**
     * The 16×16 pixels touching a side of the cell (direction ordinal: down, up, north, south,
     * west, east) as 4 longs: which of them are filled. Pixel (i, j) of a layer is bit j*16+i with
     * (i, j) = (x, z) for down/up, (x, y) for north/south, (z, y) for west/east.
     */
    public long[] layer(int direction) {
        long[][] all = layers;
        if (all == null) {
            all = new long[6][4];
            for (int j = 0; j < 16; j++) {
                for (int i = 0; i < 16; i++) {
                    int b = j * 16 + i;
                    if (get(i, 0, j)) {
                        all[0][b >> 6] |= 1L << (b & 63);
                    }
                    if (get(i, 15, j)) {
                        all[1][b >> 6] |= 1L << (b & 63);
                    }
                    if (get(i, j, 0)) {
                        all[2][b >> 6] |= 1L << (b & 63);
                    }
                    if (get(i, j, 15)) {
                        all[3][b >> 6] |= 1L << (b & 63);
                    }
                    if (get(0, j, i)) {
                        all[4][b >> 6] |= 1L << (b & 63);
                    }
                    if (get(15, j, i)) {
                        all[5][b >> 6] |= 1L << (b & 63);
                    }
                }
            }
            layers = all;
        }
        return all[direction];
    }

    /** Outline and collision shape: few boxes (greedy), computed once per distinct content. */
    public VoxelShape voxel() {
        VoxelShape cached = voxel;
        if (cached != null) {
            return cached;
        }
        VoxelShape shape = VoxelShapes.empty();
        for (int[] b : boxes()) {
            shape = VoxelShapes.combine(shape, Block.createCuboidShape(b[0], b[1], b[2], b[3], b[4], b[5]), BooleanBiFunction.OR);
        }
        shape = shape.isEmpty() ? VoxelShapes.fullCube() : shape.simplify();
        voxel = shape;
        return shape;
    }

    /** The filled pixels as boxes {x0,y0,z0,x1,y1,z1} (ends exclusive), greedy: x runs, widened in z, then in y. */
    public List<int[]> boxes() {
        List<int[]> out = new ArrayList<>();
        long[] used = new long[64];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (!free(used, x, y, z)) {
                        continue;
                    }
                    int x1 = x + 1;
                    while (x1 < 16 && free(used, x1, y, z)) {
                        x1++;
                    }
                    int z1 = z + 1;
                    while (z1 < 16 && rowFree(used, x, x1, y, z1)) {
                        z1++;
                    }
                    int y1 = y + 1;
                    grow:
                    while (y1 < 16) {
                        for (int k = z; k < z1; k++) {
                            if (!rowFree(used, x, x1, y1, k)) {
                                break grow;
                            }
                        }
                        y1++;
                    }
                    for (int j = y; j < y1; j++) {
                        for (int k = z; k < z1; k++) {
                            for (int i = x; i < x1; i++) {
                                int b = bit(i, j, k);
                                used[b >> 6] |= 1L << (b & 63);
                            }
                        }
                    }
                    out.add(new int[]{x, y, z, x1, y1, z1});
                    x = x1 - 1;
                }
            }
        }
        return out;
    }

    private boolean free(long[] used, int x, int y, int z) {
        int b = bit(x, y, z);
        return (bits[b >> 6] >>> (b & 63) & 1L) != 0 && (used[b >> 6] >>> (b & 63) & 1L) == 0;
    }

    private boolean rowFree(long[] used, int x0, int x1, int y, int z) {
        for (int i = x0; i < x1; i++) {
            if (!free(used, i, y, z)) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------- changing

    /** A mutable copy to change pixels in; {@link #build} gives the (interned) result. */
    public Edit edit() {
        Edit edit = new Edit();
        System.arraycopy(bits, 0, edit.bits, 0, 64);
        edit.palette.addAll(Arrays.asList(palette));
        if (index != null) {
            System.arraycopy(index, 0, edit.index, 0, 4096);
        }
        return edit;
    }

    public static final class Edit {
        private final long[] bits = new long[64];
        private final byte[] index = new byte[4096];
        private final List<Block> palette = new ArrayList<>();
        private boolean changed;

        public boolean get(int x, int y, int z) {
            int i = bit(x, y, z);
            return (bits[i >> 6] >>> (i & 63) & 1L) != 0;
        }

        /** Fills a pixel with {@code block}'s texture, or empties it (null). */
        public void set(int x, int y, int z, Block block) {
            int i = bit(x, y, z);
            boolean on = (bits[i >> 6] >>> (i & 63) & 1L) != 0;
            if (block == null) {
                if (on) {
                    bits[i >> 6] &= ~(1L << (i & 63));
                    changed = true;
                }
                return;
            }
            int p = palette.indexOf(block);
            if (p < 0) {
                if (palette.size() >= MAX_PALETTE) {
                    p = 0;
                } else {
                    p = palette.size();
                    palette.add(block);
                }
            }
            if (!on || (index[i] & 0xFF) != p) {
                bits[i >> 6] |= 1L << (i & 63);
                index[i] = (byte) p;
                changed = true;
            }
        }

        public void fill(int x0, int y0, int z0, int x1, int y1, int z1, Block block) {
            for (int y = y0; y < y1; y++) {
                for (int z = z0; z < z1; z++) {
                    for (int x = x0; x < x1; x++) {
                        set(x, y, z, block);
                    }
                }
            }
        }

        public boolean changed() {
            return changed;
        }

        /** Every pixel wears {@code block} from now on. */
        public void retexture(Block block) {
            palette.clear();
            palette.add(block);
            Arrays.fill(index, (byte) 0);
            changed = true;
        }

        public ShapeData build() {
            // keep only the textures still in use, in order of first use
            int[] remap = new int[Math.max(1, palette.size())];
            Arrays.fill(remap, -1);
            List<Block> used = new ArrayList<>();
            byte[] out = new byte[4096];
            for (int w = 0; w < 64; w++) {
                long word = bits[w];
                while (word != 0) {
                    int b = Long.numberOfTrailingZeros(word);
                    word &= word - 1;
                    int i = w * 64 + b;
                    int p = Math.min(index[i] & 0xFF, palette.size() - 1);
                    if (remap[p] < 0) {
                        remap[p] = used.size();
                        used.add(palette.get(p));
                    }
                    out[i] = (byte) remap[p];
                }
            }
            if (used.isEmpty()) {
                used.add(palette.isEmpty() ? Blocks.SMOOTH_STONE : palette.get(0));
            }
            return new ShapeData(bits.clone(), used.size() == 1 ? null : out, used.toArray(new Block[0])).intern();
        }
    }

    private ShapeData intern() {
        ShapeData existing = INTERNED.get(this);
        if (existing != null) {
            return existing;
        }
        if (INTERNED.size() > INTERN_LIMIT) {
            INTERNED.clear();
        }
        INTERNED.put(this, this);
        return this;
    }

    /** A blank block of one texture. */
    public static Edit blank() {
        return new Edit();
    }

    /** A solid block of one texture (an ordinary full block about to be carved). */
    public static Edit solid(Block block) {
        Edit edit = new Edit();
        edit.fill(0, 0, 0, 16, 16, 16, block);
        edit.changed = false;
        return edit;
    }

    /**
     * A 16×16 section (bit v*16+u of 4 longs) pushed through the block along {@code axis} from
     * {@code from} to {@code to}: axis Y → (u,v) = (x,z); axis X → (z,y); axis Z → (x,y).
     */
    public static ShapeData extrude(long[] section, int axis, int from, int to, Block block) {
        Edit edit = new Edit();
        for (int v = 0; v < 16; v++) {
            for (int u = 0; u < 16; u++) {
                int i = v * 16 + u;
                if ((section[i >> 6] >>> (i & 63) & 1L) == 0) {
                    continue;
                }
                for (int a = Math.max(0, from); a < Math.min(16, to); a++) {
                    switch (axis) {
                        case Y -> edit.set(u, a, v, block);
                        case X -> edit.set(a, v, u, block);
                        default -> edit.set(u, v, a, block);
                    }
                }
            }
        }
        return edit.build();
    }

    /** The section seen along {@code axis}: a pixel is on when anything is filled behind it. */
    public long[] section(int axis) {
        long[] out = new long[4];
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (!get(x, y, z)) {
                        continue;
                    }
                    int i = switch (axis) {
                        case Y -> z * 16 + x;
                        case X -> y * 16 + z;
                        default -> y * 16 + x;
                    };
                    out[i >> 6] |= 1L << (i & 63);
                }
            }
        }
        return out;
    }

    /** The same solid turned a quarter turn clockwise (seen from above). */
    public ShapeData turned() {
        Edit edit = new Edit();
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (get(x, y, z)) {
                        edit.set(15 - z, y, x, material(materialIndex(x, y, z)));
                    }
                }
            }
        }
        return edit.build();
    }

    /** The mirror image, east and west swapped. */
    public ShapeData mirrored() {
        Edit edit = new Edit();
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (get(x, y, z)) {
                        edit.set(15 - x, y, z, material(materialIndex(x, y, z)));
                    }
                }
            }
        }
        return edit.build();
    }

    /** This solid put through one of the 8 ways of {@link com.stationannouncer.block.Turns}: flipped first, then turned. */
    public ShapeData turned(int way) {
        ShapeData out = way >= 4 ? mirrored() : this;
        for (int i = way & 3; i > 0; i--) {
            out = out.turned();
        }
        return out;
    }

    public ShapeData retextured(Block block) {
        Edit edit = edit();
        edit.retexture(block);
        return edit.build();
    }

    // ------------------------------------------------------------------ NBT

    public NbtCompound write(NbtCompound nbt) {
        nbt.putLongArray("Voxels", bits.clone());
        NbtList list = new NbtList();
        for (Block block : palette) {
            list.add(NbtString.of(Registries.BLOCK.getId(block).toString()));
        }
        nbt.put("Palette", list);
        if (index != null) {
            nbt.putByteArray("Index", index.clone());
        }
        return nbt;
    }

    public static ShapeData read(NbtCompound nbt) {
        long[] bits = nbt.getLongArray("Voxels");
        if (bits.length != 64) {
            return DEFAULT;
        }
        NbtList list = nbt.getList("Palette", NbtElement.STRING_TYPE);
        List<Block> palette = new ArrayList<>();
        for (int i = 0; i < list.size() && i < MAX_PALETTE; i++) {
            Identifier id = Identifier.tryParse(list.getString(i));
            Block block = id == null ? Blocks.SMOOTH_STONE : Registries.BLOCK.get(id);
            palette.add(block.getDefaultState().isAir() || block instanceof ShapeBlock ? Blocks.SMOOTH_STONE : block);
        }
        if (palette.isEmpty()) {
            palette.add(Blocks.SMOOTH_STONE);
        }
        byte[] index = nbt.getByteArray("Index");
        Edit edit = new Edit();
        System.arraycopy(bits, 0, edit.bits, 0, 64);
        edit.palette.addAll(palette);
        if (index.length == 4096) {
            System.arraycopy(index, 0, edit.index, 0, 4096);
        }
        return edit.build();
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof ShapeData data && data.hash == hash && Arrays.equals(data.bits, bits)
                && Arrays.equals(data.index, index) && Arrays.equals(data.palette, palette);
    }

    @Override
    public int hashCode() {
        return hash;
    }
}
