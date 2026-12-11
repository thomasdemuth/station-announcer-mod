package com.stationannouncer.client.render;

import com.stationannouncer.block.Nudge;
import com.stationannouncer.block.Nudges;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;

/** The client's copy of the world's nudged-block offsets ({@link Nudge#CLIENT}) and the re-mesh when one changes. */
@Environment(EnvType.CLIENT)
public final class NudgeClient {
    /** Client thread only; {@link Nudge#CLIENT} gets a fresh copy after every change. */
    private static final Long2LongOpenHashMap MAP = new Long2LongOpenHashMap();

    private NudgeClient() {
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(Nudges.SYNC_S2C, (client, handler, buf, sender) -> {
            boolean first = buf.readBoolean();
            int count = buf.readInt();
            long[] data = new long[count * 2];
            for (int i = 0; i < data.length; i++) {
                data[i] = buf.readLong();
            }
            client.execute(() -> {
                if (first) {
                    long[] old = MAP.keySet().toLongArray();
                    MAP.clear();
                    for (long pos : old) {
                        remesh(client, pos);
                    }
                }
                for (int i = 0; i < data.length; i += 2) {
                    MAP.put(data[i], data[i + 1]);
                    remesh(client, data[i]);
                }
                publish();
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(Nudges.SET_S2C, (client, handler, buf, sender) -> {
            long pos = buf.readLong();
            long value = buf.readLong();
            client.execute(() -> {
                if (value == 0) {
                    MAP.remove(pos);
                } else {
                    MAP.put(pos, value);
                }
                publish();
                remesh(client, pos);
            });
        });
        ClientPlayNetworking.registerGlobalReceiver(com.stationannouncer.block.NudgeSelection.SYNC_S2C, (client, handler, buf, sender) -> {
            long[] picked = new long[buf.readVarInt()];
            for (int i = 0; i < picked.length; i++) {
                picked[i] = buf.readLong();
            }
            client.execute(() -> selection = picked);
        });
        net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents.AFTER_ENTITIES.register(NudgeClient::drawSelection);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(() -> {
            selection = new long[0];
            MAP.clear();
            publish();
        }));
    }

    /** The blocks this player picked with the Nudge Tool (the server's list). Client thread. */
    private static long[] selection = new long[0];

    /** An amber box round every selected block (where it stands now, offset included) while the tool is held. */
    private static void drawSelection(net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext context) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (selection.length == 0 || client.player == null || client.world == null
                || !(client.player.getMainHandStack().getItem() instanceof com.stationannouncer.item.NudgeToolItem
                || client.player.getOffHandStack().getItem() instanceof com.stationannouncer.item.NudgeToolItem
                || com.stationannouncer.client.axiom.VirtualTools.nudge())) {
            return;
        }
        net.minecraft.util.math.Vec3d camera = context.camera().getPos();
        net.minecraft.client.render.VertexConsumer lines = OverlayBuffers.get().getBuffer(net.minecraft.client.render.RenderLayer.getLines());
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (long packed : selection) {
            pos.set(packed);
            if (pos.getSquaredDistance(camera) > 96 * 96) {
                continue;
            }
            net.minecraft.block.BlockState state = client.world.getBlockState(pos);
            net.minecraft.util.shape.VoxelShape shape = state.getOutlineShape(client.world, pos);
            net.minecraft.util.math.Box box = (shape.isEmpty() ? new net.minecraft.util.math.Box(0, 0, 0, 1, 1, 1) : shape.getBoundingBox())
                    .offset(pos.getX() - camera.x, pos.getY() - camera.y, pos.getZ() - camera.z).expand(0.01);
            net.minecraft.client.render.WorldRenderer.drawBox(context.matrixStack(), lines, box, 1.0f, 0.72f, 0.1f, 1.0f);
        }
    }

    private static void publish() {
        Nudge.mark(MAP);
        Nudge.CLIENT = MAP.isEmpty() ? null : new Long2LongOpenHashMap(MAP);
    }

    private static void remesh(MinecraftClient client, long packedPos) {
        if (client.worldRenderer == null || client.world == null) {
            return;
        }
        int x = BlockPos.unpackLongX(packedPos);
        int y = BlockPos.unpackLongY(packedPos);
        int z = BlockPos.unpackLongZ(packedPos);
        client.worldRenderer.scheduleBlockRenders(x - 1, y - 1, z - 1, x + 1, y + 1, z + 1);
    }
}
