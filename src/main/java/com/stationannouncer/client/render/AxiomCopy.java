package com.stationannouncer.client.render;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.AxiomNudges;
import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;

import java.lang.reflect.Method;

/**
 * Axiom took a copy (copy, cut, duplicate, move): every nudged block in it gets its offset written
 * into the copy's per-block data — added to the block entity's data, or as an entry of its own for a
 * block that has none — so the offset goes wherever Axiom takes the copy ({@link AxiomNudges}).
 */
@Environment(EnvType.CLIENT)
public final class AxiomCopy {
    private static Method region;
    private static Method entities;
    private static Method offset;
    private static Method stateAt;
    private static boolean warned;

    private AxiomCopy() {
    }

    /** {@code result} = Axiom's {@code SelectionBuffer.CopyResult}, just built. */
    @SuppressWarnings("unchecked")
    public static void copied(Object result) {
        Long2LongMap nudges = Nudge.CLIENT;
        if (nudges == null || result == null) {
            return;
        }
        try {
            if (region == null) {
                region = result.getClass().getMethod("chunkedBlockRegion");
                entities = result.getClass().getMethod("blockEntities");
                offset = result.getClass().getMethod("realOffset");
            }
            Object blocks = region.invoke(result);
            Long2ObjectMap<Object> data = (Long2ObjectMap<Object>) entities.invoke(result);
            // a block at world x y z is stored at x y z + this (Axiom keeps the copy around its own origin)
            BlockPos shift = (BlockPos) offset.invoke(result);
            if (blocks == null || data == null || shift == null) {
                return;
            }
            if (stateAt == null) {
                stateAt = blocks.getClass().getMethod("getBlockStateOrNull", int.class, int.class, int.class);
            }
            for (Long2LongMap.Entry entry : nudges.long2LongEntrySet()) {
                long value = entry.getLongValue();
                int packed = (int) (value & 0xFFFFFFL);
                if (packed == 0) {
                    continue;
                }
                long at = entry.getLongKey();
                int x = BlockPos.unpackLongX(at) + shift.getX();
                int y = BlockPos.unpackLongY(at) + shift.getY();
                int z = BlockPos.unpackLongZ(at) + shift.getZ();
                if (!(stateAt.invoke(blocks, x, y, z) instanceof BlockState state)
                        || Registries.BLOCK.getRawId(state.getBlock()) != (int) (value >>> 24)) {
                    continue;
                }
                long key = BlockPos.asLong(x, y, z);
                Object existing = data.get(key);
                NbtCompound nbt = existing == null ? null : AxiomNudges.read(existing);
                if (nbt == null) {
                    nbt = new NbtCompound();
                    nbt.putBoolean(Nudges.NBT_ONLY, true);
                }
                nbt.putInt(Nudges.NBT_KEY, packed);
                nbt.putString(Nudges.NBT_STATE, Nudges.fingerprint(state));
                data.put(key, AxiomNudges.write(nbt));
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (!warned) {
                warned = true;
                StationAnnouncer.LOGGER.warn("Axiom: nudge offsets will not travel with its copies (this Axiom version is laid out differently)", e);
            }
        }
    }
}
