package com.stationannouncer.mtr;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.command.argument.BlockPosArgumentType;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import org.mtr.mod.item.ItemNodeModifierBase;

/**
 * Registration for the Arch Bridge Creator: the item (Operations tab), its
 * packets and {@code /archbridge} (op):
 * <ul>
 *   <li>{@code pick <from> <to>} — pick the rail between two nodes (like clicking them);</li>
 *   <li>{@code line <from> <to> [spacing]} — pick a straight test line, with a second track {@code spacing} to its right;</li>
 *   <li>{@code build} — build the pick with the held tool's settings;</li>
 *   <li>{@code preset "<name>"} — load a preset into the held tool;</li>
 *   <li>{@code undo}.</li>
 * </ul>
 */
public final class ArchBridge {
    /** C2S: the screen saves the held tool's settings (hand + NBT). */
    public static final Identifier UPDATE_C2S = StationAnnouncer.id("update_arch");
    /** C2S: Build pressed (hand + spec NBT). */
    public static final Identifier BUILD_C2S = StationAnnouncer.id("arch_build");
    /** C2S: action byte (cancel the pick / undo). */
    public static final Identifier ACTION_C2S = StationAnnouncer.id("arch_action");
    /** S2C: the pick — track min/max offsets, then point count + x,y,z doubles (first node first). */
    public static final Identifier PICK_S2C = StationAnnouncer.id("arch_pick");
    public static final byte ACTION_CANCEL = 0, ACTION_UNDO = 1;

    public static ItemArchBridgeCreator ARCH_BRIDGE_CREATOR;

    private ArchBridge() {
    }

    public static void register() {
        ARCH_BRIDGE_CREATOR = Registry.register(Registries.ITEM, StationAnnouncer.id("arch_bridge_creator"),
                new ItemArchBridgeCreator());
        ModContent.OPERATIONS_ENTRIES.add(ARCH_BRIDGE_CREATOR);

        ServerPlayNetworking.registerGlobalReceiver(UPDATE_C2S, (server, player, handler, buf, sender) -> {
            Hand hand = buf.readBoolean() ? Hand.OFF_HAND : Hand.MAIN_HAND;
            NbtCompound nbt = buf.readNbt();
            server.execute(() -> {
                ItemStack stack = player.getStackInHand(hand);
                if (stack.getItem() instanceof ItemArchBridgeCreator && nbt != null) {
                    ArchSpec.fromNbt(nbt).write(stack);
                }
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(BUILD_C2S, (server, player, handler, buf, sender) -> {
            Hand hand = buf.readBoolean() ? Hand.OFF_HAND : Hand.MAIN_HAND;
            NbtCompound nbt = buf.readNbt();
            server.execute(() -> {
                ArchSpec spec = ArchSpec.fromNbt(nbt);
                ItemStack stack = player.getStackInHand(hand);
                if (stack.getItem() instanceof ItemArchBridgeCreator) {
                    spec.write(stack);
                }
                ArchService.buildPending(player, spec);
            });
        });
        ServerPlayNetworking.registerGlobalReceiver(ACTION_C2S, (server, player, handler, buf, sender) -> {
            byte action = buf.readByte();
            server.execute(() -> {
                if (action == ACTION_CANCEL) {
                    ArchService.cancelPending(player.getUuid());
                } else if (action == ACTION_UNDO) {
                    ArchService.undo(player);
                }
            });
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> ArchService.cancelPending(handler.player.getUuid()));
        registerCommand();
    }

    /** Tells the client its pick is gone (built from the command, or dropped). */
    static void sendClear(ServerPlayerEntity player) {
        PacketByteBuf out = PacketByteBufs.create();
        out.writeDouble(0);
        out.writeDouble(0);
        out.writeVarInt(0);
        ServerPlayNetworking.send(player, PICK_S2C, out);
    }

    static void sendPick(ServerPlayerEntity player, ArchService.Pick pick) {
        PacketByteBuf out = PacketByteBufs.create();
        out.writeDouble(pick.trackMin());
        out.writeDouble(pick.trackMax());
        SweepGeometry.Polyline line = pick.path();
        out.writeVarInt(line.size());
        for (int i = 0; i < line.size(); i++) {
            out.writeDouble(line.x[i]);
            out.writeDouble(line.y[i]);
            out.writeDouble(line.z[i]);
        }
        ServerPlayNetworking.send(player, PICK_S2C, out);
        int tracks = pick.trackMax() - pick.trackMin() > 0.5 ? 2 : 1;
        player.sendMessage(Text.literal(String.format(java.util.Locale.ROOT, "Arch bridge: picked %.0f blocks of track%s",
                line.length(), tracks > 1 ? String.format(java.util.Locale.ROOT, " (tracks across %.1f blocks)",
                        pick.trackMax() - pick.trackMin()) : "")), true);
    }

    // -------------------------------------------------------------- command

    private interface Action {
        int run(ServerPlayerEntity player, ItemStack stack);
    }

    private static int withTool(CommandContext<ServerCommandSource> ctx, Action action) {
        ServerPlayerEntity player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendError(Text.translatable("commands.station_announcer.bridge.player_only"));
            return 0;
        }
        ItemStack stack = player.getMainHandStack();
        if (!(stack.getItem() instanceof ItemArchBridgeCreator)) {
            ctx.getSource().sendError(Text.literal("Hold the Arch Bridge Creator"));
            return 0;
        }
        return action.run(player, stack);
    }

    private static void registerCommand() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("archbridge")
                        .requires(source -> source.hasPermissionLevel(2))
                        .then(CommandManager.literal("pick")
                                .then(CommandManager.argument("from", BlockPosArgumentType.blockPos())
                                        .then(CommandManager.argument("to", BlockPosArgumentType.blockPos())
                                                .executes(ctx -> withTool(ctx, (player, stack) -> {
                                                    BlockPos from = BlockPosArgumentType.getBlockPos(ctx, "from");
                                                    BlockPos to = BlockPosArgumentType.getBlockPos(ctx, "to");
                                                    org.mtr.mapping.holder.World world = new org.mtr.mapping.holder.World(player.getServerWorld());
                                                    ItemNodeModifierBase.getRail(world, new org.mtr.mapping.holder.BlockPos(from),
                                                            new org.mtr.mapping.holder.BlockPos(to),
                                                            new org.mtr.mapping.holder.ServerPlayerEntity(player), rail -> {
                                                                if (rail == null) {
                                                                    player.sendMessage(Text.translatable("commands.station_announcer.bridge.no_rail"), true);
                                                                } else {
                                                                    ArchService.pickRail(player, rail, from, ArchSpec.read(stack));
                                                                }
                                                            });
                                                    return 1;
                                                })))))
                        .then(CommandManager.literal("line")
                                .then(CommandManager.argument("from", BlockPosArgumentType.blockPos())
                                        .then(CommandManager.argument("to", BlockPosArgumentType.blockPos())
                                                .executes(ctx -> withTool(ctx, (player, stack) -> {
                                                    ArchService.pickLine(player, BlockPosArgumentType.getBlockPos(ctx, "from"),
                                                            BlockPosArgumentType.getBlockPos(ctx, "to"), 0);
                                                    return 1;
                                                }))
                                                .then(CommandManager.argument("spacing", DoubleArgumentType.doubleArg(-16, 16))
                                                        .executes(ctx -> withTool(ctx, (player, stack) -> {
                                                            ArchService.pickLine(player, BlockPosArgumentType.getBlockPos(ctx, "from"),
                                                                    BlockPosArgumentType.getBlockPos(ctx, "to"),
                                                                    DoubleArgumentType.getDouble(ctx, "spacing"));
                                                            return 1;
                                                        }))))))
                        .then(CommandManager.literal("build").executes(ctx -> withTool(ctx, (player, stack) -> {
                            ArchService.buildPending(player, ArchSpec.read(stack));
                            return 1;
                        })))
                        .then(CommandManager.literal("preset")
                                .then(CommandManager.argument("name", StringArgumentType.greedyString())
                                        .suggests((ctx, builder) -> {
                                            for (ArchSpec.Preset p : ArchSpec.PRESETS) {
                                                builder.suggest("\"" + p.name() + "\"");
                                            }
                                            return builder.buildFuture();
                                        })
                                        .executes(ctx -> withTool(ctx, (player, stack) -> {
                                            String name = StringArgumentType.getString(ctx, "name").replace("\"", "").trim();
                                            for (ArchSpec.Preset p : ArchSpec.PRESETS) {
                                                if (p.name().equalsIgnoreCase(name)) {
                                                    ArchSpec.read(stack).withPreset(p.spec()).write(stack);
                                                    player.sendMessage(Text.translatable("commands.station_announcer.bridge.preset_loaded", p.name()), true);
                                                    return 1;
                                                }
                                            }
                                            ctx.getSource().sendError(Text.translatable("commands.station_announcer.bridge.unknown_preset", name));
                                            return 0;
                                        }))))
                        .then(CommandManager.literal("set")
                                .then(CommandManager.argument("key", StringArgumentType.word())
                                        .then(CommandManager.argument("value", StringArgumentType.word())
                                                .executes(ctx -> withTool(ctx, (player, stack) -> {
                                                    ArchSpec spec = ArchSpec.read(stack);
                                                    String key = StringArgumentType.getString(ctx, "key");
                                                    String value = StringArgumentType.getString(ctx, "value");
                                                    if (!devSet(spec, key, value)) {
                                                        ctx.getSource().sendError(Text.literal("Unknown setting " + key));
                                                        return 0;
                                                    }
                                                    spec.write(stack);
                                                    return 1;
                                                })))))
                        .then(CommandManager.literal("undo").executes(ctx -> {
                            ServerPlayerEntity player = ctx.getSource().getPlayer();
                            if (player == null) {
                                return 0;
                            }
                            ArchService.undo(player);
                            return 1;
                        }))));
    }

    /** {@code /archbridge set <key> <value>} (tests and power users). */
    public static boolean devSet(ArchSpec s, String key, String value) {
        try {
            switch (key.toLowerCase(java.util.Locale.ROOT)) {
                case "type" -> s.type = ArchSpec.Type.valueOf(value.toUpperCase(java.util.Locale.ROOT));
                case "rib" -> s.rib = ArchSpec.Rib.valueOf(value.toUpperCase(java.util.Locale.ROOT));
                case "bracing" -> s.bracing = ArchSpec.Bracing.valueOf(value.toUpperCase(java.util.Locale.ROOT));
                case "deck" -> s.deck = ArchSpec.Deck.valueOf(value.toUpperCase(java.util.Locale.ROOT));
                case "rise" -> s.rise = Integer.parseInt(value);
                case "depth" -> s.depth = Integer.parseInt(value);
                case "width" -> s.width = Integer.parseInt(value);
                case "gap" -> s.sideGap = Integer.parseInt(value);
                case "panel" -> s.panel = Integer.parseInt(value);
                case "clearance" -> s.clearance = Integer.parseInt(value);
                case "trimstart" -> s.trimStart = Integer.parseInt(value);
                case "trimend" -> s.trimEnd = Integer.parseInt(value);
                case "verticals" -> s.verticals = Boolean.parseBoolean(value);
                case "hangers" -> s.hangers = Boolean.parseBoolean(value);
                case "footings" -> s.footings = Boolean.parseBoolean(value);
                default -> {
                    return false;
                }
            }
        } catch (IllegalArgumentException e) {
            return false;
        }
        s.clamp();
        return true;
    }
}
