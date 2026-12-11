package com.stationannouncer.block.shape;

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

/**
 * Holds a Shape Block's {@link ShapeData}. No ticker and NO renderer: the chunk mesh
 * reads the data once per rebuild through the render attachment, nothing runs per frame.
 */
public class ShapeBlockEntity extends BlockEntity implements RenderAttachmentBlockEntity {
    private volatile ShapeData data = ShapeData.DEFAULT;

    public ShapeBlockEntity(BlockPos pos, BlockState state) {
        super(Shapes.BLOCK_ENTITY, pos, state);
    }

    /** {@link #data} as the block state turns it, kept for the state it was made for. */
    private volatile ShapeData turned;
    private volatile ShapeData turnedFrom;
    private volatile BlockState turnedFor;

    /** The shape as it stands in the world (the stored one, turned and flipped by the block state). */
    public ShapeData data() {
        ShapeData stored = data;
        BlockState state = getCachedState();
        int way = state.getBlock() instanceof ShapeBlock ? ShapeBlock.way(state) : 0;
        if (way == 0) {
            return stored;
        }
        ShapeData out = turned;
        if (out == null || turnedFrom != stored || turnedFor != state) {
            out = stored.turned(way);
            turned = out;
            turnedFrom = stored;
            turnedFor = state;
        }
        return out;
    }

    public void set(ShapeData next) {
        if (next == null || next.equals(data())) {
            return;
        }
        data = next;
        markDirty();
        if (world instanceof ServerWorld serverWorld) {
            // what is stored now is the shape as it stands: the state goes back to "not turned"
            BlockState state = getCachedState();
            if (state.getBlock() instanceof ShapeBlock && ShapeBlock.way(state) != 0) {
                serverWorld.setBlockState(pos, state.getBlock().getDefaultState(), Block.NOTIFY_LISTENERS | Block.FORCE_STATE);
            }
            serverWorld.getChunkManager().markForUpdate(pos);
            // Neighbours (fences, panes, our connecting blocks) and entities see the new shape.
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
        ShapeData before = data;
        data = ShapeData.read(nbt);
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
