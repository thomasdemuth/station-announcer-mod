package com.stationannouncer.mtr;

import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A signal's settings (timer kind, posted speed, timed length; 0 = automatic)
 * and what it shows. The settings are saved; the aspect is worked out by
 * {@link SignalEngine} and only travels to clients (block entity update, sent
 * when it changes).
 */
public class SignalBlockEntity extends BlockEntity {
    private int mode = SignalEngine.MODE_NONE;
    private int speedKmh;
    private int sectionMeters;
    /**
     * Manual links ({@link SignalEngine#NO_LINK} = automatic): the rail it governs (its two node block
     * positions, either order), the signal its block runs to, and the switch node its route head reads.
     */
    private long trackA = SignalEngine.NO_LINK;
    private long trackB = SignalEngine.NO_LINK;
    private long endSignal = SignalEngine.NO_LINK;
    private long switchNode = SignalEngine.NO_LINK;
    /** {@link SignalEngine#pack}; on the server the last value sent. */
    private int result;

    private SignalEngine.Signal live;
    /** The block as last sent (server) / received (client), see {@link SignalEngine.Signal#route}. */
    private long[] route = new long[0];
    private double routeFrom;
    private double routeTo;
    /** {@link SignalEngine.Signal#problem} as last sent / received. */
    private int problem;
    private String dimension;

    public SignalBlockEntity(BlockPos pos, BlockState state) {
        super(Signals.SIGNAL_BLOCK_ENTITY, pos, state);
    }

    public static void serverTick(World world, BlockPos pos, BlockState state, SignalBlockEntity entity) {
        if ((world.getTime() + pos.asLong()) % 5 != 0 || !(world instanceof ServerWorld serverWorld)
                || !(state.getBlock() instanceof SignalBlock block)) {
            return;
        }
        if (entity.dimension == null) {
            entity.dimension = Signals.dimensionId(serverWorld);
            if (entity.dimension == null) {
                return;
            }
        }
        // Trains run away from the lenses: travel yaw = lens yaw + 180 (x = -sin, z = cos).
        double travelYaw = Math.toRadians(SignalBlock.lensYaw(state) + 180);
        double travelX = -Math.sin(travelYaw);
        double travelZ = Math.cos(travelYaw);
        entity.live = SignalEngine.touch(entity.dimension, pos.asLong(), new SignalEngine.Config(
                block.kind, entity.mode, entity.speedKmh, entity.sectionMeters,
                pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, Math.abs(travelX) < 1.0e-9 ? 0 : travelX,
                Math.abs(travelZ) < 1.0e-9 ? 0 : travelZ,
                entity.trackA, entity.trackB, entity.endSignal, entity.switchNode));
        int now = entity.live.result;
        long[] route = entity.live.route;
        boolean routeChanged = !java.util.Arrays.equals(route, entity.route)
                || Math.abs(entity.live.routeTo - entity.routeTo) > 0.5 || Math.abs(entity.live.routeFrom - entity.routeFrom) > 0.5;
        if (now != entity.result || routeChanged || entity.live.problem != entity.problem) {
            entity.problem = entity.live.problem;
            entity.result = now;
            entity.route = route;
            entity.routeFrom = entity.live.routeFrom;
            entity.routeTo = entity.live.routeTo;
            serverWorld.getChunkManager().markForUpdate(pos);
        }
    }

    @Override
    public void markRemoved() {
        super.markRemoved();
        if (dimension != null) {
            SignalEngine.remove(dimension, pos.asLong());
        }
        live = null;
    }

    @Override
    protected void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        nbt.putInt("Timer", mode);
        nbt.putInt("Speed", speedKmh);
        nbt.putInt("Section", sectionMeters);
        putLink(nbt, "LinkTrackA", trackA);
        putLink(nbt, "LinkTrackB", trackB);
        putLink(nbt, "LinkEnd", endSignal);
        putLink(nbt, "LinkSwitch", switchNode);
    }

    private static void putLink(NbtCompound nbt, String key, long value) {
        if (value != SignalEngine.NO_LINK) {
            nbt.putLong(key, value);
        }
    }

    private static long getLink(NbtCompound nbt, String key) {
        return nbt.contains(key) ? nbt.getLong(key) : SignalEngine.NO_LINK;
    }

    @Override
    public void readNbt(NbtCompound nbt) {
        super.readNbt(nbt);
        setMode(nbt.getInt("Timer"));
        setSpeedKmh(nbt.getInt("Speed"));
        setSectionMeters(nbt.getInt("Section"));
        trackA = getLink(nbt, "LinkTrackA");
        trackB = getLink(nbt, "LinkTrackB");
        endSignal = getLink(nbt, "LinkEnd");
        switchNode = getLink(nbt, "LinkSwitch");
        if (nbt.contains("Shown")) {
            result = nbt.getInt("Shown");
            problem = nbt.getInt("Problem");
        }
        if (nbt.contains("Route")) {
            route = nbt.getLongArray("Route");
            routeFrom = nbt.getDouble("RouteFrom");
            routeTo = nbt.getDouble("RouteTo");
        }
    }

    @Nullable
    @Override
    public Packet<ClientPlayPacketListener> toUpdatePacket() {
        return BlockEntityUpdateS2CPacket.create(this);
    }

    @Override
    public NbtCompound toInitialChunkDataNbt() {
        NbtCompound nbt = createNbt();
        nbt.putInt("Shown", result);
        nbt.putInt("Problem", problem);
        nbt.putLongArray("Route", route);
        nbt.putDouble("RouteFrom", routeFrom);
        nbt.putDouble("RouteTo", routeTo);
        return nbt;
    }

    public void sync() {
        markDirty();
        if (world instanceof ServerWorld serverWorld) {
            serverWorld.getChunkManager().markForUpdate(pos);
        }
    }

    public int getMode() {
        return mode;
    }

    public void setMode(int mode) {
        this.mode = MathHelper.clamp(mode, SignalEngine.MODE_NONE, SignalEngine.MODE_ST);
    }

    public int getSpeedKmh() {
        return speedKmh;
    }

    public void setSpeedKmh(int speedKmh) {
        this.speedKmh = MathHelper.clamp(speedKmh, 0, SignalEngine.MAX_SPEED_KMH);
    }

    public int getSectionMeters() {
        return sectionMeters;
    }

    public void setSectionMeters(int sectionMeters) {
        this.sectionMeters = MathHelper.clamp(sectionMeters, 0, SignalEngine.MAX_SECTION);
    }

    /** The governed rail's two node positions, or {@link SignalEngine#NO_LINK} twice for automatic. */
    public void setTrack(long a, long b) {
        boolean both = a != SignalEngine.NO_LINK && b != SignalEngine.NO_LINK && a != b;
        trackA = both ? a : SignalEngine.NO_LINK;
        trackB = both ? b : SignalEngine.NO_LINK;
    }

    public long getTrackA() {
        return trackA;
    }

    public long getTrackB() {
        return trackB;
    }

    public long getEndSignal() {
        return endSignal;
    }

    public void setEndSignal(long endSignal) {
        this.endSignal = endSignal == pos.asLong() ? SignalEngine.NO_LINK : endSignal;
    }

    public long getSwitchNode() {
        return switchNode;
    }

    public void setSwitchNode(long switchNode) {
        this.switchNode = switchNode;
    }

    /** What the signal shows, {@link SignalEngine#pack}. */
    /** Client: the node block positions of the block this signal guards (empty = unbound). */
    public int getProblem() {
        return problem;
    }

    public long[] getRoute() {
        return route;
    }

    public double getRouteFrom() {
        return routeFrom;
    }

    public double getRouteTo() {
        return routeTo;
    }

    public int getResult() {
        return result;
    }
}
