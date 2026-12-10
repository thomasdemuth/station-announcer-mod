package com.stationannouncer.block;

import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.item.NudgeToolItem;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.entity.event.v1.ServerEntityWorldChangeEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.event.player.AttackBlockCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.PersistentState;

/**
 * Server side of {@link Nudge}: the saved offsets of each world, the Nudge tool's
 * actions, and keeping clients in step. A thing of several cells (turnstile, door, fare
 * machine, HEET — {@link Cells}) moves as one: each of its cells carries the same offset.
 *
 * <p>Tool: right-click a face = push the block one pixel away from you, sneak +
 * right-click = pull it toward you, left-click = back on the grid. Creative players
 * and operators only. Breaking the block (by hand) forgets its offset; an offset
 * whose block was replaced some other way simply stops applying ({@link Nudge#value})
 * and is dropped the next time the world's offsets are saved.</p>
 */
public final class Nudges {
    /** S2C: boolean first (clear before applying), int count, then count × (long pos, long packed). */
    public static final Identifier SYNC_S2C = StationAnnouncer.id("nudge_sync");
    /** S2C: long pos, long packed (0 = back on the grid). */
    public static final Identifier SET_S2C = StationAnnouncer.id("nudge_set");
    private static final String STATE_ID = "station_announcer_nudges";
    private static final int SYNC_CHUNK = 20000;

    public static NudgeToolItem TOOL;

    private Nudges() {
    }

    private record Entry(Block block, int dx, int dy, int dz) {
    }

    /** One world's offsets on disk ({@code data/station_announcer_nudges.dat}). */
    private static final class Store extends PersistentState {
        static final Type<Store> TYPE = new Type<>(Store::new, Store::read, net.minecraft.datafixer.DataFixTypes.LEVEL);
        final Long2ObjectOpenHashMap<Entry> entries = new Long2ObjectOpenHashMap<>();

        static Store read(NbtCompound nbt) {
            Store store = new Store();
            NbtList list = nbt.getList("Nudges", NbtElement.COMPOUND_TYPE);
            for (int i = 0; i < list.size(); i++) {
                NbtCompound tag = list.getCompound(i);
                Identifier id = Identifier.tryParse(tag.getString("Block"));
                if (id == null || !Registries.BLOCK.containsId(id)) {
                    continue;
                }
                store.entries.put(tag.getLong("Pos"), new Entry(Registries.BLOCK.get(id), tag.getByte("X"), tag.getByte("Y"), tag.getByte("Z")));
            }
            return store;
        }

        @Override
        public NbtCompound writeNbt(NbtCompound nbt) {
            NbtList list = new NbtList();
            for (Long2ObjectMap.Entry<Entry> e : entries.long2ObjectEntrySet()) {
                NbtCompound tag = new NbtCompound();
                tag.putLong("Pos", e.getLongKey());
                tag.putString("Block", Registries.BLOCK.getId(e.getValue().block()).toString());
                tag.putByte("X", (byte) e.getValue().dx());
                tag.putByte("Y", (byte) e.getValue().dy());
                tag.putByte("Z", (byte) e.getValue().dz());
                list.add(tag);
            }
            nbt.put("Nudges", list);
            return nbt;
        }

        Long2LongMap publish() {
            if (entries.isEmpty()) {
                return null;
            }
            Long2LongOpenHashMap map = new Long2LongOpenHashMap(entries.size());
            for (Long2ObjectMap.Entry<Entry> e : entries.long2ObjectEntrySet()) {
                Entry entry = e.getValue();
                map.put(e.getLongKey(), Nudge.pack(entry.block(), entry.dx(), entry.dy(), entry.dz()));
            }
            return map;
        }
    }

    private static Store store(ServerWorld world) {
        return world.getPersistentStateManager().getOrCreate(Store.TYPE, STATE_ID);
    }

    public static boolean allowed(PlayerEntity player) {
        return player.isCreative() || player.hasPermissionLevel(2);
    }

    public static void register() {
        TOOL = Registry.register(Registries.ITEM, StationAnnouncer.id("nudge_tool"), new NudgeToolItem());
        ModContent.OPERATIONS_ENTRIES.add(TOOL);

        ServerWorldEvents.LOAD.register((server, world) -> {
            Long2LongMap map = store(world).publish();
            Nudge.mark(map);
            ((Nudge.Holder) world).stationAnnouncer$setNudges(map);
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> sendAll(handler.getPlayer()));
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, origin, destination) -> sendAll(player));
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> sendAll(newPlayer));

        // /nudge <pos> [<x> <y> <z>]: exact pixels (no numbers = back on the grid). For scripts and fine work.
        net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                net.minecraft.server.command.CommandManager.literal("nudge").requires(source -> source.hasPermissionLevel(2))
                        .then(net.minecraft.server.command.CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                .executes(context -> command(context.getSource(),
                                        net.minecraft.command.argument.BlockPosArgumentType.getLoadedBlockPos(context, "pos"), 0, 0, 0))
                                .then(net.minecraft.server.command.CommandManager.argument("x", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-Nudge.MAX, Nudge.MAX))
                                        .then(net.minecraft.server.command.CommandManager.argument("y", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-Nudge.MAX, Nudge.MAX))
                                                .then(net.minecraft.server.command.CommandManager.argument("z", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-Nudge.MAX, Nudge.MAX))
                                                        .executes(context -> command(context.getSource(),
                                                                net.minecraft.command.argument.BlockPosArgumentType.getLoadedBlockPos(context, "pos"),
                                                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "x"),
                                                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "y"),
                                                                com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "z")))))))));

        // A block broken by hand leaves no offset behind for the next block placed there.
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (world instanceof ServerWorld serverWorld && ((Nudge.Holder) world).stationAnnouncer$nudges() != null) {
                for (BlockPos cell : Cells.of(state, pos)) {
                    set(serverWorld, cell, null, 0, 0, 0);
                }
            }
        });

        // Left-click with the tool = back on the grid (and the block is not broken).
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (!(player.getStackInHand(hand).getItem() instanceof NudgeToolItem)) {
                return ActionResult.PASS;
            }
            if (world instanceof ServerWorld serverWorld && allowed(player)) {
                boolean moved = Nudge.value(((Nudge.Holder) world).stationAnnouncer$nudges(), pos, world.getBlockState(pos)) != 0;
                if (moved) {
                    setAll(serverWorld, pos, world.getBlockState(pos), 0, 0, 0);
                }
                player.sendMessage(Text.translatable(moved ? "msg.station_announcer.nudge.reset" : "msg.station_announcer.nudge.on_grid"), true);
            }
            return ActionResult.SUCCESS;
        });
    }

    private static int command(net.minecraft.server.command.ServerCommandSource source, BlockPos pos, int dx, int dy, int dz) {
        ServerWorld world = source.getWorld();
        BlockState state = world.getBlockState(pos);
        if (!Nudge.eligible(state.getBlock())) {
            source.sendError(Text.translatable("msg.station_announcer.nudge.not_this"));
            return 0;
        }
        setAll(world, pos, state, dx, dy, dz);
        source.sendFeedback(() -> Text.translatable(dx == 0 && dy == 0 && dz == 0 ? "msg.station_announcer.nudge.reset" : "msg.station_announcer.nudge.moved", dx, dy, dz), false);
        return 1;
    }

    /** The tool's click: moves the block at {@code pos} one pixel along {@code direction}. */
    public static void nudge(ServerWorld world, BlockPos pos, Direction direction, PlayerEntity player) {
        if (!allowed(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.not_allowed"), true);
            return;
        }
        BlockState state = world.getBlockState(pos);
        if (!Nudge.eligible(state.getBlock())) {
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.not_this"), true);
            return;
        }
        long value = Nudge.value(((Nudge.Holder) world).stationAnnouncer$nudges(), pos, state);
        int dx = clamp(Nudge.dx(value) + direction.getOffsetX());
        int dy = clamp(Nudge.dy(value) + direction.getOffsetY());
        int dz = clamp(Nudge.dz(value) + direction.getOffsetZ());
        setAll(world, pos, state, dx, dy, dz);
        player.sendMessage(Text.translatable("msg.station_announcer.nudge.moved", dx, dy, dz), true);
    }

    private static int clamp(int px) {
        return Math.max(-Nudge.MAX, Math.min(Nudge.MAX, px));
    }

    /** Moves the whole thing {@code state} at {@code pos} belongs to ({@link Cells}): every cell of it gets the same offset. */
    public static void setAll(ServerWorld world, BlockPos pos, BlockState state, int dx, int dy, int dz) {
        for (BlockPos cell : Cells.of(state, pos)) {
            if (world.getBlockState(cell).isOf(state.getBlock())) {
                set(world, cell, state.getBlock(), dx, dy, dz);
            }
        }
    }

    /** Sets (or with all zero / a null block, removes) the offset at {@code pos}, saves, and tells the world's players. */
    public static void set(ServerWorld world, BlockPos pos, Block block, int dx, int dy, int dz) {
        Store store = store(world);
        long key = pos.asLong();
        long packed = 0;
        if (block == null || (dx == 0 && dy == 0 && dz == 0)) {
            if (store.entries.remove(key) == null) {
                return;
            }
        } else {
            store.entries.put(key, new Entry(block, dx, dy, dz));
            packed = Nudge.pack(block, dx, dy, dz);
        }
        store.markDirty();
        Long2LongMap published = store.publish();
        Nudge.mark(published);
        ((Nudge.Holder) world).stationAnnouncer$setNudges(published);
        for (ServerPlayerEntity player : world.getPlayers()) {
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeLong(key);
            buf.writeLong(packed);
            ServerPlayNetworking.send(player, SET_S2C, buf);
        }
    }

    private static void sendAll(ServerPlayerEntity player) {
        if (!(player.getWorld() instanceof ServerWorld world)) {
            return;
        }
        Long2LongMap map = ((Nudge.Holder) world).stationAnnouncer$nudges();
        long[] keys = map == null ? new long[0] : map.keySet().toLongArray();
        int sent = 0;
        do {
            int count = Math.min(SYNC_CHUNK, keys.length - sent);
            PacketByteBuf buf = PacketByteBufs.create();
            buf.writeBoolean(sent == 0);
            buf.writeInt(count);
            for (int i = 0; i < count; i++) {
                buf.writeLong(keys[sent + i]);
                buf.writeLong(map.get(keys[sent + i]));
            }
            ServerPlayNetworking.send(player, SYNC_S2C, buf);
            sent += count;
        } while (sent < keys.length);
    }
}
