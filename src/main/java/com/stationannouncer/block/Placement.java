package com.stationannouncer.block;

import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.world.BlockView;
import net.minecraft.world.World;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where a block really is: its cell plus its {@link Snug} slide plus its {@link Nudge}.
 * The one place shapes are moved, so the two never stack up twice.
 */
public final class Placement {
    private record Key(int x, int y, int z) {
    }

    private static final Map<VoxelShape, Map<Key, VoxelShape>> SHIFTED = new ConcurrentHashMap<>();
    /** Shapes made here → the offset they were moved by (VoxelShape has identity equality). */
    private static final Map<VoxelShape, Key> PRODUCTS = new ConcurrentHashMap<>();

    private Placement() {
    }

    /** Snug slide + nudge, in blocks; {@link Vec3d#ZERO} (the same instance) when the block is on the grid. */
    public static Vec3d offset(BlockView world, BlockPos pos, BlockState state) {
        Vec3d snug = Snug.offset(world, pos, state);
        Vec3d nudge = Nudge.offset(world, pos, state);
        return nudge == Vec3d.ZERO ? snug : snug == Vec3d.ZERO ? nudge : snug.add(nudge);
    }

    /**
     * {@code shape} moved to where the block is. Called for outline AND collision shapes;
     * a block's default collision shape is its (already moved) outline shape, which is
     * recognised and returned as it is.
     */
    public static VoxelShape shift(VoxelShape shape, World world, BlockPos pos, BlockState state, boolean snug) {
        Vec3d offset = snug ? offset(world, pos, state) : Nudge.offset(world, pos, state);
        if (offset == Vec3d.ZERO || shape.isEmpty()) {
            return shape;
        }
        Key key = new Key((int) Math.round(offset.x * 256), (int) Math.round(offset.y * 256), (int) Math.round(offset.z * 256));
        if (key.equals(PRODUCTS.get(shape))) {
            return shape;
        }
        return SHIFTED.computeIfAbsent(shape, s -> new ConcurrentHashMap<>()).computeIfAbsent(key, k -> {
            VoxelShape moved = shape.offset(k.x / 256.0, k.y / 256.0, k.z / 256.0);
            PRODUCTS.put(moved, k);
            return moved;
        });
    }
}
