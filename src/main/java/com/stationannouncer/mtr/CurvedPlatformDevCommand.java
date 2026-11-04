package com.stationannouncer.mtr;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.data.RailMath;
import org.mtr.core.tool.Angle;
import org.mtr.core.tool.Vector;

/**
 * DEV-ONLY (registered in the development environment only): runs the curved
 * platform builder along a synthetic MTR {@link RailMath} — the rail geometry
 * MTR itself would compute between two nodes — so the edge can be judged on
 * the headless rig without laying real track. {@code /rigcurve build <player>
 * x1 y z1 angle1 x2 z2 angle2} (angles are MTR's compass names: E, SE, S…),
 * {@code /rigcurve undo <player>}.
 */
final class CurvedPlatformDevCommand {
    private CurvedPlatformDevCommand() {
    }

    private static int auto(com.mojang.brigadier.context.CommandContext<net.minecraft.server.command.ServerCommandSource> c,
                            boolean straight) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        net.minecraft.util.math.BlockPos pos = net.minecraft.command.argument.BlockPosArgumentType.getBlockPos(c, "pos");
        net.minecraft.server.world.ServerWorld world = c.getSource().getWorld();
        CurvedEdgeAuto.Result r = CurvedEdgeAuto.continueAt(world, pos, straight);
        if (r == null) {
            c.getSource().sendFeedback(() -> Text.literal("rigcurve auto " + pos.toShortString() + " -> none"), false);
            return 0;
        }
        net.minecraft.block.BlockState state = CurvedCut.withIndex(CurvedPlatforms.CURVED_PLATFORM_EDGE.getDefaultState()
                .with(CurvedPlatformEdgeBlock.TRACK_SIDE, r.facing()), r.index());
        state = CurvedPlatformEdgeBlock.adoptConcrete(state, world, pos);
        world.setBlockState(pos, state, net.minecraft.block.Block.NOTIFY_ALL);
        c.getSource().sendFeedback(() -> Text.literal("rigcurve auto " + pos.toShortString() + " -> " + r.facing()
                + " a=" + CurvedCut.aOf(r.index()) + " b=" + CurvedCut.bOf(r.index())), false);
        return 1;
    }

    static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                CommandManager.literal("rigcurve").requires(source -> source.hasPermissionLevel(2))
                        // /rigcurve buildat x1 y z1 a1 x2 z2 a2 sideX sideZ — the creator with no player (console tests)
                        .then(CommandManager.literal("buildat")
                                .then(CommandManager.argument("x1", IntegerArgumentType.integer())
                                .then(CommandManager.argument("y", IntegerArgumentType.integer())
                                .then(CommandManager.argument("z1", IntegerArgumentType.integer())
                                .then(CommandManager.argument("a1", StringArgumentType.word())
                                .then(CommandManager.argument("x2", IntegerArgumentType.integer())
                                .then(CommandManager.argument("z2", IntegerArgumentType.integer())
                                .then(CommandManager.argument("a2", StringArgumentType.word())
                                .then(CommandManager.argument("sx", IntegerArgumentType.integer())
                                .then(CommandManager.argument("sz", IntegerArgumentType.integer()).executes(c -> {
                                    int y = IntegerArgumentType.getInteger(c, "y");
                                    RailMath railMath = new RailMath(
                                            new Position(IntegerArgumentType.getInteger(c, "x1"), y, IntegerArgumentType.getInteger(c, "z1")),
                                            Angle.valueOf(StringArgumentType.getString(c, "a1")),
                                            new Position(IntegerArgumentType.getInteger(c, "x2"), y, IntegerArgumentType.getInteger(c, "z2")),
                                            Angle.valueOf(StringArgumentType.getString(c, "a2")),
                                            Rail.Shape.QUADRATIC, 0);
                                    CurvedPlatforms.build(c.getSource().getWorld(), railMath,
                                            IntegerArgumentType.getInteger(c, "sx") + 0.5, IntegerArgumentType.getInteger(c, "sz") + 0.5,
                                            new java.util.UUID(0, 0), text -> c.getSource().sendFeedback(() -> text, false),
                                            CurvedPlatforms.MODE_EDGES, CurvedPlatforms.SIDE_AUTO);
                                    return 1;
                                })))))))))))
                        // /rigcurve dump x1 z1 x2 z2 y — every curved edge in the box as x,z,facing,a,b,surface
                        .then(CommandManager.literal("dump")
                                .then(CommandManager.argument("x1", IntegerArgumentType.integer())
                                .then(CommandManager.argument("z1", IntegerArgumentType.integer())
                                .then(CommandManager.argument("x2", IntegerArgumentType.integer())
                                .then(CommandManager.argument("z2", IntegerArgumentType.integer())
                                .then(CommandManager.argument("y", IntegerArgumentType.integer()).executes(c -> {
                                    StringBuilder sb = new StringBuilder("rigcurve dump");
                                    int y = IntegerArgumentType.getInteger(c, "y");
                                    for (int x = IntegerArgumentType.getInteger(c, "x1"); x <= IntegerArgumentType.getInteger(c, "x2"); x++) {
                                        for (int z = IntegerArgumentType.getInteger(c, "z1"); z <= IntegerArgumentType.getInteger(c, "z2"); z++) {
                                            net.minecraft.block.BlockState st = c.getSource().getWorld().getBlockState(new net.minecraft.util.math.BlockPos(x, y, z));
                                            if (st.getBlock() instanceof CurvedPlatformEdgeBlock) {
                                                sb.append(' ').append(x).append(',').append(z).append(',')
                                                        .append(st.get(CurvedPlatformEdgeBlock.TRACK_SIDE).asString().charAt(0)).append(',')
                                                        .append(CurvedCut.a(st)).append(',').append(CurvedCut.b(st)).append(',')
                                                        .append(CurvedPlatformEdgeBlock.surface(st));
                                            }
                                        }
                                    }
                                    String out = sb.toString();
                                    c.getSource().sendFeedback(() -> Text.literal(out), false);
                                    return 1;
                                })))))))
                        // /rigcurve states — block-state counts (all mods, this mod, top blocks): memory planning
                        .then(CommandManager.literal("states").executes(c -> {
                            java.util.Map<String, Integer> byNs = new java.util.TreeMap<>();
                            java.util.List<java.util.Map.Entry<String, Integer>> top = new java.util.ArrayList<>();
                            for (net.minecraft.block.Block block : net.minecraft.registry.Registries.BLOCK) {
                                net.minecraft.util.Identifier id = net.minecraft.registry.Registries.BLOCK.getId(block);
                                int n = block.getStateManager().getStates().size();
                                byNs.merge(id.getNamespace(), n, Integer::sum);
                                top.add(java.util.Map.entry(id.toString(), n));
                            }
                            top.sort((x, y) -> y.getValue() - x.getValue());
                            String out = "rigcurve states " + byNs + " top " + top.subList(0, 12);
                            c.getSource().sendFeedback(() -> Text.literal(out), false);
                            return 1;
                        })
                        // /rigcurve states all — every block of this mod, its state count and properties, to states_dump.txt
                        .then(CommandManager.literal("all").executes(c -> {
                            StringBuilder sb = new StringBuilder();
                            int total = 0;
                            for (net.minecraft.block.Block block : net.minecraft.registry.Registries.BLOCK) {
                                net.minecraft.util.Identifier id = net.minecraft.registry.Registries.BLOCK.getId(block);
                                if (!id.getNamespace().equals("station_announcer")) {
                                    continue;
                                }
                                int n = block.getStateManager().getStates().size();
                                total += n;
                                sb.append(n).append(' ').append(id.getPath());
                                for (net.minecraft.state.property.Property<?> p : block.getStateManager().getProperties()) {
                                    sb.append(' ').append(p.getName()).append('=').append(p.getValues().size()).append(':');
                                    StringBuilder names = new StringBuilder();
                                    for (Object v : p.getValues()) {
                                        @SuppressWarnings({"unchecked", "rawtypes"})
                                        String name = ((net.minecraft.state.property.Property) p).name((Comparable) v);
                                        names.append(names.isEmpty() ? "" : "|").append(name);
                                    }
                                    sb.append(names);
                                }
                                sb.append('\n');
                            }
                            sb.append(total).append(" TOTAL\n");
                            try {
                                java.nio.file.Files.writeString(java.nio.file.Path.of("states_dump.txt"), sb.toString());
                            } catch (java.io.IOException e) {
                                throw new RuntimeException(e);
                            }
                            int t = total;
                            c.getSource().sendFeedback(() -> Text.literal("rigcurve states all: " + t + " -> states_dump.txt"), false);
                            return 1;
                        })))
                        // /rigcurve auto x y z [straight] — what hand placement would put there (prints it, places it)
                        .then(CommandManager.literal("auto")
                                .then(CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                .executes(c -> auto(c, false))
                                .then(CommandManager.literal("straight").executes(c -> auto(c, true)))))
                        .then(CommandManager.literal("undo")
                                .then(CommandManager.argument("player", StringArgumentType.word()).executes(c -> {
                                    ServerPlayerEntity player = c.getSource().getServer().getPlayerManager()
                                            .getPlayer(StringArgumentType.getString(c, "player"));
                                    if (player != null) {
                                        CurvedPlatforms.undo(player.getServerWorld(), player);
                                    }
                                    return 1;
                                })))
                        .then(CommandManager.literal("build")
                                .then(CommandManager.argument("player", StringArgumentType.word())
                                .then(CommandManager.argument("x1", IntegerArgumentType.integer())
                                .then(CommandManager.argument("y", IntegerArgumentType.integer())
                                .then(CommandManager.argument("z1", IntegerArgumentType.integer())
                                .then(CommandManager.argument("a1", StringArgumentType.word())
                                .then(CommandManager.argument("x2", IntegerArgumentType.integer())
                                .then(CommandManager.argument("z2", IntegerArgumentType.integer())
                                .then(CommandManager.argument("a2", StringArgumentType.word())
                                .then(CommandManager.argument("mode", IntegerArgumentType.integer(0, 2)).executes(c -> {
                                    ServerPlayerEntity player = c.getSource().getServer().getPlayerManager()
                                            .getPlayer(StringArgumentType.getString(c, "player"));
                                    if (player == null) {
                                        return 0;
                                    }
                                    int y = IntegerArgumentType.getInteger(c, "y");
                                    RailMath railMath = new RailMath(
                                            new Position(IntegerArgumentType.getInteger(c, "x1"), y, IntegerArgumentType.getInteger(c, "z1")),
                                            Angle.valueOf(StringArgumentType.getString(c, "a1")),
                                            new Position(IntegerArgumentType.getInteger(c, "x2"), y, IntegerArgumentType.getInteger(c, "z2")),
                                            Angle.valueOf(StringArgumentType.getString(c, "a2")),
                                            Rail.Shape.QUADRATIC, 0);
                                    Vector mid = railMath.getPosition(railMath.getLength() / 2, false);
                                    c.getSource().sendFeedback(() -> Text.literal(String.format("rigcurve length=%.2f mid=%.2f,%.2f,%.2f",
                                            railMath.getLength(), mid.x, mid.y, mid.z)), false);
                                    CurvedPlatforms.build(player.getServerWorld(), railMath, player,
                                            IntegerArgumentType.getInteger(c, "mode"));
                                    return 1;
                                })))))))))))));
    }
}
