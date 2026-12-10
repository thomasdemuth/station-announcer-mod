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

    public ShapeData data() {
        return data;
    }

    public void set(ShapeData next) {
        if (next == null || next.equals(data)) {
            return;
        }
        data = next;
        markDirty();
        if (world instanceof ServerWorld serverWorld) {
            serverWorld.getChunkManager().markForUpdate(pos);
            // Neighbours (fences, panes, our connecting blocks) and entities see the new shape.
            serverWorld.updateNeighbors(pos, getCachedState().getBlock());
        }
    }

    @Override
    public Object getRenderAttachmentData() {
        return data;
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
