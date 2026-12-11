package com.stationannouncer.block.combo;

import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.Registries;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;
import net.minecraft.world.EmptyBlockView;

import java.util.ArrayList;
import java.util.List;

/**
 * What a {@link ComboBlock} holds: several blocks ("parts") sharing one cell, each with its
 * own offset in pixels. Immutable; every change makes a new one.
 */
public final class ComboData {
    /** One block of the cell: its state and where it sits, in pixels off the grid. */
    public record Part(BlockState state, int dx, int dy, int dz) {
    }

    /**
     * Most parts one cell takes. Each part is a whole model in the chunk mesh and a shape in every
     * collision test of the cell; 16 is far more than a cell has room for, and keeps a runaway
     * (a held mouse button) from growing a block without end.
     */
    public static final int MAX_PARTS = 16;
    public static final ComboData EMPTY = new ComboData(List.of());

    private final List<Part> parts;
    private volatile VoxelShape outline;
    private volatile VoxelShape collision;

    public ComboData(List<Part> parts) {
        this.parts = List.copyOf(parts);
    }

    public List<Part> parts() {
        return parts;
    }

    public ComboData with(Part part) {
        List<Part> next = new ArrayList<>(parts);
        next.add(part);
        return new ComboData(next);
    }

    public ComboData without(int index) {
        List<Part> next = new ArrayList<>(parts);
        next.remove(index);
        return new ComboData(next);
    }

    public ComboData replaced(int index, Part part) {
        List<Part> next = new ArrayList<>(parts);
        next.set(index, part);
        return new ComboData(next);
    }

    /** These parts put through one of the 8 ways of {@link com.stationannouncer.block.Turns}: each part turns, and so does its offset. */
    public ComboData turned(int way) {
        if (way == 0 || parts.isEmpty()) {
            return this;
        }
        List<Part> next = new ArrayList<>(parts.size());
        for (Part part : parts) {
            int packed = com.stationannouncer.block.Turns.apply((part.dx & 0xFF) << 16 | (part.dy & 0xFF) << 8 | (part.dz & 0xFF), way);
            next.add(new Part(com.stationannouncer.block.Turns.apply(part.state, way), (byte) (packed >> 16), (byte) (packed >> 8), (byte) packed));
        }
        return new ComboData(next);
    }

    /** True when a part with this state already sits at this offset (a second one would only z-fight). */
    public boolean has(BlockState state, int dx, int dy, int dz) {
        for (Part part : parts) {
            if (part.state == state && part.dx == dx && part.dy == dy && part.dz == dz) {
                return true;
            }
        }
        return false;
    }

    /** The brightest part's light. */
    public int light() {
        int light = 0;
        for (Part part : parts) {
            light = Math.max(light, part.state.getLuminance());
        }
        return light;
    }

    private static VoxelShape shape(Part part, boolean collision) {
        VoxelShape shape;
        try {
            shape = collision ? part.state.getCollisionShape(EmptyBlockView.INSTANCE, BlockPos.ORIGIN)
                    : part.state.getOutlineShape(EmptyBlockView.INSTANCE, BlockPos.ORIGIN);
        } catch (RuntimeException e) {
            // a block that needs a real world to know its shape
            shape = VoxelShapes.fullCube();
        }
        return part.dx == 0 && part.dy == 0 && part.dz == 0 ? shape : shape.offset(part.dx / 16.0, part.dy / 16.0, part.dz / 16.0);
    }

    public VoxelShape outline() {
        VoxelShape shape = outline;
        if (shape == null) {
            shape = VoxelShapes.empty();
            for (Part part : parts) {
                shape = VoxelShapes.union(shape, shape(part, false));
            }
            if (shape.isEmpty()) {
                // always something to click
                shape = Block.createCuboidShape(4, 4, 4, 12, 12, 12);
            }
            outline = shape;
        }
        return shape;
    }

    public VoxelShape collision() {
        VoxelShape shape = collision;
        if (shape == null) {
            shape = VoxelShapes.empty();
            for (Part part : parts) {
                shape = VoxelShapes.union(shape, shape(part, true));
            }
            collision = shape;
        }
        return shape;
    }

    /** The part a look from {@code from} toward {@code to} meets first in the block at {@code pos}, -1 = none. */
    public int aimed(Vec3d from, Vec3d to, BlockPos pos) {
        int best = -1;
        double bestDistance = Double.MAX_VALUE;
        for (int i = 0; i < parts.size(); i++) {
            VoxelShape shape = shape(parts.get(i), false);
            if (shape.isEmpty()) {
                continue;
            }
            BlockHitResult hit = shape.raycast(from, to, pos);
            if (hit != null) {
                double distance = hit.getPos().squaredDistanceTo(from);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = i;
                }
            }
        }
        return best;
    }

    public NbtCompound write(NbtCompound nbt) {
        NbtList list = new NbtList();
        for (Part part : parts) {
            NbtCompound tag = new NbtCompound();
            tag.put("State", NbtHelper.fromBlockState(part.state));
            tag.putByte("X", (byte) part.dx);
            tag.putByte("Y", (byte) part.dy);
            tag.putByte("Z", (byte) part.dz);
            list.add(tag);
        }
        nbt.put("Parts", list);
        return nbt;
    }

    public static ComboData read(NbtCompound nbt) {
        NbtList list = nbt.getList("Parts", NbtElement.COMPOUND_TYPE);
        List<Part> parts = new ArrayList<>();
        for (int i = 0; i < list.size() && parts.size() < MAX_PARTS; i++) {
            NbtCompound tag = list.getCompound(i);
            BlockState state = NbtHelper.toBlockState(Registries.BLOCK.getReadOnlyWrapper(), tag.getCompound("State"));
            if (!state.isAir() && !(state.getBlock() instanceof ComboBlock)) {
                parts.add(new Part(state, tag.getByte("X"), tag.getByte("Y"), tag.getByte("Z")));
            }
        }
        return parts.isEmpty() ? EMPTY : new ComboData(parts);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ComboData data && data.parts.equals(parts);
    }

    @Override
    public int hashCode() {
        return parts.hashCode();
    }
}
