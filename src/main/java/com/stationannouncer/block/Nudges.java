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
    /**
     * The offset rides along in a block entity's saved data under this key (int, packed dx dy dz), and in
     * the data WorldEdit keeps for any block, so tools that copy block data carry it to the new place.
     */
    public static final String NBT_KEY = "station_announcer:nudge";
    /** Beside {@link #NBT_KEY}: the block state the offset was taken from (SNBT), to tell how the copy was turned. */
    public static final String NBT_STATE = "station_announcer:nudge_state";
    /** Marks block data made up for a block that has no block entity (Axiom only keeps data per block entity). */
    public static final String NBT_ONLY = "station_announcer:nudge_only";
    /** An offset dropped by {@link #sweep} can come back this long (ticks) when a tool's undo puts the block back. */
    private static final int GRAVE_TICKS = 12000;
    private static final int GRAVE_MAX = 20000;

    private record Grave(Block block, int dx, int dy, int dz, long until) {
    }

    private static final java.util.Map<ServerWorld, Long2ObjectOpenHashMap<Grave>> GRAVES = new java.util.WeakHashMap<>();

    /** An offset that came with a block: where, the packed dx dy dz, and the state it was taken from (may be null). */
    public record Carried(BlockPos pos, int packed, String state) {
    }

    public static String fingerprint(BlockState state) {
        return net.minecraft.nbt.NbtHelper.fromBlockState(state).toString();
    }

    /** Bit {@code w} set = turning the fingerprinted state way {@code w} ({@link Turns}) gives {@code now}. 0 = cannot tell. */
    private static int ways(String fingerprint, BlockState now) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return 0;
        }
        BlockState from;
        try {
            from = net.minecraft.nbt.NbtHelper.toBlockState(Registries.BLOCK.getReadOnlyWrapper(),
                    net.minecraft.nbt.StringNbtReader.parse(fingerprint));
        } catch (Exception e) {
            return 0;
        }
        if (from.getBlock() != now.getBlock()) {
            return 0;
        }
        int mask = 0;
        for (int way = 0; way < Turns.WAYS; way++) {
            if (Turns.apply(from, way) == now) {
                mask |= 1 << way;
            }
        }
        return mask;
    }

    /** Not turned if that fits, else the smallest turn, a flip last. */
    private static int pick(int mask) {
        return mask == 0 ? 0 : Integer.numberOfTrailingZeros(mask);
    }

    /** One block's offset, turned the way its state says the block was turned. */
    public static void carry(ServerWorld world, BlockPos pos, BlockState now, int packed, String fingerprint) {
        carry(world, pos, now.getBlock(), packed == 0 ? 0 : Turns.apply(packed, pick(ways(fingerprint, now))));
    }

    /**
     * The offsets of one edit (an Axiom paste): all of it was turned the same way, so the blocks whose
     * state shows a direction settle it for the ones that look the same from every side (a lantern).
     */
    public static void carryAll(ServerWorld world, java.util.List<Carried> list) {
        int[] masks = new int[list.size()];
        int common = 0xFF;
        for (int i = 0; i < masks.length; i++) {
            masks[i] = ways(list.get(i).state(), world.getBlockState(list.get(i).pos()));
            if (masks[i] != 0 && (common & masks[i]) != 0) {
                common &= masks[i];
            }
        }
        for (int i = 0; i < masks.length; i++) {
            Carried carried = list.get(i);
            int way = pick((masks[i] & common) != 0 ? masks[i] & common : masks[i] != 0 ? masks[i] : common == 0xFF ? 0 : common);
            carry(world, carried.pos(), world.getBlockState(carried.pos()).getBlock(), Turns.apply(carried.packed(), way));
        }
    }

    /**
     * A tool put blocks back in the 16³ section {@code section} (an undo): offsets dropped there a moment
     * ago return to blocks of the kind they belonged to.
     */
    public static void revive(ServerWorld world, long section) {
        Long2ObjectOpenHashMap<Grave> graves = GRAVES.get(world);
        if (graves == null || graves.isEmpty()) {
            return;
        }
        long now = world.getTime();
        int sx = BlockPos.unpackLongX(section), sy = BlockPos.unpackLongY(section), sz = BlockPos.unpackLongZ(section);
        java.util.List<Long> back = null;
        for (Long2ObjectMap.Entry<Grave> e : graves.long2ObjectEntrySet()) {
            long key = e.getLongKey();
            if (BlockPos.unpackLongX(key) >> 4 == sx && BlockPos.unpackLongY(key) >> 4 == sy && BlockPos.unpackLongZ(key) >> 4 == sz
                    && e.getValue().until() >= now && world.getBlockState(BlockPos.fromLong(key)).getBlock() == e.getValue().block()) {
                if (back == null) {
                    back = new java.util.ArrayList<>();
                }
                back.add(key);
            }
        }
        if (back == null) {
            return;
        }
        Long2LongMap map = ((Nudge.Holder) world).stationAnnouncer$nudges();
        for (long key : back) {
            Grave grave = graves.remove(key);
            if (map == null || map.get(key) == 0) {
                set(world, BlockPos.fromLong(key), grave.block(), grave.dx(), grave.dy(), grave.dz());
            }
        }
    }

    /** Offsets whose block is gone are dropped this often (ticks). */
    private static final int SWEEP_EVERY = 20;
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
        net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_WORLD_TICK.register(world -> {
            if (world.getTime() % SWEEP_EVERY == 0 && !Nudge.none(world)) {
                sweep(world);
            }
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> sendAll(handler.getPlayer()));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> NudgeSelection.forget(handler.getPlayer().getUuid()));
        ServerEntityWorldChangeEvents.AFTER_PLAYER_CHANGE_WORLD.register((player, origin, destination) -> sendAll(player));
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> sendAll(newPlayer));

        // /nudge <pos> [<x> <y> <z>]: exact pixels (no numbers = back on the grid). For scripts and fine work.
        net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                net.minecraft.server.command.CommandManager.literal("nudge").requires(source -> source.hasPermissionLevel(2))
                        .then(net.minecraft.server.command.CommandManager.literal("get")
                                .then(net.minecraft.server.command.CommandManager.argument("pos", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                        .executes(context -> {
                                            BlockPos pos = net.minecraft.command.argument.BlockPosArgumentType.getLoadedBlockPos(context, "pos");
                                            ServerWorld world = context.getSource().getWorld();
                                            int packed = offsetAt(world, pos, world.getBlockState(pos));
                                            int dx = (byte) (packed >> 16), dy = (byte) (packed >> 8), dz = (byte) packed;
                                            context.getSource().sendFeedback(() -> Text.translatable(packed == 0
                                                    ? "msg.station_announcer.nudge.on_grid" : "msg.station_announcer.nudge.moved", dx, dy, dz), false);
                                            return packed == 0 ? 0 : 1;
                                        })))
                        .then(net.minecraft.server.command.CommandManager.literal("select")
                                .then(net.minecraft.server.command.CommandManager.literal("clear").executes(context -> {
                                    ServerPlayerEntity player = context.getSource().getPlayerOrThrow();
                                    int count = NudgeSelection.clear(player.getServerWorld(), player);
                                    context.getSource().sendFeedback(() -> Text.translatable("msg.station_announcer.nudge.selection_cleared", count), false);
                                    return count;
                                }))
                                .then(net.minecraft.server.command.CommandManager.literal("move")
                                        .then(net.minecraft.server.command.CommandManager.argument("x", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-2 * Nudge.MAX, 2 * Nudge.MAX))
                                                .then(net.minecraft.server.command.CommandManager.argument("y", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-2 * Nudge.MAX, 2 * Nudge.MAX))
                                                        .then(net.minecraft.server.command.CommandManager.argument("z", com.mojang.brigadier.arguments.IntegerArgumentType.integer(-2 * Nudge.MAX, 2 * Nudge.MAX))
                                                                .executes(context -> {
                                                                    ServerPlayerEntity player = context.getSource().getPlayerOrThrow();
                                                                    int moved = NudgeSelection.move(player.getServerWorld(), player,
                                                                            com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "x"),
                                                                            com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "y"),
                                                                            com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "z"), false);
                                                                    context.getSource().sendFeedback(() -> Text.translatable("msg.station_announcer.nudge.selection_moved", moved), false);
                                                                    return moved;
                                                                })))))
                                .then(net.minecraft.server.command.CommandManager.literal("reset").executes(context -> {
                                    ServerPlayerEntity player = context.getSource().getPlayerOrThrow();
                                    int moved = NudgeSelection.move(player.getServerWorld(), player, 0, 0, 0, true);
                                    context.getSource().sendFeedback(() -> Text.translatable("msg.station_announcer.nudge.selection_reset", moved), false);
                                    return moved;
                                }))
                                .then(net.minecraft.server.command.CommandManager.argument("from", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                        .then(net.minecraft.server.command.CommandManager.argument("to", net.minecraft.command.argument.BlockPosArgumentType.blockPos())
                                                .executes(context -> {
                                                    ServerPlayerEntity player = context.getSource().getPlayerOrThrow();
                                                    int count = NudgeSelection.addBox(player.getServerWorld(),
                                                            net.minecraft.command.argument.BlockPosArgumentType.getLoadedBlockPos(context, "from"),
                                                            net.minecraft.command.argument.BlockPosArgumentType.getLoadedBlockPos(context, "to"), player);
                                                    if (count < 0) {
                                                        context.getSource().sendError(Text.translatable("msg.station_announcer.nudge.selection_box_big"));
                                                        return 0;
                                                    }
                                                    context.getSource().sendFeedback(() -> Text.translatable("msg.station_announcer.nudge.selection_added", count), false);
                                                    return count;
                                                }))))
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

        net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking.registerGlobalReceiver(CLICK_C2S, (server, player, handler, buf, sender) -> {
            int button = buf.readByte();
            BlockPos pos = button == CLICK_AIR ? null : buf.readBlockPos();
            Direction side = button == CLICK_AIR ? null : buf.readEnumConstant(Direction.class);
            net.minecraft.util.math.Vec3d hit = button == CLICK_AIR ? null : new net.minecraft.util.math.Vec3d(buf.readDouble(), buf.readDouble(), buf.readDouble());
            server.execute(() -> {
                ServerWorld world = player.getServerWorld();
                if (button == CLICK_AIR) {
                    useAir(world, player);
                } else if (world.isChunkLoaded(pos) && pos.getSquaredDistance(player.getPos()) <= 64 * 64) {
                    if (button == CLICK_LEFT) {
                        attack(world, player, pos);
                    } else {
                        use(world, player, pos, side, hit);
                    }
                }
            });
        });

        // Left-click with the tool = back on the grid (and the block is not broken).
        AttackBlockCallback.EVENT.register((player, world, hand, pos, direction) -> {
            if (!(player.getStackInHand(hand).getItem() instanceof NudgeToolItem)) {
                return ActionResult.PASS;
            }
            if (world instanceof ServerWorld serverWorld) {
                attack(serverWorld, player, pos);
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

    /** A Nudge Tool click made without the item in hand (picked in Axiom's tool slot): button, then for a block pos, side, hit. */
    public static final Identifier CLICK_C2S = StationAnnouncer.id("nudge_click");
    public static final int CLICK_LEFT = 0;
    public static final int CLICK_RIGHT = 1;
    public static final int CLICK_AIR = 2;

    /** Right-click on a block with the tool (or as if): the selection, a part of a Combined Block, or this block moves a pixel. */
    public static void use(ServerWorld world, PlayerEntity player, BlockPos pos, Direction side, net.minecraft.util.math.Vec3d hit) {
        Direction push = player.isSneaking() ? side : side.getOpposite();
        if (allowed(player) && NudgeSelection.has(player, world, pos)) {
            NudgeSelection.push(world, player, push);
        } else if (!com.stationannouncer.block.combo.Combos.nudge(world, pos, hit, push, player)) {
            nudge(world, pos, push, player);
        }
    }

    /** Left-click on a block with the tool (or as if): sneaking = in / out of the selection, else back on the grid. */
    public static void attack(ServerWorld world, PlayerEntity player, BlockPos pos) {
        if (!allowed(player)) {
            return;
        }
        if (player.isSneaking()) {
            NudgeSelection.toggle(world, pos, player);
        } else if (NudgeSelection.has(player, world, pos)) {
            int moved = NudgeSelection.move(world, player, 0, 0, 0, true);
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.selection_reset", moved), true);
        } else if (!com.stationannouncer.block.combo.Combos.reset(world, pos, player)) {
            boolean moved = Nudge.value(((Nudge.Holder) world).stationAnnouncer$nudges(), pos, world.getBlockState(pos)) != 0;
            if (moved) {
                setAll(world, pos, world.getBlockState(pos), 0, 0, 0);
            }
            player.sendMessage(Text.translatable(moved ? "msg.station_announcer.nudge.reset" : "msg.station_announcer.nudge.on_grid"), true);
        }
    }

    /** Sneak + right-click the air with the tool (or as if): the selection is let go. */
    public static void useAir(ServerWorld world, PlayerEntity player) {
        if (!player.isSneaking()) {
            return;
        }
        int count = NudgeSelection.clear(world, player);
        if (count > 0) {
            player.sendMessage(Text.translatable("msg.station_announcer.nudge.selection_cleared", count), true);
        }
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

    /** The packed dx dy dz (24 bits, 0 = on the grid) of {@code state} standing at {@code pos}. */
    public static int offsetAt(ServerWorld world, BlockPos pos, BlockState state) {
        return (int) (Nudge.value(((Nudge.Holder) world).stationAnnouncer$nudges(), pos, state) & 0xFFFFFFL);
    }

    /**
     * An offset that arrived WITH a block (its saved data, a WorldEdit paste): the block at {@code pos}
     * takes it, 0 = it sits on the grid. Nothing happens when that is already so.
     */
    public static void carry(ServerWorld world, BlockPos pos, Block block, int packed) {
        int dx = clamp((byte) (packed >> 16));
        int dy = clamp((byte) (packed >> 8));
        int dz = clamp((byte) packed);
        boolean none = (dx == 0 && dy == 0 && dz == 0) || !Nudge.eligible(block);
        Long2LongMap map = ((Nudge.Holder) world).stationAnnouncer$nudges();
        long now = map == null ? 0 : map.get(pos.asLong());
        if (none ? now == 0 : now == Nudge.pack(block, dx, dy, dz)) {
            return;
        }
        set(world, pos, none ? null : block, dx, dy, dz);
    }

    /**
     * Drops the offsets whose block is no longer there (deleted or moved away by Axiom, WorldEdit,
     * /fill, a piston…), so the next block of that kind put in the cell does not jump off the grid.
     * Only loaded chunks are looked at.
     */
    private static void sweep(ServerWorld world) {
        Store store = store(world);
        it.unimi.dsi.fastutil.longs.LongArrayList gone = null;
        net.minecraft.world.chunk.WorldChunk chunk = null;
        BlockPos.Mutable pos = new BlockPos.Mutable();
        for (Long2ObjectMap.Entry<Entry> e : store.entries.long2ObjectEntrySet()) {
            pos.set(e.getLongKey());
            int cx = pos.getX() >> 4;
            int cz = pos.getZ() >> 4;
            if (chunk == null || chunk.getPos().x != cx || chunk.getPos().z != cz) {
                chunk = world.getChunkManager().getWorldChunk(cx, cz);
            }
            if (chunk != null && chunk.getBlockState(pos).getBlock() != e.getValue().block()) {
                if (gone == null) {
                    gone = new it.unimi.dsi.fastutil.longs.LongArrayList();
                }
                gone.add(e.getLongKey());
            }
        }
        if (gone == null) {
            return;
        }
        Long2ObjectOpenHashMap<Grave> graves = GRAVES.computeIfAbsent(world, w -> new Long2ObjectOpenHashMap<>());
        if (graves.size() > GRAVE_MAX) {
            graves.clear();
        }
        long until = world.getTime() + GRAVE_TICKS;
        for (long key : gone) {
            Entry entry = store.entries.remove(key);
            graves.put(key, new Grave(entry.block(), entry.dx(), entry.dy(), entry.dz(), until));
        }
        store.markDirty();
        Long2LongMap published = store.publish();
        ((Nudge.Holder) world).stationAnnouncer$setNudges(published);
        for (ServerPlayerEntity player : world.getPlayers()) {
            for (long key : gone) {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeLong(key);
                buf.writeLong(0);
                ServerPlayNetworking.send(player, SET_S2C, buf);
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
        // A block entity saves its offset with its own data: that copy must be written again too.
        net.minecraft.world.chunk.WorldChunk chunk = world.getChunkManager().getWorldChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk != null) {
            chunk.setNeedsSaving(true);
        }
        if (batch != null) {
            batch.add(key);
            batch.add(packed);
            return;
        }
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

    /** Changes of one edit of many blocks ({@link NudgeSelection}): key, value pairs; published once at {@link #end}. Server thread. */
    private static it.unimi.dsi.fastutil.longs.LongArrayList batch;

    /** From here to {@link #end} every {@link #set} only records: readers see the old offsets until then. */
    static void begin() {
        batch = new it.unimi.dsi.fastutil.longs.LongArrayList();
    }

    static void end(ServerWorld world) {
        it.unimi.dsi.fastutil.longs.LongArrayList changes = batch;
        batch = null;
        if (changes == null || changes.isEmpty()) {
            return;
        }
        Long2LongMap published = store(world).publish();
        Nudge.mark(published);
        ((Nudge.Holder) world).stationAnnouncer$setNudges(published);
        for (ServerPlayerEntity player : world.getPlayers()) {
            for (int i = 0; i < changes.size(); i += 2) {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeLong(changes.getLong(i));
                buf.writeLong(changes.getLong(i + 1));
                ServerPlayNetworking.send(player, SET_S2C, buf);
            }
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
