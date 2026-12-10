package com.stationannouncer.block.shape;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.function.Consumer;

/**
 * Free-form phase 3: the Shape Block. Registration and the one packet (the editor's save,
 * also used by "pick a material"). Assets: {@code tools/gen_shape_assets.py}.
 */
public final class Shapes {
    public static final ShapeBlock BLOCK = new ShapeBlock(AbstractBlock.Settings.create().strength(1.5f, 6.0f)
            .sounds(BlockSoundGroup.STONE).nonOpaque().dynamicBounds());
    public static final ShapeBlockItem ITEM = new ShapeBlockItem(BLOCK, new Item.Settings());
    public static final BlockEntityType<ShapeBlockEntity> BLOCK_ENTITY =
            BlockEntityType.Builder.create(ShapeBlockEntity::new, BLOCK).build(null);

    /** C2S: pos, 4 longs (a 16×16 section), axis, from, to, texture block id: the block becomes that extrusion. */
    public static final Identifier UPDATE_C2S = StationAnnouncer.id("shape_update");
    /** C2S: pos, block id: every pixel of the shape wears that block's texture. */
    public static final Identifier MATERIAL_C2S = StationAnnouncer.id("shape_material");

    /** Opens the editor; set by the client. */
    public static Consumer<ShapeBlockEntity> OPENER = shape -> {
    };

    private Shapes() {
    }

    /** A block usable as a texture (air and Shape Blocks themselves are not). */
    public static Block texture(Block block) {
        return block == null || block.getDefaultState().isAir() || block instanceof ShapeBlock
                ? net.minecraft.block.Blocks.SMOOTH_STONE : block;
    }

    public static void register() {
        Registry.register(Registries.BLOCK, StationAnnouncer.id("shape_block"), BLOCK);
        Registry.register(Registries.ITEM, StationAnnouncer.id("shape_block"), ITEM);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("shape_block"), BLOCK_ENTITY);
        ModContent.DECORATION_ENTRIES.add(ITEM);

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            long[] bits = {buf.readLong(), buf.readLong(), buf.readLong(), buf.readLong()};
            int axis = buf.readByte();
            int from = buf.readByte();
            int to = buf.readByte();
            Identifier material = buf.readIdentifier();
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64.0 * 64.0 || !world.canPlayerModifyAt(player, pos)
                        || !(world.getBlockEntity(pos) instanceof ShapeBlockEntity shape)
                        || (bits[0] | bits[1] | bits[2] | bits[3]) == 0 || axis < 0 || axis > 2 || from < 0 || to > 16
                        || from >= to) {
                    return;
                }
                shape.set(ShapeData.extrude(bits, axis, from, to, texture(Registries.BLOCK.get(material))));
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(MATERIAL_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            Identifier material = buf.readIdentifier();
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 64.0 * 64.0 && world.canPlayerModifyAt(player, pos)
                        && world.getBlockEntity(pos) instanceof ShapeBlockEntity shape) {
                    shape.set(shape.data().retextured(texture(Registries.BLOCK.get(material))));
                }
            });
        });
        ShapeEdits.register();
    }
}
