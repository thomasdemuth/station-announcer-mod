package com.stationannouncer.mtr;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.block.FacingDecorBlock;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;

/**
 * Registration for the MTR-data station decor: the mosaic station-name band,
 * the four iron column variants and the next-train arrow sign. Only
 * classloaded when MTR is present (the renderer needs MTR's station data).
 */
public final class MtrStationDecor {
    private static final VoxelShape MOSAIC_SHAPE = Block.createCuboidShape(0.0, 0.0, 15.0, 16.0, 16.0, 16.0);
    private static final VoxelShape COLUMN_SHAPE = Block.createCuboidShape(3.0, 0.0, 4.0, 13.0, 16.0, 12.0);

    private static AbstractBlock.Settings settings() {
        return AbstractBlock.Settings.create().strength(2.0f).sounds(BlockSoundGroup.METAL).nonOpaque();
    }

    /** The door-opening platform edge (implements MTR's PlatformHelper). */
    public static final PlatformEdgeBlock PLATFORM_EDGE = new PlatformEdgeBlock(ModContent.floorSettings());
    public static final PlatformEdgeSlabBlock PLATFORM_EDGE_SLAB = new PlatformEdgeSlabBlock(ModContent.floorSettings());
    /** The slab edge wearing a material; placed by the slab item, no item of its own. */
    public static final PlatformEdgeMaterialSlabBlock PLATFORM_EDGE_MATERIAL_SLAB =
            new PlatformEdgeMaterialSlabBlock(ModContent.floorSettings());
    public static final StationDecorBlock STATION_NAME_MOSAIC = new StationDecorBlock(settings(), MOSAIC_SHAPE);

    /** Plain and station-tinted columns: pure model blocks, no block entity. */
    public static final ColumnBlock COLUMN_IRON = new ColumnBlock(settings(), COLUMN_SHAPE);
    public static final ColumnBlock COLUMN_IRON_STATION = new ColumnBlock(settings(), COLUMN_SHAPE);

    /** Named columns carry the station-name board (block entity + screen). */
    public static final StationColumnBlock COLUMN_IRON_NAMED = new StationColumnBlock(settings(), COLUMN_SHAPE);
    public static final StationColumnBlock COLUMN_IRON_NAMED_STATION = new StationColumnBlock(settings(), COLUMN_SHAPE);

    /** Railing segment with the black station-name panel (brush to edit). */
    public static final RailingSignBlock ENTRANCE_RAILING_SIGN = new RailingSignBlock(settings());

    /** Emergency exit door: exit-only, alarms, fines anyone coming the wrong way.
     * The strobe throws real light while the alarm sounds. */
    public static final EmergencyExitDoorBlock EMERGENCY_EXIT_DOOR = new EmergencyExitDoorBlock(
            settings().luminance(state ->
                    state.contains(EmergencyExitDoorBlock.ALARM)
                            && state.get(EmergencyExitDoorBlock.ALARM) ? 10 : 0));

    /**
     * Employees-only doors: fixed two-block staff doors that never open, in
     * three finishes — wire mesh, solid black, and off-white for tiled walls.
     * The brush edits the label plate (stored as the decor CustomName).
     */
    public static final EmployeeDoorBlock EMPLOYEE_DOOR_MESH = new EmployeeDoorBlock(settings());
    public static final EmployeeDoorBlock EMPLOYEE_DOOR_BLACK = new EmployeeDoorBlock(settings());
    public static final EmployeeDoorBlock EMPLOYEE_DOOR_WHITE = new EmployeeDoorBlock(settings());

    /**
     * Fare-gate settings: the unit emits light while an indicator is showing,
     * so the GO/STOP pictograms and lenses read at night (MTR's own barriers
     * carry a flat luminance for the same reason).
     */
    private static AbstractBlock.Settings fareGateSettings() {
        return settings().luminance(state ->
                state.contains(TurnstileBlock.INDICATOR)
                        && state.get(TurnstileBlock.INDICATOR) != TurnstileBlock.Indicator.OFF ? 7 : 0);
    }

    /** Fare-control turnstiles: MTR-charging lane + solid end cap. */
    public static final TurnstileBlock TURNSTILE = new TurnstileBlock(fareGateSettings());
    public static final TurnstileBlock TURNSTILE_EXIT = new TurnstileBlock(fareGateSettings(), false);
    public static final TurnstileHeetBlock TURNSTILE_HEET = new TurnstileHeetBlock(fareGateSettings());
    public static final TurnstileHeetBlock TURNSTILE_HEET_EXIT = new TurnstileHeetBlock(fareGateSettings(), false);
    public static final TurnstileCapBlock TURNSTILE_CAP = new TurnstileCapBlock(settings());
    /** Lane data cell (turnstile lower half / HEET lane_lower): animation + lock bookkeeping. */
    public static final BlockEntityType<TurnstileBlockEntity> TURNSTILE_BLOCK_ENTITY =
            BlockEntityType.Builder.create(TurnstileBlockEntity::new, TURNSTILE, TURNSTILE_EXIT,
                    TURNSTILE_HEET, TURNSTILE_HEET_EXIT).build(null);

    /** Holding lights (timed off MTR arrivals) and their hanging hardware. */
    public static final HoldingLightBlock HOLDING_LIGHT_YELLOW = new HoldingLightBlock(
            settings(), false, Block.createCuboidShape(3.0, 10.0, 6.0, 13.0, 16.0, 10.0));
    public static final HoldingLightBlock HOLDING_LIGHT_GREEN = new HoldingLightBlock(
            settings(), true, Block.createCuboidShape(3.0, 10.0, 6.0, 13.0, 16.0, 10.0));
    public static final com.stationannouncer.block.DecorBlock HOLDING_LIGHT_POLE =
            new com.stationannouncer.block.DecorBlock(settings(),
                    Block.createCuboidShape(5.5, 0.0, 5.5, 10.5, 16.0, 10.5));

    /**
     * Plain steel drop pole so hanging PIDS (and zebra boards) can mount lower
     * from the ceiling. 2 px gauge, matching the hanging PIDS's own ceiling
     * stub at x/z 7..9 so the two line up without a step.
     */
    public static final com.stationannouncer.block.DecorBlock PIDS_POLE =
            new com.stationannouncer.block.DecorBlock(settings(),
                    Block.createCuboidShape(7.0, 0.0, 7.0, 9.0, 16.0, 9.0));

    /**
     * Car-stop markers: the little numbered plates that mark where a train of
     * a given length stops, plus a thin pole to hang them lower.
     */
    public static final StopMarkerBlock STOP_MARKER = new StopMarkerBlock(settings());
    /** Turns with the face it is placed against, so markers can hang off a horizontal run too. */
    public static final com.stationannouncer.block.PoleBlock STOP_MARKER_POLE =
            new com.stationannouncer.block.PoleBlock(settings(), 1.0);

    /**
     * NYC elevated-station structure family (EL_STATION_PLAN.md): slim
     * 6 px columns (solid riveted + see-through lattice), plate girder and
     * lattice truss that grow knee braces over a column, and the track decks.
     * Paints: classic green / galvanized silver / station-color tinted, plus
     * station-NAMED solid columns riding the iron-column board machinery
     * (board offset 0.1875 — the el column face plane).
     */
    private static final VoxelShape EL_COLUMN_SHAPE = Block.createCuboidShape(4.7, 0.0, 4.7, 11.3, 16.0, 11.3);

    /** El kit v2 (tools/gen_el2_assets.py): the slim canopy post, plain and station-named. */
    private static final VoxelShape EL2_POST_SHAPE = Block.createCuboidShape(6.0, 0.0, 6.0, 10.0, 16.0, 10.0);
    public static final ColumnBlock EL_POST = new ColumnBlock(settings(), EL2_POST_SHAPE);
    public static final StationColumnBlock EL_POST_NAMED = new StationColumnBlock(settings(), EL2_POST_SHAPE, 0.125f, 24, 12);
    public static final ElRailingSignBlock EL_RAILING_SIGN = new ElRailingSignBlock(settings());
    public static final ElWallSignBlock EL_WALL_SIGN = new ElWallSignBlock(settings());
    public static final ElNameBoardBlock EL_SIGN = new ElNameBoardBlock(settings(),
            Block.createCuboidShape(1.0, 0.0, 7.2, 15.0, 13.6, 8.8), true);
    /** The standing el_sign's end leg, stacked down to the ground (ElSignPoleBlock). */
    public static final ElSignPoleBlock EL_SIGN_POLE = new ElSignPoleBlock(settings());
    /** Lit black entrance sign under the stair hood (tools/gen_el2_stairs.py). */
    public static final ElEntranceSignBlock EL_ENTRANCE_SIGN = new ElEntranceSignBlock(
            AbstractBlock.Settings.create().strength(1.0f).sounds(BlockSoundGroup.METAL).nonOpaque().luminance(state -> 12));
    public static final ElLampPoleBlock EL_LAMP_POLE = new ElLampPoleBlock(settings(),
            Block.createCuboidShape(6.8, 0.0, 0.0, 9.2, 16.0, 2.4));
    public static final ColumnBlock EL_COLUMN = new ColumnBlock(settings(), EL_COLUMN_SHAPE);
    public static final ColumnBlock EL_COLUMN_SILVER = new ColumnBlock(settings(), EL_COLUMN_SHAPE);
    public static final ColumnBlock EL_COLUMN_STATION = new ColumnBlock(settings(), EL_COLUMN_SHAPE);
    public static final StationColumnBlock EL_COLUMN_NAMED =
            new StationColumnBlock(settings(), EL_COLUMN_SHAPE, 0.1875f);
    public static final StationColumnBlock EL_COLUMN_NAMED_STATION =
            new StationColumnBlock(settings(), EL_COLUMN_SHAPE, 0.1875f);
    public static final ColumnBlock EL_LATTICE_COLUMN = new ColumnBlock(settings(), EL_COLUMN_SHAPE);
    public static final ColumnBlock EL_LATTICE_COLUMN_SILVER = new ColumnBlock(settings(), EL_COLUMN_SHAPE);
    public static final ColumnBlock EL_LATTICE_COLUMN_STATION = new ColumnBlock(settings(), EL_COLUMN_SHAPE);
    public static final ElGirderBlock EL_GIRDER = new ElGirderBlock(settings());
    public static final ElGirderBlock EL_GIRDER_SILVER = new ElGirderBlock(settings());
    public static final ElGirderBlock EL_GIRDER_STATION = new ElGirderBlock(settings());
    public static final ElGirderBlock EL_TRUSS = new ElGirderBlock(settings());
    public static final ElGirderBlock EL_TRUSS_SILVER = new ElGirderBlock(settings());
    public static final ElGirderBlock EL_TRUSS_STATION = new ElGirderBlock(settings());
    public static final ElDeckBlock EL_DECK_TIES = new ElDeckBlock(settings());
    public static final ElDeckBlock EL_DECK_PLATE = new ElDeckBlock(settings());

    /**
     * El platform furniture (phase 2 of EL_STATION_PLAN.md): four windscreen
     * materials + two railings as merging runs with shared posts, canopy
     * posts and the two roofs (tile to any platform footprint; fascias and
     * gable ends grow on open edges), and the black station name board.
     */
    private static final VoxelShape EL_SCREEN_SHAPE = Block.createCuboidShape(0.0, 0.0, 6.9, 16.0, 16.0, 9.1);
    private static final VoxelShape EL_RAILING_SHAPE = Block.createCuboidShape(0.0, 0.0, 7.0, 16.0, 15.0, 9.0);
    private static final VoxelShape EL_POST_SHAPE = Block.createCuboidShape(6.2, 0.0, 6.2, 9.8, 16.0, 9.8);
    private static final VoxelShape EL_BOARD_SHAPE = Block.createCuboidShape(1.0, 0.0, 7.2, 15.0, 13.2, 8.8);

    public static final ElScreenBlock EL_WINDSCREEN = new ElScreenBlock(settings(), EL_SCREEN_SHAPE);
    public static final ElScreenBlock EL_WINDSCREEN_CORRUGATED = new ElScreenBlock(settings(), EL_SCREEN_SHAPE);
    public static final ElScreenBlock EL_WINDSCREEN_GLASS = new ElScreenBlock(settings(), EL_SCREEN_SHAPE);
    public static final ElScreenBlock EL_WINDSCREEN_MESH = new ElScreenBlock(settings(), EL_SCREEN_SHAPE);
    public static final ElScreenBlock EL_RAILING_PIPE = new ElScreenBlock(settings(), EL_RAILING_SHAPE);
    public static final ElScreenBlock EL_RAILING_MODERN = new ElScreenBlock(settings(), EL_RAILING_SHAPE);
    // ColumnBlock stack detection: the curved brackets only cap a stack's top
    public static final ColumnBlock EL_CANOPY_POST = new ColumnBlock(settings(), EL_POST_SHAPE);
    public static final ColumnBlock EL_CANOPY_POST_SILVER = new ColumnBlock(settings(), EL_POST_SHAPE);
    public static final ElCanopyBlock EL_CANOPY_FLAT = new ElCanopyBlock(settings(), 3.4);
    public static final ElCanopyBlock EL_CANOPY_FLAT_SILVER = new ElCanopyBlock(settings(), 3.4);
    public static final ElCanopyBlock EL_CANOPY_GABLE = new ElCanopyBlock(settings(), 4.6);
    public static final ElNameBoardBlock EL_NAME_BOARD = new ElNameBoardBlock(settings(), EL_BOARD_SHAPE);

    /**
     * El phase 3 (EL_STATION_PLAN.md): street stairs + entrance portal,
     * station house, and the platform details. House walls, planks and the
     * platform edge are full OPAQUE cubes (vanilla culling); the lamps emit
     * light constantly.
     */
    private static AbstractBlock.Settings opaqueSettings(BlockSoundGroup sounds) {
        return AbstractBlock.Settings.create().strength(2.0f).sounds(sounds);
    }

    private static AbstractBlock.Settings lampSettings() {
        return settings().luminance(state -> 14);
    }

    private static final VoxelShape EL_SLOPE_WALL_SHAPE = Block.createCuboidShape(5.9, 0.0, 0.0, 10.1, 16.0, 16.0);
    private static final VoxelShape EL_SOFFIT_SHAPE = Block.createCuboidShape(0.0, 13.0, 0.0, 16.0, 16.0, 16.0);
    private static final VoxelShape EL_GOOSENECK_SHAPE = Block.createCuboidShape(5.5, 6.0, 5.5, 10.5, 16.0, 15.5);
    private static final VoxelShape EL_LAMP_HEAD_SHAPE = Block.createCuboidShape(5.5, 0.0, 5.5, 10.5, 9.0, 15.5);

    public static final ElSlopeBlock EL_STAIR_SIDE = new ElSlopeBlock(settings(), EL_SLOPE_WALL_SHAPE);
    public static final ElSlopeBlock EL_STAIR_CANOPY = new ElSlopeBlock(settings(),
            Block.createCuboidShape(0.0, 0.0, 0.0, 16.0, 16.0, 16.0));
    public static final ColumnBlock EL_PORTAL_POST = new ColumnBlock(settings(), EL_POST_SHAPE);
    public static final FacingDecorBlock EL_PORTAL_HEADER = new FacingDecorBlock(settings(),
            Block.createCuboidShape(0.0, 5.4, 6.8, 16.0, 15.6, 9.2));
    public static final Block EL_HOUSE_WALL_GREEN = new Block(opaqueSettings(BlockSoundGroup.WOOD));
    public static final Block EL_HOUSE_WALL_GREEN_WINDOW = new Block(opaqueSettings(BlockSoundGroup.WOOD).nonOpaque());
    public static final Block EL_HOUSE_WALL_CREAM = new Block(opaqueSettings(BlockSoundGroup.WOOD));
    public static final Block EL_HOUSE_WALL_CREAM_WINDOW = new Block(opaqueSettings(BlockSoundGroup.WOOD).nonOpaque());
    public static final Block EL_WOOD_PLATFORM = new Block(opaqueSettings(BlockSoundGroup.WOOD));
    public static final FacingDecorBlock EL_PLATFORM_EDGE = new FacingDecorBlock(
            opaqueSettings(BlockSoundGroup.STONE), Block.createCuboidShape(0.0, 0.0, 0.0, 16.0, 16.0, 16.0));
    public static final FacingDecorBlock EL_SOFFIT = new FacingDecorBlock(settings(), EL_SOFFIT_SHAPE);
    public static final ElExitSignBlock EL_EXIT_SIGN = new ElExitSignBlock(settings());
    public static final FacingDecorBlock EL_LAMP_GOOSENECK = new FacingDecorBlock(lampSettings(), EL_GOOSENECK_SHAPE);
    public static final FacingDecorBlock EL_LAMP_POST = new FacingDecorBlock(settings(),
            Block.createCuboidShape(5.6, 0.0, 5.6, 10.4, 16.0, 10.4));
    public static final FacingDecorBlock EL_LAMP_HEAD = new FacingDecorBlock(lampSettings(), EL_LAMP_HEAD_SHAPE);
    public static final FacingDecorBlock EL_LAMP_GOOSENECK_SILVER = new FacingDecorBlock(lampSettings(), EL_GOOSENECK_SHAPE);
    public static final FacingDecorBlock EL_LAMP_POST_SILVER = new FacingDecorBlock(settings(),
            Block.createCuboidShape(5.6, 0.0, 5.6, 10.4, 16.0, 10.4));
    public static final FacingDecorBlock EL_LAMP_HEAD_SILVER = new FacingDecorBlock(lampSettings(), EL_LAMP_HEAD_SHAPE);

    public static final BlockEntityType<StopMarkerBlockEntity> STOP_MARKER_BLOCK_ENTITY =
            BlockEntityType.Builder.create(StopMarkerBlockEntity::new, STOP_MARKER).build(null);

    /** MTA-style sign panels: full block height and half height (wall / hanging / standing). */
    public static final MtaSignBlock MTA_SIGN = new MtaSignBlock(
            AbstractBlock.Settings.create().strength(1.0f).sounds(net.minecraft.sound.BlockSoundGroup.METAL).nonOpaque(), true);
    public static final MtaSignBlock MTA_SIGN_HALF = new MtaSignBlock(
            AbstractBlock.Settings.create().strength(1.0f).sounds(net.minecraft.sound.BlockSoundGroup.METAL).nonOpaque(), false);
    /** One pole for both mounts: drop rod above a hanging sign, post under a standing one. */
    public static final MtaSignPoleBlock MTA_SIGN_POLE = new MtaSignPoleBlock(
            AbstractBlock.Settings.create().strength(1.0f).sounds(net.minecraft.sound.BlockSoundGroup.METAL).nonOpaque());
    /** L-bracket: horizontal arm out of a wall that a hanging sign (or pole) hangs from. */
    public static final MtaSignArmBlock MTA_SIGN_ARM = new MtaSignArmBlock(
            AbstractBlock.Settings.create().strength(1.0f).sounds(net.minecraft.sound.BlockSoundGroup.METAL).nonOpaque());

    public static final BlockEntityType<StationDecorBlockEntity> DECOR_BLOCK_ENTITY =
            BlockEntityType.Builder.create(StationDecorBlockEntity::new,
                    STATION_NAME_MOSAIC, COLUMN_IRON_NAMED, COLUMN_IRON_NAMED_STATION,
                    ENTRANCE_RAILING_SIGN, HOLDING_LIGHT_YELLOW, HOLDING_LIGHT_GREEN,
                    EMPLOYEE_DOOR_MESH, EMPLOYEE_DOOR_BLACK, EMPLOYEE_DOOR_WHITE,
                    EL_COLUMN_NAMED, EL_COLUMN_NAMED_STATION, EL_NAME_BOARD, EL_POST_NAMED, EL_RAILING_SIGN, EL_WALL_SIGN, EL_SIGN, EL_ENTRANCE_SIGN,
                    MTA_SIGN, MTA_SIGN_HALF, EsiKit.POST_NAMED, EsiKit.WINDSCREEN_SIGN).build(null);

    /** Service change poster frame (wall, two-block, lower half = data). */
    public static final ServicePosterBlock SERVICE_POSTER = new ServicePosterBlock(
            AbstractBlock.Settings.create().strength(1.0f).sounds(net.minecraft.sound.BlockSoundGroup.METAL).nonOpaque());
    public static final BlockEntityType<ServicePosterBlockEntity> SERVICE_POSTER_BLOCK_ENTITY =
            BlockEntityType.Builder.create(ServicePosterBlockEntity::new, SERVICE_POSTER).build(null);

    /** C2S: the sign name screen saves (pos + custom name; "" = automatic). */
    public static final Identifier UPDATE_DECOR_C2S = StationAnnouncer.id("update_decor");

    /** C2S: the stop marker's plate editor saves (pos + mounting + the plate list). */
    public static final Identifier UPDATE_STOP_MARKER_C2S = StationAnnouncer.id("update_stop_marker");

    /** C2S: the railing sign's editor saves (pos + name + which faces show + their route bullets). */
    public static final Identifier UPDATE_RAILING_SIGN_C2S = StationAnnouncer.id("update_railing_sign");

    /** C2S: the MTA sign editor saves (pos + the sign faces as JSON). */
    public static final Identifier UPDATE_SIGN_C2S = StationAnnouncer.id("update_sign");


    private MtrStationDecor() {
    }

    public static void register() {
        // {station} in PA announcements: a snapshot of MTR's station areas.
        PaStationNames.register();
        // Train-timed PA announcements + the {access} / train tokens.
        PaTrains.register();

        // The turnstile keeps a per-player fare cooldown map; drop it when the
        // server stops (mainly for singleplayer, where the JVM outlives worlds).
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents.SERVER_STOPPED.register(
                server -> {
                    TurnstileBlock.clearAttempts();
                    EmergencyExitDoorBlock.clearCrossings();
                });

        // Fare machines: an emerald in hand is the quick single top-up at
        // MTR's own rate (1 emerald = $10); anything else opens MTR's real
        // ticket-machine screen — bulk purchases with MTR's bonus curve, and
        // it shows the balance, all with zero GUI code of ours.
        com.stationannouncer.block.FareMachineBlock.FARE_HANDLER = (world, pos, player, heldStack) -> {
            org.mtr.mapping.holder.World holderWorld = new org.mtr.mapping.holder.World(world);
            org.mtr.mapping.holder.PlayerEntity holderPlayer = new org.mtr.mapping.holder.PlayerEntity(player);
            if (heldStack.isOf(net.minecraft.item.Items.EMERALD)) {
                heldStack.decrement(1);
                org.mtr.mod.data.TicketSystem.addBalance(holderWorld, holderPlayer, 10);
                world.playSound(null, pos, net.minecraft.sound.SoundEvents.ENTITY_EXPERIENCE_ORB_PICKUP,
                        net.minecraft.sound.SoundCategory.BLOCKS, 0.6f, 1.4f);
                player.sendMessage(net.minecraft.text.Text.translatable("msg.station_announcer.fare.paid",
                        10, org.mtr.mod.data.TicketSystem.getBalance(holderWorld, holderPlayer)), true);
            } else {
                org.mtr.mod.Init.REGISTRY.sendPacketToClient(
                        new org.mtr.mapping.holder.ServerPlayerEntity(player),
                        new org.mtr.mod.packet.PacketOpenTicketMachineScreen(
                                org.mtr.mod.data.TicketSystem.getBalance(holderWorld, holderPlayer)));
            }
        };

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_DECOR_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            String customName = buf.readString(StationDecorBlockEntity.MAX_NAME_LENGTH);
            // -1 means "leave this light on its own default", so plain ints
            // rather than varints.
            int lightOnSeconds = buf.readInt();
            int lightOffSeconds = buf.readInt();
            StationDecorBlockEntity.HoldIndicator holdIndicator =
                    StationDecorBlockEntity.HoldIndicator.byOrdinal(buf.readByte());
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 64.0 * 64.0
                        && world.canPlayerModifyAt(player, pos)
                        && world.getBlockEntity(pos) instanceof StationDecorBlockEntity decor) {
                    decor.setCustomName(customName);
                    decor.setLightOnSeconds(lightOnSeconds);
                    decor.setLightOffSeconds(lightOffSeconds);
                    decor.setHoldIndicator(holdIndicator);
                    decor.sync();
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_RAILING_SIGN_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            String customName = buf.readString(StationDecorBlockEntity.MAX_NAME_LENGTH);
            boolean front = buf.readBoolean();
            boolean back = buf.readBoolean();
            java.util.List<String> frontRoutes = readRoutes(buf);
            java.util.List<String> backRoutes = readRoutes(buf);
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 64.0 * 64.0
                        && world.canPlayerModifyAt(player, pos)
                        && world.getBlockEntity(pos) instanceof StationDecorBlockEntity decor) {
                    decor.setCustomName(customName);
                    decor.setSignFront(front);
                    decor.setSignBack(back);
                    decor.setFrontRoutes(frontRoutes);
                    decor.setBackRoutes(backRoutes);
                    decor.sync();
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_SIGN_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            com.stationannouncer.mtr.sign.SignFaces faces = com.stationannouncer.mtr.sign.SignFaces.read(buf);
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 64.0 * 64.0
                        && world.canPlayerModifyAt(player, pos)
                        && world.getBlockEntity(pos) instanceof StationDecorBlockEntity decor) {
                    decor.setSign(faces);
                    decor.sync();
                    MtaSignBlock.refreshPlates(world, pos); // model plate off under a resized panel
                }
            });
        });

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_STOP_MARKER_C2S, (server, player, handler, buf, responseSender) -> {
            BlockPos pos = buf.readBlockPos();
            StopMarkerBlock.Style style = buf.readEnumConstant(StopMarkerBlock.Style.class);
            int count = Math.min(buf.readVarInt(), StopMarkerBlockEntity.MAX_SIGNS);
            java.util.List<StopMarkerBlockEntity.Sign> signs = new java.util.ArrayList<>();
            for (int i = 0; i < count; i++) {
                StopMarkerBlockEntity.SignColor color = buf.readEnumConstant(StopMarkerBlockEntity.SignColor.class);
                signs.add(new StopMarkerBlockEntity.Sign(color,
                        buf.readString(StopMarkerBlockEntity.MAX_TEXT_LENGTH)));
            }
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) <= 64.0 * 64.0
                        && world.canPlayerModifyAt(player, pos)
                        && world.getBlockEntity(pos) instanceof StopMarkerBlockEntity marker) {
                    marker.setSigns(signs);
                    marker.sync();
                    // The bracket and the blade stub are geometry, so the
                    // mounting style rides in the blockstate.
                    net.minecraft.block.BlockState state = world.getBlockState(pos);
                    if (state.getBlock() instanceof StopMarkerBlock
                            && StopMarkerBlock.Style.of(state) != style) {
                        world.setBlockState(pos, state
                                        .with(StopMarkerBlock.STANDOFF, style == StopMarkerBlock.Style.BRACKET)
                                        .with(StopMarkerBlock.BLADE, style == StopMarkerBlock.Style.BLADE),
                                Block.NOTIFY_ALL);
                    }
                }
            });
        });

        // Station furniture: things you build a station OUT of.
        // The tile-wall set registers itself (blocks, block entity, packet).
        SubwayWalls.register();
        // Zebra board labels: the brush edits them (board blocks are common).
        ZebraLabels.register();
        // Gap fillers register themselves (blocks, block entity, sounds, packet, store).
        GapFillers.register();
        // Trackside signals + timers (blocks, block entity, packet, engine pump).
        Signals.register();
        Points.register();
        // Curved platform edges + the Curved Platform Creator.
        CurvedPlatforms.register();
        // Wayfinding: exit + place markers, /place, their store.
        Wayfinding.register();

        registerBlock("platform_edge", PLATFORM_EDGE, ModContent.DECORATION_ENTRIES);
        registerBlock("platform_edge_slab", PLATFORM_EDGE_SLAB, ModContent.DECORATION_ENTRIES);
        Registry.register(Registries.BLOCK, StationAnnouncer.id("platform_edge_material_slab"), PLATFORM_EDGE_MATERIAL_SLAB);
        registerBlock("el_post", EL_POST, ModContent.DECORATION_ENTRIES);
        registerBlock("el_post_named", EL_POST_NAMED, ModContent.DECORATION_ENTRIES);
        registerEdgeRun("el_railing_sign", EL_RAILING_SIGN);
        registerEdgeRun("el_wall_sign", EL_WALL_SIGN);
        registerBlock("el_sign", EL_SIGN, ModContent.DECORATION_ENTRIES);
        registerBlock("el_sign_pole", EL_SIGN_POLE, ModContent.DECORATION_ENTRIES);
        registerBlock("el_entrance_sign", EL_ENTRANCE_SIGN, ModContent.DECORATION_ENTRIES);
        registerBlock("mta_sign", MTA_SIGN, ModContent.DECORATION_ENTRIES);
        registerBlock("mta_sign_half", MTA_SIGN_HALF, ModContent.DECORATION_ENTRIES);
        registerBlock("mta_sign_pole", MTA_SIGN_POLE, ModContent.DECORATION_ENTRIES);
        registerBlock("mta_sign_arm", MTA_SIGN_ARM, ModContent.DECORATION_ENTRIES);
        registerBlock("el_platform_lamp", EL_LAMP_POLE, ModContent.DECORATION_ENTRIES);
        registerBlock("station_name_mosaic", STATION_NAME_MOSAIC, ModContent.DECORATION_ENTRIES);
        registerBlock("column_iron", COLUMN_IRON, ModContent.DECORATION_ENTRIES);
        registerBlock("column_iron_station", COLUMN_IRON_STATION, ModContent.DECORATION_ENTRIES);
        registerBlock("column_iron_named", COLUMN_IRON_NAMED, ModContent.DECORATION_ENTRIES);
        registerBlock("column_iron_named_station", COLUMN_IRON_NAMED_STATION, ModContent.DECORATION_ENTRIES);
        registerBlock("el_column", EL_COLUMN, null);
        registerBlock("el_column_silver", EL_COLUMN_SILVER, null);
        registerBlock("el_column_station", EL_COLUMN_STATION, null);
        registerBlock("el_column_named", EL_COLUMN_NAMED, null);
        registerBlock("el_column_named_station", EL_COLUMN_NAMED_STATION, null);
        registerBlock("el_lattice_column", EL_LATTICE_COLUMN, null);
        registerBlock("el_lattice_column_silver", EL_LATTICE_COLUMN_SILVER, null);
        registerBlock("el_lattice_column_station", EL_LATTICE_COLUMN_STATION, null);
        registerBlock("el_girder", EL_GIRDER, null);
        registerBlock("el_girder_silver", EL_GIRDER_SILVER, null);
        registerBlock("el_girder_station", EL_GIRDER_STATION, null);
        registerBlock("el_truss", EL_TRUSS, null);
        registerBlock("el_truss_silver", EL_TRUSS_SILVER, null);
        registerBlock("el_truss_station", EL_TRUSS_STATION, null);
        registerBlock("el_deck_ties", EL_DECK_TIES, null);
        registerBlock("el_deck_plate", EL_DECK_PLATE, null);
        registerBlock("el_windscreen", EL_WINDSCREEN, null);
        registerBlock("el_windscreen_corrugated", EL_WINDSCREEN_CORRUGATED, null);
        registerBlock("el_windscreen_glass", EL_WINDSCREEN_GLASS, null);
        registerBlock("el_windscreen_mesh", EL_WINDSCREEN_MESH, null);
        registerBlock("el_railing_pipe", EL_RAILING_PIPE, null);
        registerBlock("el_railing_modern", EL_RAILING_MODERN, null);
        registerBlock("el_canopy_post", EL_CANOPY_POST, null);
        registerBlock("el_canopy_post_silver", EL_CANOPY_POST_SILVER, null);
        registerBlock("el_canopy_flat", EL_CANOPY_FLAT, null);
        registerBlock("el_canopy_flat_silver", EL_CANOPY_FLAT_SILVER, null);
        registerBlock("el_canopy_gable", EL_CANOPY_GABLE, null);
        registerBlock("el_name_board", EL_NAME_BOARD, null);
        registerBlock("el_stair_side", EL_STAIR_SIDE, null);
        registerBlock("el_stair_canopy", EL_STAIR_CANOPY, null);
        registerBlock("el_portal_post", EL_PORTAL_POST, null);
        registerBlock("el_portal_header", EL_PORTAL_HEADER, null);
        registerBlock("el_house_wall_green", EL_HOUSE_WALL_GREEN, null);
        registerBlock("el_house_wall_green_window", EL_HOUSE_WALL_GREEN_WINDOW, null);
        registerBlock("el_house_wall_cream", EL_HOUSE_WALL_CREAM, null);
        registerBlock("el_house_wall_cream_window", EL_HOUSE_WALL_CREAM_WINDOW, null);
        registerBlock("el_wood_platform", EL_WOOD_PLATFORM, null);
        registerBlock("el_platform_edge", EL_PLATFORM_EDGE, null);
        registerBlock("el_soffit", EL_SOFFIT, null);
        registerBlock("el_exit_sign", EL_EXIT_SIGN, null);
        registerBlock("el_lamp_gooseneck", EL_LAMP_GOOSENECK, null);
        registerBlock("el_lamp_post", EL_LAMP_POST, null);
        registerBlock("el_lamp_head", EL_LAMP_HEAD, null);
        registerBlock("el_lamp_gooseneck_silver", EL_LAMP_GOOSENECK_SILVER, null);
        registerBlock("el_lamp_post_silver", EL_LAMP_POST_SILVER, null);
        registerBlock("el_lamp_head_silver", EL_LAMP_HEAD_SILVER, null);
        registerBlock("entrance_railing_sign", ENTRANCE_RAILING_SIGN, ModContent.DECORATION_ENTRIES);
        registerBlock("emergency_exit_door", EMERGENCY_EXIT_DOOR, ModContent.DECORATION_ENTRIES);
        registerBlock("employee_door_mesh", EMPLOYEE_DOOR_MESH, ModContent.DECORATION_ENTRIES);
        registerBlock("employee_door_black", EMPLOYEE_DOOR_BLACK, ModContent.DECORATION_ENTRIES);
        registerBlock("employee_door_white", EMPLOYEE_DOOR_WHITE, ModContent.DECORATION_ENTRIES);
        registerBlock("service_poster", SERVICE_POSTER, ModContent.OPERATIONS_ENTRIES);
        // Hangs on what is behind it: slides back onto a column's face (block/Snug).
        com.stationannouncer.block.Snug.registerHung(SERVICE_POSTER,
                state -> state.get(ServicePosterBlock.FACING).getOpposite());
        registerBlock("turnstile", TURNSTILE, ModContent.DECORATION_ENTRIES);
        registerBlock("turnstile_exit", TURNSTILE_EXIT, ModContent.DECORATION_ENTRIES);
        registerBlock("turnstile_heet", TURNSTILE_HEET, ModContent.DECORATION_ENTRIES);
        registerBlock("turnstile_heet_exit", TURNSTILE_HEET_EXIT, ModContent.DECORATION_ENTRIES);
        registerBlock("turnstile_cap", TURNSTILE_CAP, ModContent.DECORATION_ENTRIES);
        registerBlock("stop_marker", STOP_MARKER, ModContent.DECORATION_ENTRIES);
        registerBlock("stop_marker_pole", STOP_MARKER_POLE, ModContent.DECORATION_ENTRIES);

        // Equipment: driven by live train data, and the poles that carry it.
        registerBlock("holding_light_yellow", HOLDING_LIGHT_YELLOW, ModContent.OPERATIONS_ENTRIES);
        registerBlock("holding_light_green", HOLDING_LIGHT_GREEN, ModContent.OPERATIONS_ENTRIES);
        registerBlock("holding_light_pole", HOLDING_LIGHT_POLE, ModContent.OPERATIONS_ENTRIES);
        registerBlock("pids_pole", PIDS_POLE, ModContent.OPERATIONS_ENTRIES);

        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("station_decor"), DECOR_BLOCK_ENTITY);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("service_poster"), SERVICE_POSTER_BLOCK_ENTITY);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("stop_marker"), STOP_MARKER_BLOCK_ENTITY);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("turnstile"), TURNSTILE_BLOCK_ENTITY);
    }

    /** One face's route bullets off the wire, capped both in count and in length. */
    private static java.util.List<String> readRoutes(net.minecraft.network.PacketByteBuf buf) {
        int count = Math.min(buf.readVarInt(), StationDecorBlockEntity.MAX_ROUTE_BULLETS);
        java.util.List<String> routes = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            routes.add(buf.readString(StationDecorBlockEntity.MAX_ROUTE_NAME_LENGTH));
        }
        return routes;
    }

    /** @param tab which creative tab the block's item belongs in. */
    private static void registerEdgeRun(String name, Block block) {
        Registry.register(Registries.BLOCK, StationAnnouncer.id(name), block);
        BlockItem item = new com.stationannouncer.item.EdgeRunItem(block, new Item.Settings());
        Registry.register(Registries.ITEM, StationAnnouncer.id(name), item);
        ModContent.DECORATION_ENTRIES.add(item);
    }

    private static void registerBlock(String name, Block block,
                                      java.util.List<net.minecraft.item.ItemConvertible> tab) {
        Registry.register(Registries.BLOCK, StationAnnouncer.id(name), block);
        BlockItem item = block == PLATFORM_EDGE || block == PLATFORM_EDGE_SLAB ? new PlatformEdgeItem(block, new Item.Settings())
                : new BlockItem(block, new Item.Settings());
        Registry.register(Registries.ITEM, StationAnnouncer.id(name), item);
        if (tab != null) {
            tab.add(item); // null = registered but hidden (deprecated v1 el kit)
        }
    }
}
