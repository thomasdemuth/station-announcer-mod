package com.stationannouncer.block.combo;

import net.fabricmc.fabric.api.rendering.data.v1.RenderAttachmentBlockEntity;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.listener.ClientPlayPacketListener;
import net.minecraft.network.packet.Packet;
import net.minecraft.network.packet.s2c.play.BlockEntityUpdateS2CPacket;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/** Holds a {@link ComboBlock}'s parts. No ticker and no renderer: the chunk mesh reads them once per rebuild. */
public class ComboBlockEntity extends BlockEntity implements RenderAttachmentBlockEntity {
    private volatile ComboData data = ComboData.EMPTY;

    public ComboBlockEntity(BlockPos pos, BlockState state) {
        super(Combos.BLOCK_ENTITY, pos, state);
    }

    private volatile ComboData turned;
    private volatile ComboData turnedFrom;
    private volatile BlockState turnedFor;

    /** The parts as they stand in the world (the stored ones, turned and flipped by the block state). */
    public ComboData data() {
        ComboData stored = data;
        BlockState state = getCachedState();
        int way = state.getBlock() instanceof ComboBlock ? ComboBlock.way(state) : 0;
        if (way == 0) {
            return stored;
        }
        ComboData out = turned;
        if (out == null || turnedFrom != stored || turnedFor != state) {
            out = stored.turned(way);
            turned = out;
            turnedFrom = stored;
            turnedFor = state;
        }
        return out;
    }

    public void set(ComboData next) {
        if (next == null || next.equals(data())) {
            return;
        }
        data = next;
        markDirty();
        if (world instanceof ServerWorld serverWorld) {
            // what is stored now is how the parts stand: the state goes back to "not turned"
            BlockState state = getCachedState();
            BlockState plain = state.getBlock().getDefaultState().with(ComboBlock.LIGHT, next.light());
            if (state.getBlock() instanceof ComboBlock && state != plain) {
                serverWorld.setBlockState(pos, plain, Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            }
            serverWorld.getChunkManager().markForUpdate(pos);
            serverWorld.updateNeighbors(pos, getCachedState().getBlock());
        }
    }

    @Override
    public Object getRenderAttachmentData() {
        return data();
    }

    @Override
    public void readNbt(NbtCompound nbt) {
        super.readNbt(nbt);
        ComboData before = data;
        data = ComboData.read(nbt);
        if (world != null && world.isClient && !data.equals(before)) {
            world.updateListeners(pos, getCachedState(), getCachedState(), Block.REDRAW_ON_MAIN_THREAD);
        }
    }

    @Override
    protected void writeNbt(NbtCompound nbt) {
        super.writeNbt(nbt);
        data.write(nbt);
    }

    @Override
    public Packet<ClientPlayPacketListener> toUpdatePacket() {
        return BlockEntityUpdateS2CPacket.create(this);
    }

    @Override
    public NbtCompound toInitialChunkDataNbt() {
        return createNbt();
    }
}
