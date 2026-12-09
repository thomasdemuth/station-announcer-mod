package com.stationannouncer.mtr;

import com.stationannouncer.mtraddon.signal.PointsEngine;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

/**
 * A point machine's settings: this switch's throw time (-1 = the server's
 * {@code points.throwSeconds}) and the position last asked for by hand or
 * redstone (put back after a restart). What the points are doing comes from
 * {@link PointsEngine} and travels to clients as {@code Shown}.
 */
public class PointMachineBlockEntity extends BlockEntity {
    private int throwSeconds = -1;
    private int wanted = -1;
    /** The branch whose trains get the switch first, -1 = whichever train is nearer. */
    private int priority = -1;
    /** {@link PointsEngine#pack}; on the server the last value sent. */
    private int result;

    private PointsEngine.Machine live;
    private String dimension;
    private boolean restored;

    public PointMachineBlockEntity(BlockPos pos, BlockState state) {
        super(Points.MACHINE_BLOCK_ENTITY, pos, state);
    }

    public static void serverTick(World world, BlockPos pos, BlockState state, PointMachineBlockEntity entity) {
        if ((world.getTime() + pos.asLong()) % 5 != 0 || !(world instanceof ServerWorld serverWorld)) {
            return;
        }
        if (entity.dimension == null) {
            entity.dimension = Signals.dimensionId(serverWorld);
            if (entity.dimension == null) {
                return;
            }
        }
        entity.live = PointsEngine.touch(entity.dimension, pos.asLong(), new PointsEngine.Config(
                pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, entity.throwSeconds, entity.priority));
        int now = entity.live.result;
        if (!entity.restored && PointsEngine.bound(now)) {
            entity.restored = true;
            if (entity.wanted >= 0) {
                PointsEngine.request(entity.live, entity.wanted);
            }
        }
        if (now != entity.result) {
            boolean started = PointsEngine.target(now) != PointsEngine.position(now)
                    && PointsEngine.target(now) != PointsEngine.target(entity.result);
            boolean landed = PointsEngine.target(now) == PointsEngine.position(now)
                    && PointsEngine.position(now) != PointsEngine.position(entity.result);
            entity.result = now;
            serverWorld.getChunkManager().markForUpdate(pos);
            if (started) {
                world.playSound(null, pos, SoundEvents.BLOCK_PISTON_EXTEND, SoundCategory.BLOCKS, 0.5f, 0.6f);
            } else if (landed) {
                world.playSound(null, pos, SoundEvents.BLOCK_IRON_TRAPDOOR_CLOSE, SoundCategory.BLOCKS, 0.7f, 0.7f);
            }
        }
    }

    /** Right-click: the next position round. */
    public void throwByHand(PlayerEntity player) {
        if (live == null || !PointsEngine.bound(live.result)) {
            player.sendMessage(Text.literal("No switch within 8 blocks of this point machine"), true);
            return;
        }
        int count = Math.max(1, PointsEngine.branches(live.result));
        int next = (PointsEngine.target(live.result) + 1) % count;
        ask(next);
        String name = positionName(next, count);
        player.sendMessage(Text.literal(PointsEngine.locked(live.result)
                ? "Switch is locked by a train - it will move to " + name + " when clear"
                : "Switch: moving to " + name), true);
    }

    /** Hand or redstone asks for a position; remembered across restarts. */
    public void ask(int position) {
        wanted = Math.max(0, position);
        markDirty();
        PointsEngine.request(live, wanted);
    }

    public static String positionName(int position, int count) {
        if (position == 0) {
            return "normal";
        }
        return count <= 2 ? "diverging" : "diverging " + position;
    }

    @Override
    public void markRemoved() {
        super.markRemoved();
        if (dimension != null) {
            PointsEngine.remove(dimension, pos.asLong());
        }
        live = null;
    }

    @Override
    protected void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        nbt.putInt("Throw", throwSeconds);
        nbt.putInt("Wanted", wanted);
        nbt.putInt("Priority", priority);
    }

    @Override
    public void readNbt(NbtCompound nbt) {
        super.readNbt(nbt);
        setThrowSeconds(nbt.contains("Throw") ? nbt.getInt("Throw") : -1);
        wanted = nbt.contains("Wanted") ? nbt.getInt("Wanted") : -1;
        setPriority(nbt.contains("Priority") ? nbt.getInt("Priority") : -1);
        if (nbt.contains("Shown")) {
            result = nbt.getInt("Shown");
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
        return nbt;
    }

    public void sync() {
        markDirty();
        if (world instanceof ServerWorld serverWorld) {
            serverWorld.getChunkManager().markForUpdate(pos);
        }
    }

    public int getThrowSeconds() {
        return throwSeconds;
    }

    public void setThrowSeconds(int throwSeconds) {
        this.throwSeconds = MathHelper.clamp(throwSeconds, -1, PointsEngine.MAX_THROW_SECONDS);
    }

    public int getPriority() {
        return priority;
    }

    public void setPriority(int priority) {
        this.priority = MathHelper.clamp(priority, -1, PointsEngine.MAX_BRANCHES - 1);
    }

    /** {@link PointsEngine#pack}. */
    public int getResult() {
        return result;
    }
}
