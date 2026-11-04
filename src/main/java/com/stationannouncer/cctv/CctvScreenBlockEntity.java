package com.stationannouncer.cctv;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A monitor's cameras (up to four, in display order) and how it shows them.
 * The cameras are stored by position; the client looks each one up in its
 * own world when it draws, so a broken or far-away camera simply reads
 * NO SIGNAL.
 */
public class CctvScreenBlockEntity extends BlockEntity {
    public static final int MAX_CAMERAS = 4;

    /** Display options; plain values so the packet and NBT share one shape. */
    public record Settings(boolean colour, boolean scanlines, boolean overlay, int refreshHz, boolean cycle,
                           int cycleSeconds) {
        public static Settings defaults(boolean crt) {
            return new Settings(!crt, crt, true, 3, false, 6);
        }

        public Settings clamp() {
            return new Settings(colour, scanlines, overlay, MathHelper.clamp(refreshHz, 2, 4), cycle,
                    MathHelper.clamp(cycleSeconds, 2, 30));
        }

        public void write(PacketByteBuf buf) {
            buf.writeBoolean(colour);
            buf.writeBoolean(scanlines);
            buf.writeBoolean(overlay);
            buf.writeVarInt(refreshHz);
            buf.writeBoolean(cycle);
            buf.writeVarInt(cycleSeconds);
        }

        public static Settings read(PacketByteBuf buf) {
            return new Settings(buf.readBoolean(), buf.readBoolean(), buf.readBoolean(), buf.readVarInt(),
                    buf.readBoolean(), buf.readVarInt()).clamp();
        }
    }

    private final List<BlockPos> cameras = new ArrayList<>();
    private Settings settings;

    public CctvScreenBlockEntity(BlockPos pos, BlockState state) {
        super(Cctv.SCREEN_BLOCK_ENTITY, pos, state);
        settings = Settings.defaults(isCrt(state));
    }

    private static boolean isCrt(BlockState state) {
        return !(state.getBlock() instanceof CctvScreenBlock screen) || screen.kind.crt;
    }

    public List<BlockPos> getCameras() {
        return Collections.unmodifiableList(cameras);
    }

    public Settings getSettings() {
        return settings;
    }

    public boolean isCrt() {
        return isCrt(getCachedState());
    }

    /** Adds a camera; false when it is already shown or the monitor is full. */
    public boolean addCamera(BlockPos camera) {
        if (cameras.contains(camera) || cameras.size() >= MAX_CAMERAS) {
            return false;
        }
        cameras.add(camera.toImmutable());
        sync();
        return true;
    }

    public boolean removeCamera(BlockPos camera) {
        boolean removed = cameras.remove(camera);
        if (removed) {
            sync();
        }
        return removed;
    }

    public void clearCameras() {
        cameras.clear();
        sync();
    }

    public void apply(List<BlockPos> order, Settings settings) {
        cameras.clear();
        for (BlockPos p : order) {
            if (cameras.size() < MAX_CAMERAS) {
                cameras.add(p.toImmutable());
            }
        }
        this.settings = settings.clamp();
        sync();
    }

    @Override
    protected void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        long[] packed = new long[cameras.size()];
        for (int i = 0; i < packed.length; i++) {
            packed[i] = cameras.get(i).asLong();
        }
        nbt.putLongArray("Cameras", packed);
        nbt.putBoolean("Colour", settings.colour());
        nbt.putBoolean("Scanlines", settings.scanlines());
        nbt.putBoolean("Overlay", settings.overlay());
        nbt.putInt("Hz", settings.refreshHz());
        nbt.putBoolean("Cycle", settings.cycle());
        nbt.putInt("CycleSeconds", settings.cycleSeconds());
    }

    @Override
    public void readNbt(NbtCompound nbt) {
        super.readNbt(nbt);
        cameras.clear();
        for (long packed : nbt.getLongArray("Cameras")) {
            if (cameras.size() < MAX_CAMERAS) {
                cameras.add(BlockPos.fromLong(packed));
            }
        }
        Settings d = Settings.defaults(isCrt(getCachedState()));
        settings = new Settings(
                nbt.contains("Colour") ? nbt.getBoolean("Colour") : d.colour(),
                nbt.contains("Scanlines") ? nbt.getBoolean("Scanlines") : d.scanlines(),
                !nbt.contains("Overlay") || nbt.getBoolean("Overlay"),
                nbt.contains("Hz") ? nbt.getInt("Hz") : d.refreshHz(),
                nbt.getBoolean("Cycle"),
                nbt.contains("CycleSeconds") ? nbt.getInt("CycleSeconds") : d.cycleSeconds()).clamp();
    }

    @Nullable
    @Override
    public Packet<ClientPlayPacketListener> toUpdatePacket() {
        return BlockEntityUpdateS2CPacket.create(this);
    }

    @Override
    public NbtCompound toInitialChunkDataNbt() {
        return createNbt();
    }

    public void sync() {
        markDirty();
        if (world instanceof ServerWorld serverWorld) {
            serverWorld.getChunkManager().markForUpdate(pos);
        }
    }
}
