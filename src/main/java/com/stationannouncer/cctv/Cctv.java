package com.stationannouncer.cctv;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * CCTV: cameras, the monitors conductors watch on curved platforms, and the
 * link tool between them. Registration and the two settings packets live
 * here; the live picture is entirely client-side ({@code client.cctv}).
 */
public final class Cctv {
    private Cctv() {
    }

    /** Opens the brush settings screen for a camera or monitor; installed by the client. */
    public static Consumer<BlockEntity> OPEN_SCREEN = be -> {
    };

    private static final Identifier BRUSH_ID = new Identifier("mtr", "brush");

    public static final Identifier UPDATE_CAMERA_C2S = StationAnnouncer.id("cctv_camera_update");
    public static final Identifier UPDATE_SCREEN_C2S = StationAnnouncer.id("cctv_screen_update");

    private static final double MAX_EDIT_DISTANCE_SQ = 64 * 64;

    public static final CctvCameraBlock CAMERA = new CctvCameraBlock(AbstractBlock.Settings.create()
            .strength(1.5f, 6.0f).sounds(BlockSoundGroup.METAL).nonOpaque());
    public static final CctvScreenBlock CRT_HANGING = screen(CctvScreenBlock.Kind.CRT_HANGING);
    public static final CctvScreenBlock CRT_WALL = screen(CctvScreenBlock.Kind.CRT_WALL);
    public static final CctvScreenBlock LCD_HANGING = screen(CctvScreenBlock.Kind.LCD_HANGING);
    public static final CctvScreenBlock LCD_WALL = screen(CctvScreenBlock.Kind.LCD_WALL);

    public static final CctvLinkItem LINK = new CctvLinkItem(new Item.Settings().maxCount(1));

    public static final BlockEntityType<CctvCameraBlockEntity> CAMERA_BLOCK_ENTITY =
            BlockEntityType.Builder.create(CctvCameraBlockEntity::new, CAMERA).build(null);
    public static final BlockEntityType<CctvScreenBlockEntity> SCREEN_BLOCK_ENTITY =
            BlockEntityType.Builder.create(CctvScreenBlockEntity::new, CRT_HANGING, CRT_WALL, LCD_HANGING, LCD_WALL)
                    .build(null);

    private static CctvScreenBlock screen(CctvScreenBlock.Kind kind) {
        return new CctvScreenBlock(AbstractBlock.Settings.create().strength(1.5f, 6.0f)
                .sounds(BlockSoundGroup.METAL).nonOpaque(), kind);
    }

    public static boolean isBrush(ItemStack stack) {
        return BRUSH_ID.equals(Registries.ITEM.getId(stack.getItem()));
    }

    public static void register() {
        block("cctv_camera", CAMERA);
        block("cctv_crt_hanging", CRT_HANGING);
        block("cctv_crt_wall", CRT_WALL);
        block("cctv_lcd_hanging", LCD_HANGING);
        block("cctv_lcd_wall", LCD_WALL);
        Registry.register(Registries.ITEM, StationAnnouncer.id("cctv_link"), LINK);
        ModContent.OPERATIONS_ENTRIES.add(LINK);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("cctv_camera"), CAMERA_BLOCK_ENTITY);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("cctv_screen"), SCREEN_BLOCK_ENTITY);
        registerPackets();
    }

    private static void block(String id, net.minecraft.block.Block block) {
        Registry.register(Registries.BLOCK, StationAnnouncer.id(id), block);
        BlockItem item = new BlockItem(block, new Item.Settings());
        Registry.register(Registries.ITEM, StationAnnouncer.id(id), item);
        ModContent.OPERATIONS_ENTRIES.add(item);
    }

    private static boolean canEdit(ServerPlayerEntity player, BlockPos pos) {
        ServerWorld world = player.getServerWorld();
        return player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= MAX_EDIT_DISTANCE_SQ
                && world.canPlayerModifyAt(player, pos);
    }

    private static void registerPackets() {
        ServerPlayNetworking.registerGlobalReceiver(UPDATE_CAMERA_C2S, (server, player, handler, buf, sender) -> {
            BlockPos pos = buf.readBlockPos();
            String name = buf.readString(CctvCameraBlockEntity.MAX_NAME);
            float pan = buf.readFloat();
            float tilt = buf.readFloat();
            float fov = buf.readFloat();
            server.execute(() -> {
                if (canEdit(player, pos) && player.getServerWorld().getBlockEntity(pos) instanceof CctvCameraBlockEntity camera) {
                    camera.apply(name, pan, tilt, fov);
                }
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(UPDATE_SCREEN_C2S, (server, player, handler, buf, sender) -> {
            BlockPos pos = buf.readBlockPos();
            int count = Math.min(buf.readVarInt(), CctvScreenBlockEntity.MAX_CAMERAS);
            List<BlockPos> cameras = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                cameras.add(buf.readBlockPos());
            }
            CctvScreenBlockEntity.Settings settings = CctvScreenBlockEntity.Settings.read(buf);
            server.execute(() -> {
                if (canEdit(player, pos) && player.getServerWorld().getBlockEntity(pos) instanceof CctvScreenBlockEntity screen) {
                    // Only reorder / remove from the screen's own list: adding goes through the link tool.
                    List<BlockPos> kept = new ArrayList<>();
                    for (BlockPos camera : cameras) {
                        if (screen.getCameras().contains(camera) && !kept.contains(camera)) {
                            kept.add(camera);
                        }
                    }
                    screen.apply(kept, settings);
                }
            });
        });
    }
}
