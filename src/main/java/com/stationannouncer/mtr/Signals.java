package com.stationannouncer.mtr;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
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
import org.mtr.core.simulation.Simulator;

/**
 * Trackside signals: registration, the settings packet and the pump that runs
 * {@link SignalEngine#tick} on each dimension's simulator thread four times a
 * second. One call from {@link MtrStationDecor#register()}; assets come from
 * {@code tools/gen_signal_assets.py}.
 */
public final class Signals {
    private static AbstractBlock.Settings steel() {
        return AbstractBlock.Settings.create().strength(1.5f).sounds(BlockSoundGroup.METAL).nonOpaque().noCollision()
                .luminance(state -> 4);
    }

    public static final SignalBlock AUTOMATIC = new SignalBlock(steel(), SignalEngine.KIND_AUTOMATIC);
    public static final SignalBlock HOME = new SignalBlock(steel(), SignalEngine.KIND_HOME);
    public static final SignalBlock DWARF = new SignalBlock(steel(), SignalEngine.KIND_DWARF);

    /**
     * The mast signals stand on: a 2 px pole like the car-stop marker pole (same gauge and finish, so the
     * two mix in one run). Signals and markers stack on its top, hang under it, or clamp onto its side.
     */
    public static final com.stationannouncer.block.PoleBlock POLE = new com.stationannouncer.block.PoleBlock(
            AbstractBlock.Settings.create().strength(2.0f).sounds(BlockSoundGroup.METAL).nonOpaque(), 1.0);

    public static final BlockEntityType<SignalBlockEntity> SIGNAL_BLOCK_ENTITY =
            BlockEntityType.Builder.create(SignalBlockEntity::new, AUTOMATIC, HOME, DWARF).build(null);

    /** C2S: the signal screen saves (pos, timer mode, posted km/h, timed metres, horizontal). */
    public static final Identifier UPDATE_SIGNAL_C2S = StationAnnouncer.id("update_signal");

    /**
     * C2S: set or clear a signal's manual link (pos, {@code LINK_*}, a, b). Track: a, b = the rail's two node
     * block positions. Block end: a = the end signal's position. Switch: a = the switch node.
     */
    public static final Identifier LINK_SIGNAL_C2S = StationAnnouncer.id("link_signal");
    public static final int LINK_TRACK = 0;
    public static final int LINK_END = 1;
    public static final int LINK_SWITCH = 2;
    public static final int LINK_CLEAR_ALL = 3;

    private static int ticks;

    private Signals() {
    }

    public static void register() {
        registerBlock("signal_automatic", AUTOMATIC);
        registerBlock("signal_home", HOME);
        registerBlock("signal_dwarf", DWARF);
        registerBlock("signal_pole", POLE);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("signal"), SIGNAL_BLOCK_ENTITY);

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_SIGNAL_C2S,
                (server, player, handler, buf, responseSender) -> {
                    BlockPos pos = buf.readBlockPos();
                    int mode = buf.readVarInt();
                    int speed = buf.readVarInt();
                    int section = buf.readVarInt();
                    boolean horizontal = buf.readBoolean();
                    server.execute(() -> {
                        ServerWorld world = player.getServerWorld();
                        if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64.0 * 64.0
                                || !world.canPlayerModifyAt(player, pos)
                                || !(world.getBlockEntity(pos) instanceof SignalBlockEntity signal)) {
                            return;
                        }
                        signal.setMode(mode);
                        signal.setSpeedKmh(speed);
                        signal.setSectionMeters(section);
                        signal.sync();
                        BlockState state = world.getBlockState(pos);
                        if (state.getBlock() instanceof SignalBlock && state.get(SignalBlock.HORIZONTAL) != horizontal) {
                            world.setBlockState(pos, state.with(SignalBlock.HORIZONTAL, horizontal), Block.NOTIFY_ALL);
                        }
                    });
                });

        ServerPlayNetworking.registerGlobalReceiver(LINK_SIGNAL_C2S,
                (server, player, handler, buf, responseSender) -> {
                    BlockPos pos = buf.readBlockPos();
                    int kind = buf.readVarInt();
                    long a = buf.readLong();
                    long b = buf.readLong();
                    server.execute(() -> {
                        ServerWorld world = player.getServerWorld();
                        if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 256.0 * 256.0
                                || !world.canPlayerModifyAt(player, pos)
                                || !(world.getBlockEntity(pos) instanceof SignalBlockEntity signal)) {
                            return;
                        }
                        switch (kind) {
                            case LINK_TRACK -> signal.setTrack(a, b);
                            case LINK_END -> signal.setEndSignal(
                                    world.getBlockEntity(BlockPos.fromLong(a)) instanceof SignalBlockEntity ? a : SignalEngine.NO_LINK);
                            case LINK_SWITCH -> signal.setSwitchNode(a);
                            case LINK_CLEAR_ALL -> {
                                signal.setTrack(SignalEngine.NO_LINK, SignalEngine.NO_LINK);
                                signal.setEndSignal(SignalEngine.NO_LINK);
                                signal.setSwitchNode(SignalEngine.NO_LINK);
                            }
                            default -> {
                                return;
                            }
                        }
                        signal.sync();
                    });
                });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 5 != 0) {
                return;
            }
            for (ServerWorld world : server.getWorlds()) {
                String dimension = dimensionId(world);
                if (dimension == null || !SignalEngine.hasSignals(dimension)) {
                    continue;
                }
                Simulator simulator = BridgeService.simulatorFor(world);
                if (simulator != null) {
                    simulator.run(() -> {
                        try {
                            SignalEngine.tick(simulator);
                        } catch (Throwable t) {
                            StationAnnouncer.LOGGER.warn("[signals] tick failed", t);
                        }
                    });
                }
            }
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> SignalEngine.clear());
        net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
                dispatcher.register(net.minecraft.server.command.CommandManager.literal("signalinfo")
                        .requires(source -> source.hasPermissionLevel(2))
                        .executes(context -> {
                            String dimension = dimensionId(context.getSource().getWorld());
                            String line = dimension == null ? "MTR is not running" : SignalEngine.describeTrains(dimension);
                            context.getSource().sendFeedback(() -> net.minecraft.text.Text.literal("[signal] " + line), false);
                            return 1;
                        })
                        .then(net.minecraft.server.command.CommandManager.argument("pos",
                                        net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                .executes(context -> {
                                    BlockPos pos = net.minecraft.command.argument.BlockPosArgumentType.getBlockPos(context, "pos");
                                    String dimension = dimensionId(context.getSource().getWorld());
                                    String line = dimension == null ? "MTR is not running"
                                            : SignalEngine.describe(dimension, pos.asLong());
                                    context.getSource().sendFeedback(() -> net.minecraft.text.Text.literal("[signal] " + line), false);
                                    return 1;
                                }))));
    }

    /** MTR's id of the world (what {@code Simulator.dimension} holds), or null before MTR is up. */
    static String dimensionId(ServerWorld world) {
        try {
            return org.mtr.mod.Init.getWorldId(new org.mtr.mapping.holder.World(world));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void registerBlock(String name, Block block) {
        Registry.register(Registries.BLOCK, StationAnnouncer.id(name), block);
        BlockItem item = new BlockItem(block, new Item.Settings());
        Registry.register(Registries.ITEM, StationAnnouncer.id(name), item);
        ModContent.OPERATIONS_ENTRIES.add(item);
    }
}
