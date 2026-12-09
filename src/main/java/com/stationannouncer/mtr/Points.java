package com.stationannouncer.mtr;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.stationannouncer.mtraddon.signal.PointsEngine;
import com.stationannouncer.mtraddon.signal.RouteChoice;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.AbstractBlock;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.item.BlockItem;
import net.minecraft.item.Item;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.BlockSoundGroup;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.mtr.core.simulation.Simulator;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Points (switches): the point machine block, its settings packet, the pump
 * that runs {@link PointsEngine#tick} on each dimension's simulator thread and
 * the packet that tells nearby players where the blades lie. One call from
 * {@link MtrStationDecor#register()}; assets from {@code tools/gen_points_assets.py}.
 */
public final class Points {
    public static final PointMachineBlock MACHINE = new PointMachineBlock(
            AbstractBlock.Settings.create().strength(1.5f).sounds(BlockSoundGroup.METAL).nonOpaque());

    public static final BlockEntityType<PointMachineBlockEntity> MACHINE_BLOCK_ENTITY =
            BlockEntityType.Builder.create(PointMachineBlockEntity::new, MACHINE).build(null);

    /** C2S: the point machine screen (pos, throw seconds or -1, position to ask for or -1, priority branch or -1; each sent +1). */
    public static final Identifier UPDATE_POINTS_C2S = StationAnnouncer.id("update_points");
    /** S2C: every set of points near the player (replaces what the client had). */
    public static final Identifier POINTS_STATE_S2C = StationAnnouncer.id("points_state");

    /** C2S: the driver's route-choice key ({@code varint branch + 1}: 0 = the next way round at the next switch). */
    public static final Identifier ROUTE_CHOICE_C2S = StationAnnouncer.id("route_choice");

    /** C2S: right-click on a drawn point machine (node x y z, first exit's end x y z, as longs). */
    public static final Identifier THROW_POINTS_C2S = StationAnnouncer.id("throw_points");
    /** Brush orb screen: node, first exit end, throw seconds + 1, priority + 1, set-now position + 1. */
    public static final Identifier SWITCH_SETTINGS_C2S = StationAnnouncer.id("switch_settings");
    /** Curve speed settings for the driving HUD: enabled, lateral acceleration, min km/h, diverging km/h. */
    public static final Identifier CURVES_S2C = StationAnnouncer.id("curves_config");

    /** One set of points on the wire: node, exit ends (3 longs each), position, target, throw timing. */
    public record Wire(long[] node, int branches, long[] ends, int position, int target, int remainingMillis, int throwMillis,
                       int setThrow, int setPriority, boolean block) {
        public static List<Wire> readAll(PacketByteBuf buf) {
            int count = Math.min(4096, buf.readVarInt());
            List<Wire> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                long[] node = {buf.readVarLong(), buf.readVarLong(), buf.readVarLong()};
                int branches = Math.max(0, Math.min(PointsEngine.MAX_BRANCHES, buf.readByte()));
                long[] ends = new long[branches * 3];
                for (int k = 0; k < ends.length; k++) {
                    ends[k] = buf.readVarLong();
                }
                list.add(new Wire(node, branches, ends, buf.readByte(), buf.readByte(), buf.readVarInt(), buf.readVarInt(), -1, -1, false));
            }
            // Optional trailing section (3.4.40+): each switch's settings, in the same order.
            if (buf.readableBytes() > 0) {
                for (int i = 0; i < list.size() && buf.readableBytes() > 0; i++) {
                    Wire wire = list.get(i);
                    int setThrow = buf.readVarInt() - 1;
                    int setPriority = buf.readVarInt() - 1;
                    boolean block = buf.readBoolean();
                    list.set(i, new Wire(wire.node, wire.branches, wire.ends, wire.position, wire.target,
                            wire.remainingMillis, wire.throwMillis, setThrow, setPriority, block));
                }
            }
            return list;
        }
    }

    private static final double RANGE = 160.0;

    private record Sent(String dimension, int version, double x, double z, int tick) {
    }

    private static final Map<UUID, Sent> SENT = new HashMap<>();
    private static int ticks;

    private Points() {
    }

    public static void register() {
        Registry.register(Registries.BLOCK, StationAnnouncer.id("point_machine"), MACHINE);
        BlockItem item = new BlockItem(MACHINE, new Item.Settings());
        Registry.register(Registries.ITEM, StationAnnouncer.id("point_machine"), item);
        ModContent.OPERATIONS_ENTRIES.add(item);
        Registry.register(Registries.BLOCK_ENTITY_TYPE, StationAnnouncer.id("point_machine"), MACHINE_BLOCK_ENTITY);

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_POINTS_C2S,
                (server, player, handler, buf, responseSender) -> {
                    BlockPos pos = buf.readBlockPos();
                    int throwSeconds = buf.readVarInt() - 1;
                    int ask = buf.readVarInt() - 1;
                    int priority = buf.readVarInt() - 1;
                    server.execute(() -> {
                        ServerWorld world = player.getServerWorld();
                        if (player.squaredDistanceTo(Vec3d.ofCenter(pos)) > 64.0 * 64.0
                                || !world.canPlayerModifyAt(player, pos)
                                || !(world.getBlockEntity(pos) instanceof PointMachineBlockEntity machine)) {
                            return;
                        }
                        machine.setThrowSeconds(throwSeconds);
                        machine.setPriority(priority);
                        if (ask >= 0) {
                            machine.ask(Math.min(ask, PointsEngine.MAX_BRANCHES - 1));
                        }
                        machine.sync();
                    });
                });

        ServerPlayNetworking.registerGlobalReceiver(THROW_POINTS_C2S,
                (server, player, handler, buf, responseSender) -> {
                    long x = buf.readLong();
                    long y = buf.readLong();
                    long z = buf.readLong();
                    long ex = buf.readLong();
                    long ey = buf.readLong();
                    long ez = buf.readLong();
                    server.execute(() -> {
                        ServerWorld world = player.getServerWorld();
                        String dimension = Signals.dimensionId(world);
                        if (dimension == null || player.squaredDistanceTo(x + 0.5, y, z + 0.5) > 12.0 * 12.0
                                || !world.canPlayerModifyAt(player, new BlockPos((int) x, (int) y, (int) z))) {
                            return;
                        }
                        PointsEngine.requestAt(dimension, x, y, z, ex, ey, ez);
                    });
                });

        ServerPlayNetworking.registerGlobalReceiver(SWITCH_SETTINGS_C2S,
                (server, player, handler, buf, responseSender) -> {
                    long[] node = {buf.readLong(), buf.readLong(), buf.readLong()};
                    long[] end = {buf.readLong(), buf.readLong(), buf.readLong()};
                    int throwSeconds = Math.max(-1, buf.readVarInt() - 1);
                    int priority = Math.max(-1, buf.readVarInt() - 1);
                    int ask = buf.readVarInt() - 1;
                    server.execute(() -> {
                        ServerWorld world = player.getServerWorld();
                        String dimension = Signals.dimensionId(world);
                        BlockPos at = new BlockPos((int) node[0], (int) node[1], (int) node[2]);
                        if (dimension == null || player.squaredDistanceTo(node[0] + 0.5, node[1], node[2] + 0.5) > 64.0 * 64.0
                                || !world.canPlayerModifyAt(player, at)) {
                            return;
                        }
                        SwitchSettings.set(dimension, node, end, throwSeconds, priority);
                        if (ask >= 0) {
                            PointsEngine.requestAt(dimension, node[0], node[1], node[2], end[0], end[1], end[2],
                                    Math.min(ask, PointsEngine.MAX_BRANCHES - 1));
                        }
                    });
                });

        ServerPlayNetworking.registerGlobalReceiver(ROUTE_CHOICE_C2S,
                (server, player, handler, buf, responseSender) -> {
                    int branch = buf.readVarInt() - 1;
                    server.execute(() -> {
                        Long vehicle = com.stationannouncer.mtraddon.crew.CrewService.drivenVehicle(player);
                        if (vehicle == null) {
                            player.sendMessage(Text.literal("Route choice: you are not driving a train."), true);
                            return;
                        }
                        RouteChoice.request(vehicle, branch < 0 ? RouteChoice.NEXT : branch, false,
                                message -> server.execute(() -> player.sendMessage(Text.literal(message), true)));
                    });
                });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            if (++ticks % 5 != 0) {
                return;
            }
            if (ticks % 20 == 0) {
                SwitchSettings.tick();
            }
            for (ServerWorld world : server.getWorlds()) {
                String dimension = Signals.dimensionId(world);
                if (dimension == null) {
                    continue;
                }
                Simulator simulator = BridgeService.simulatorFor(world);
                if (simulator != null) {
                    simulator.run(() -> {
                        try {
                            PointsEngine.tick(simulator);
                        } catch (Throwable t) {
                            StationAnnouncer.LOGGER.warn("[points] tick failed", t);
                        }
                    });
                }
                int version = PointsEngine.version(dimension);
                for (ServerPlayerEntity player : world.getPlayers()) {
                    Sent sent = SENT.get(player.getUuid());
                    if (sent != null && sent.dimension.equals(dimension) && sent.version == version
                            && ticks - sent.tick < 200
                            && Math.abs(sent.x - player.getX()) < 32 && Math.abs(sent.z - player.getZ()) < 32) {
                        continue;
                    }
                    send(player, dimension, version);
                }
            }
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> SENT.remove(handler.getPlayer().getUuid()));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            var curves = com.stationannouncer.mtraddon.AddonServerConfig.get().curves;
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeBoolean(curves.enabled);
            buf.writeDouble(curves.lateralAccel);
            buf.writeVarInt(curves.minKmh);
            buf.writeVarInt(curves.divergingKmh);
            sender.sendPacket(CURVES_S2C, buf);
        });
        ServerLifecycleEvents.SERVER_STARTED.register(SwitchSettings::load);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            SwitchSettings.clear();
            PointsEngine.clear();
            RouteChoice.clear();
            SENT.clear();
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
                dispatcher.register(CommandManager.literal("routechoice")
                        .requires(source -> source.hasPermissionLevel(2))
                        .then(CommandManager.literal("where").then(CommandManager.argument("id", StringArgumentType.word())
                                .executes(context -> {
                                    var source = context.getSource();
                                    var server = source.getServer();
                                    Simulator simulator = BridgeService.simulatorFor(source.getWorld());
                                    long id = Long.parseUnsignedLong(StringArgumentType.getString(context, "id"), 16);
                                    if (simulator != null) {
                                        simulator.run(() -> RouteChoice.where(simulator, id, message -> server.execute(() ->
                                                StationAnnouncer.LOGGER.info("[route] where: {}", message))));
                                    }
                                    return 1;
                                })))
                        .then(CommandManager.literal("probe").executes(context -> {
                            var source = context.getSource();
                            var server = source.getServer();
                            Simulator simulator = BridgeService.simulatorFor(source.getWorld());
                            if (simulator == null) {
                                source.sendError(Text.literal("MTR is not running"));
                                return 0;
                            }
                            simulator.run(() -> RouteChoice.probe(simulator, message -> server.execute(() ->
                                    StationAnnouncer.LOGGER.info("[route] probe: {}", message))));
                            source.sendFeedback(() -> Text.literal("[route] probe started (result in the log)"), false);
                            return 1;
                        }))
                        .then(CommandManager.argument("vehicle", StringArgumentType.word())
                                .then(CommandManager.argument("branch", IntegerArgumentType.integer(-1, PointsEngine.MAX_BRANCHES - 1))
                                        .executes(context -> {
                                            String hex = StringArgumentType.getString(context, "vehicle");
                                            int branch = IntegerArgumentType.getInteger(context, "branch");
                                            long id;
                                            try {
                                                id = Long.parseUnsignedLong(hex, 16);
                                            } catch (NumberFormatException e) {
                                                context.getSource().sendError(Text.literal("vehicle = hex id, as /pointsinfo prints it"));
                                                return 0;
                                            }
                                            var source = context.getSource();
                                            var server = source.getServer();
                                            RouteChoice.request(id, branch, true, message -> server.execute(() -> {
                                                StationAnnouncer.LOGGER.info("[route] {}: {}", hex, message);
                                                source.sendFeedback(() -> Text.literal("[route] " + message), false);
                                            }));
                                            source.sendFeedback(() -> Text.literal("[route] asked " + hex + " for "
                                                    + (branch < 0 ? "the next way" : "way " + branch)), false);
                                            return 1;
                                        })))));
        CommandRegistrationCallback.EVENT.register((dispatcher, access, environment) ->
                dispatcher.register(CommandManager.literal("pointsinfo")
                        .requires(source -> source.hasPermissionLevel(2))
                        .executes(context -> {
                            String dimension = Signals.dimensionId(context.getSource().getWorld());
                            String line = dimension == null ? "MTR is not running" : PointsEngine.describe(dimension);
                            context.getSource().sendFeedback(() -> Text.literal("[points] " + line), false);
                            return 1;
                        })));
    }

    private static void send(ServerPlayerEntity player, String dimension, int version) {
        List<PointsEngine.View> near = new ArrayList<>();
        for (PointsEngine.View view : PointsEngine.views(dimension)) {
            if (Math.abs(view.x() - player.getX()) <= RANGE && Math.abs(view.z() - player.getZ()) <= RANGE) {
                near.add(view);
            }
        }
        Sent before = SENT.put(player.getUuid(), new Sent(dimension, version, player.getX(), player.getZ(), ticks));
        if (near.isEmpty() && before == null) {
            return;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(near.size());
        for (PointsEngine.View view : near) {
            for (long value : view.node()) {
                buf.writeVarLong(value);
            }
            buf.writeByte(view.branches());
            for (long value : view.ends()) {
                buf.writeVarLong(value);
            }
            buf.writeByte(view.position());
            buf.writeByte(view.target());
            buf.writeVarInt(view.remainingMillis());
            buf.writeVarInt(view.throwMillis());
        }
        for (PointsEngine.View view : near) {
            buf.writeVarInt(view.setThrow() + 1);
            buf.writeVarInt(view.setPriority() + 1);
            buf.writeBoolean(view.block());
        }
        ServerPlayNetworking.send(player, POINTS_STATE_S2C, buf);
    }
}
