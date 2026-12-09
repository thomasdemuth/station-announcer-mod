package com.stationannouncer.mtraddon.dispatch;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.stationannouncer.ModContent;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mtr.Wayfinding;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;

/**
 * Map+ street names drawn by hand: the Street Namer item (click points along a road,
 * then name it), its packets, and {@code /streets}. City Builder Tools roads come in
 * through {@link StreetData} without any of this; these are for roads built some other way.
 */
public final class Streets {
    /** C2S: hand, street id ("" = a new street from the wand's points), name, kind, delete. */
    public static final Identifier SAVE_C2S = StationAnnouncer.id("street_save");
    /** S2C: open the namer screen on an existing street: hand, id, name, kind, points. */
    public static final Identifier EDIT_S2C = StationAnnouncer.id("street_edit");
    /** How near (blocks, to the centreline) a right-click in the air finds a named street. */
    public static final double PICK_RANGE = 10;

    public static StreetNamerItem STREET_NAMER;

    /** Client hook: open the namer for the wand's points (a new street). */
    public static BiConsumer<Hand, Integer> NEW_SCREEN_OPENER = (hand, points) -> {
    };

    private Streets() {
    }

    public static boolean allowed(ServerPlayerEntity player) {
        return player.isCreative() || player.hasPermissionLevel(2);
    }

    public static void register() {
        STREET_NAMER = Registry.register(Registries.ITEM, StationAnnouncer.id("street_namer"), new StreetNamerItem());
        ModContent.OPERATIONS_ENTRIES.add(STREET_NAMER);

        ServerPlayNetworking.registerGlobalReceiver(SAVE_C2S, (server, player, handler, buf, sender) -> {
            Hand hand = buf.readBoolean() ? Hand.OFF_HAND : Hand.MAIN_HAND;
            String id = buf.readString(32);
            String name = buf.readString(StreetStore.MAX_NAME * 4).trim();
            String kind = StreetStore.normaliseKind(buf.readString(16));
            boolean delete = buf.readBoolean();
            server.execute(() -> save(player, hand, id, name, kind, delete));
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) -> dispatcher.register(
                CommandManager.literal("streets").requires(source -> source.hasPermissionLevel(2))
                        .executes(context -> list(context.getSource()))
                        .then(CommandManager.literal("remove")
                                .then(CommandManager.argument("id", StringArgumentType.word())
                                        .executes(context -> remove(context.getSource(), StringArgumentType.getString(context, "id")))))));
    }

    private static void save(ServerPlayerEntity player, Hand hand, String id, String name, String kind, boolean delete) {
        if (!allowed(player)) {
            player.sendMessage(Text.translatable("msg.station_announcer.streets.not_allowed"), true);
            return;
        }
        if (!id.isEmpty()) {
            StreetStore.Street old = StreetStore.get(id);
            if (old == null) {
                return;
            }
            if (delete) {
                StreetStore.remove(id);
                player.sendMessage(Text.translatable("msg.station_announcer.streets.removed", old.name()), true);
            } else if (!name.isEmpty()) {
                StreetStore.put(new StreetStore.Street(id, name, kind, old.mtrDim(), old.points()));
                player.sendMessage(Text.translatable("msg.station_announcer.streets.saved", name), true);
            }
            return;
        }
        ItemStack stack = player.getStackInHand(hand);
        if (!(stack.getItem() instanceof StreetNamerItem)) {
            return;
        }
        if (delete) {
            StreetNamerItem.clear(stack);
            return;
        }
        List<double[]> points = StreetNamerItem.points(stack);
        if (points.size() < 2) {
            player.sendMessage(Text.translatable("msg.station_announcer.streets.too_few"), true);
            return;
        }
        if (name.isEmpty()) {
            player.sendMessage(Text.translatable("msg.station_announcer.streets.bad_name"), true);
            return;
        }
        StreetStore.put(new StreetStore.Street(StreetStore.newId(), name, kind, Wayfinding.mtrDim(player.getWorld()), points));
        StreetNamerItem.clear(stack);
        player.sendMessage(Text.translatable("msg.station_announcer.streets.saved", name), true);
    }

    /** The named street whose centreline passes nearest the player (within {@link #PICK_RANGE}), or null. */
    static StreetStore.Street nearest(ServerPlayerEntity player) {
        String dim = Wayfinding.mtrDim(player.getWorld());
        double px = player.getX(), pz = player.getZ();
        StreetStore.Street best = null;
        double bestD = PICK_RANGE;
        for (StreetStore.Street street : StreetStore.streets()) {
            if (!street.mtrDim().equals(dim)) {
                continue;
            }
            List<double[]> pts = street.points();
            for (int i = 0; i + 1 < pts.size(); i++) {
                double d = segmentDistance(px, pz, pts.get(i), pts.get(i + 1));
                if (d < bestD) {
                    bestD = d;
                    best = street;
                }
            }
        }
        return best;
    }

    private static double segmentDistance(double px, double pz, double[] a, double[] b) {
        double dx = b[0] - a[0], dz = b[1] - a[1];
        double len = dx * dx + dz * dz;
        double t = len < 1e-9 ? 0 : Math.max(0, Math.min(1, ((px - a[0]) * dx + (pz - a[1]) * dz) / len));
        return Math.hypot(px - (a[0] + t * dx), pz - (a[1] + t * dz));
    }

    /** Opens the namer on an existing street for that player. */
    static void openEdit(ServerPlayerEntity player, Hand hand, StreetStore.Street street) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(hand == Hand.OFF_HAND);
        buf.writeString(street.id(), 32);
        buf.writeString(street.name(), StreetStore.MAX_NAME * 4);
        buf.writeString(street.kind(), 16);
        List<double[]> pts = street.points();
        buf.writeVarInt(pts.size());
        for (double[] p : pts) {
            buf.writeFloat((float) p[0]);
            buf.writeFloat((float) p[1]);
        }
        ServerPlayNetworking.send(player, EDIT_S2C, buf);
    }

    private static int list(ServerCommandSource source) {
        List<StreetStore.Street> all = new ArrayList<>(StreetStore.streets());
        source.sendFeedback(() -> Text.literal(all.size() + " named streets (City Builder Tools roads are not listed):"), false);
        for (StreetStore.Street street : all) {
            double[] a = street.points().get(0);
            source.sendFeedback(() -> Text.literal("  " + street.id() + "  " + street.name() + " (" + street.kind() + ", "
                    + street.points().size() + " points, from " + Math.round(a[0]) + " " + Math.round(a[1]) + ")"), false);
        }
        return all.size();
    }

    private static int remove(ServerCommandSource source, String id) {
        StreetStore.Street removed = StreetStore.remove(id);
        if (removed == null) {
            source.sendError(Text.literal("No named street " + id));
            return 0;
        }
        source.sendFeedback(() -> Text.literal("Removed " + removed.name()), true);
        return 1;
    }
}
