package com.stationannouncer.block;

import com.stationannouncer.StationAnnouncer;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Axiom (optional; 4.9 and 5.4 were read) keeps data only for blocks that have a block entity, in a
 * per-position map of its {@code CompressedBlockEntity}. A nudged block's offset rides in that map —
 * for a block without a block entity as an entry made up for it ({@code client/render/AxiomCopy}) —
 * through Axiom's clipboard, move, rotate, flip and paste, and is read back here when the server
 * applies the edit. Axiom ignores such an entry on a block that has no block entity.
 * Everything of Axiom's is reached by name at run time: nothing here loads unless Axiom called us.
 */
public final class AxiomNudges {
    private static Method decompress;
    private static Method compress;
    private static Method keySet;
    private static Method chunkMap;
    private static boolean warned;

    private AxiomNudges() {
    }

    private static void warn(Throwable problem) {
        if (!warned) {
            warned = true;
            StationAnnouncer.LOGGER.warn("Axiom: nudge offsets will not travel with its edits (this Axiom version is laid out differently)", problem);
        }
    }

    /** The data inside one of Axiom's compressed block entities. */
    public static NbtCompound read(Object compressed) throws ReflectiveOperationException {
        if (decompress == null) {
            decompress = compressed.getClass().getMethod("decompress");
        }
        return (NbtCompound) decompress.invoke(compressed);
    }

    /** {@code nbt} as one of Axiom's compressed block entities. */
    public static Object write(NbtCompound nbt) throws ReflectiveOperationException {
        if (compress == null) {
            for (Method method : Class.forName("com.moulberry.axiom.world_modification.CompressedBlockEntity").getMethods()) {
                if (method.getName().equals("compress") && method.getParameterCount() == 2) {
                    compress = method;
                }
            }
            if (compress == null) {
                throw new NoSuchMethodException("CompressedBlockEntity.compress");
            }
        }
        return compress.invoke(null, nbt, new ByteArrayOutputStream());
    }

    /** True for an entry that exists only to carry an offset (the block has no block entity). */
    public static boolean madeUp(Object compressed) {
        try {
            return read(compressed).contains(Nudges.NBT_ONLY);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** The server finished writing one of Axiom's block buffers into {@code world}. Any thread. */
    public static void applied(Object buffer, ServerWorld world) {
        if (buffer == null || world == null) {
            return;
        }
        if (!world.getServer().isOnThread()) {
            world.getServer().execute(() -> applied(buffer, world));
            return;
        }
        try {
            if (keySet == null) {
                keySet = buffer.getClass().getMethod("keySet");
                chunkMap = buffer.getClass().getMethod("getBlockEntityChunkMap", long.class);
            }
            LongSet sections = (LongSet) keySet.invoke(buffer);
            List<Nudges.Carried> carried = new ArrayList<>();
            for (long section : sections) {
                Short2ObjectMap<?> entries = (Short2ObjectMap<?>) chunkMap.invoke(buffer, section);
                if (entries == null || entries.isEmpty()) {
                    continue;
                }
                int x0 = BlockPos.unpackLongX(section) << 4;
                int y0 = BlockPos.unpackLongY(section) << 4;
                int z0 = BlockPos.unpackLongZ(section) << 4;
                for (Short2ObjectMap.Entry<?> entry : entries.short2ObjectEntrySet()) {
                    NbtCompound nbt = read(entry.getValue());
                    if (nbt == null || !nbt.contains(Nudges.NBT_KEY, NbtElement.INT_TYPE)) {
                        continue;
                    }
                    int index = entry.getShortKey();
                    carried.add(new Nudges.Carried(new BlockPos(x0 + (index & 15), y0 + (index >> 4 & 15), z0 + (index >> 8 & 15)),
                            nbt.getInt(Nudges.NBT_KEY), nbt.getString(Nudges.NBT_STATE)));
                }
            }
            if (!carried.isEmpty()) {
                Nudges.carryAll(world, carried);
            }
            for (long section : sections) {
                Nudges.revive(world, section);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            warn(e);
        }
    }
}
