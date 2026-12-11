package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.ShapeBlock;
import com.stationannouncer.block.shape.ShapeBlockEntity;
import com.stationannouncer.block.shape.Shapes;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.model.loading.v1.ModelLoadingPlugin;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;

/**
 * Shape Block, client side: its model, the editor opener, and "pick a material" (after the
 * editor's Pick…, the next block right-clicked gives the shape its texture).
 */
@Environment(EnvType.CLIENT)
public final class ShapesClient {
    private static final long PICK_TIMEOUT_MILLIS = 30_000;
    private static BlockPos picking;
    private static long pickingSince;

    private ShapesClient() {
    }

    public static void register() {
        ModelLoadingPlugin.register(context -> context.registerBlockStateResolver(Shapes.BLOCK, resolver -> {
            FreeShapeModel model = new FreeShapeModel();
            for (BlockState state : resolver.block().getStateManager().getStates()) {
                resolver.setModel(state, model);
            }
        }));
        ModelLoadingPlugin.register(context -> context.registerBlockStateResolver(com.stationannouncer.block.combo.Combos.BLOCK, resolver -> {
            ComboModel model = new ComboModel();
            for (BlockState state : resolver.block().getStateManager().getStates()) {
                resolver.setModel(state, model);
            }
        }));
        Shapes.OPENER = shape -> MinecraftClient.getInstance().setScreen(new ShapeScreen(shape));
        ShapeWandClient.register();
        CopyToolClient.register();

        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!world.isClient || picking == null || hand != Hand.MAIN_HAND) {
                return ActionResult.PASS;
            }
            BlockPos target = picking;
            picking = null;
            if (System.currentTimeMillis() - pickingSince > PICK_TIMEOUT_MILLIS
                    || !(world.getBlockEntity(target) instanceof ShapeBlockEntity shape)) {
                return ActionResult.PASS;
            }
            Block block = world.getBlockState(hit.getBlockPos()).getBlock();
            if (block instanceof ShapeBlock) {
                block = ShapeBlock.data(world, hit.getBlockPos()).material();
            }
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeBlockPos(target);
            buf.writeIdentifier(Registries.BLOCK.getId(block));
            ClientPlayNetworking.send(Shapes.MATERIAL_C2S, buf);
            player.sendMessage(Text.translatable("msg.station_announcer.shape.material", block.getName()), true);
            return ActionResult.FAIL;
        });
    }

    /** The next block right-clicked becomes the texture of the shape at {@code pos}. */
    public static void pickMaterialFor(BlockPos pos) {
        picking = pos.toImmutable();
        pickingSince = System.currentTimeMillis();
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(Text.translatable("msg.station_announcer.shape.pick"), true);
        }
    }

    /** The block becomes the section pushed through it. */
    public static void send(BlockPos pos, long[] section, int axis, int from, int to, Block texture) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(pos);
        for (int i = 0; i < 4; i++) {
            buf.writeLong(section[i]);
        }
        buf.writeByte(axis);
        buf.writeByte(from);
        buf.writeByte(to);
        buf.writeIdentifier(Registries.BLOCK.getId(texture));
        ClientPlayNetworking.send(Shapes.UPDATE_C2S, buf);
    }
}
