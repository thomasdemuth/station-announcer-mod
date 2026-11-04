package com.stationannouncer.cctv;

import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.RotationPropertyHelper;
import net.minecraft.util.math.Vec3d;
import org.jetbrains.annotations.Nullable;

/**
 * One camera's view: a name for the monitor overlay, and pan / tilt / zoom.
 * The base heading is the block's 22.5° ROTATION step; {@link #pan} turns it
 * further so the brush can aim at any angle.
 */
public class CctvCameraBlockEntity extends BlockEntity {
    public static final int MAX_NAME = 24;
    public static final float MIN_TILT = -85, MAX_TILT = 45;
    public static final float MIN_FOV = 12, MAX_FOV = 110;

    private String name = "";
    private float pan;
    private float tilt = Float.NaN; // NaN = the mount's default, set on first read
    private float fov = 70;

    public CctvCameraBlockEntity(BlockPos pos, BlockState state) {
        super(Cctv.CAMERA_BLOCK_ENTITY, pos, state);
    }

    public String getName() {
        return name;
    }

    /** What the monitor overlay prints: the name, or CAM + a short code from the position. */
    public String displayName() {
        if (!name.isEmpty()) {
            return name;
        }
        return "CAM " + Math.floorMod(pos.getX() * 31 + pos.getZ() * 17 + pos.getY(), 100);
    }

    public float getPan() {
        return pan;
    }

    public float getTilt() {
        return Float.isNaN(tilt) ? defaultTilt(getCachedState()) : tilt;
    }

    public float getFov() {
        return fov;
    }

    public static float defaultTilt(BlockState state) {
        if (!state.contains(CctvCameraBlock.MOUNT)) {
            return -15;
        }
        return switch (state.get(CctvCameraBlock.MOUNT)) {
            case CEILING -> -22;
            case WALL -> -15;
            case POLE -> -8;
        };
    }

    /** Minecraft yaw of the view (0 = looking south, +z). */
    public float yaw() {
        BlockState state = getCachedState();
        int rotation = state.contains(CctvCameraBlock.ROTATION) ? state.get(CctvCameraBlock.ROTATION) : 0;
        return MathHelper.wrapDegrees(RotationPropertyHelper.toDegrees(rotation) + pan);
    }

    /** The head's pivot in world space (the mount's model pivot). */
    public Vec3d pivot() {
        return Vec3d.of(pos).add(CctvCameraBlock.pivot(getCachedState()));
    }

    /** Where the picture is taken from: just in front of the lens, so the housing never shows. */
    public Vec3d eye() {
        float yaw = yaw();
        float pitch = -getTilt(); // Minecraft pitch: positive looks down
        Vec3d look = Vec3d.fromPolar(pitch, yaw);
        return headCentre().add(look.multiply(5.2 / 16.0));
    }

    /** Centre of the camera housing (it hangs under ceiling/wall pivots, sits on top of pole ones). */
    public Vec3d headCentre() {
        BlockState state = getCachedState();
        double drop = state.contains(CctvCameraBlock.MOUNT) && state.get(CctvCameraBlock.MOUNT) == CctvCameraBlock.Mount.POLE
                ? 2.0 / 16 : -2.0 / 16;
        return pivot().add(0, drop, 0);
    }

    public void apply(String name, float pan, float tilt, float fov) {
        this.name = cap(name);
        this.pan = MathHelper.clamp(MathHelper.wrapDegrees(pan), -180, 180);
        this.tilt = MathHelper.clamp(tilt, MIN_TILT, MAX_TILT);
        this.fov = MathHelper.clamp(fov, MIN_FOV, MAX_FOV);
        sync();
    }

    private static String cap(String value) {
        String t = value == null ? "" : value.trim();
        return t.length() > MAX_NAME ? t.substring(0, MAX_NAME) : t;
    }

    @Override
    protected void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        nbt.putString("Name", name);
        nbt.putFloat("Pan", pan);
        if (!Float.isNaN(tilt)) {
            nbt.putFloat("Tilt", tilt);
        }
        nbt.putFloat("Fov", fov);
    }

    @Override
    public void readNbt(NbtCompound nbt) {
        super.readNbt(nbt);
        name = cap(nbt.getString("Name"));
        pan = nbt.getFloat("Pan");
        tilt = nbt.contains("Tilt") ? MathHelper.clamp(nbt.getFloat("Tilt"), MIN_TILT, MAX_TILT) : Float.NaN;
        fov = nbt.contains("Fov") ? MathHelper.clamp(nbt.getFloat("Fov"), MIN_FOV, MAX_FOV) : 70;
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
