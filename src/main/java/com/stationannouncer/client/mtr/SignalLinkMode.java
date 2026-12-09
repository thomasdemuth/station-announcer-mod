package com.stationannouncer.client.mtr;

import com.stationannouncer.mtr.SignalBlock;
import com.stationannouncer.mtr.Signals;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;

/**
 * Picking a signal's manual links in the world. A "Pick" button on the signal
 * screen arms one link; the next MTR-brush click sets it and the screen opens
 * again:
 * <ul>
 *   <li>track: a rail node, looking along the rail (the rail MTR highlights) —
 *       the signal governs that rail;</li>
 *   <li>block end: another signal — the block runs to it, passing any between;</li>
 *   <li>switch: the node where the switch is — the route head reads it.</li>
 * </ul>
 * Sneak-click, or 60 s without a click, cancels. The click is swallowed
 * client-side (FAIL: no packet, so MTR's brush action on the node never runs).
 */
@Environment(EnvType.CLIENT)
public final class SignalLinkMode {
    private static final long TIMEOUT_MILLIS = 60_000;

    private static BlockPos signal;
    private static int kind = -1;
    private static long armedAt;

    private SignalLinkMode() {
    }

    public static void arm(BlockPos signalPos, int linkKind) {
        signal = signalPos.toImmutable();
        kind = linkKind;
        armedAt = System.currentTimeMillis();
        String what = switch (linkKind) {
            case Signals.LINK_TRACK -> "a rail node, looking along the rail the signal should govern";
            case Signals.LINK_END -> "the signal where this signal's block should end";
            default -> "the rail node where the switch is";
        };
        say("Brush-click " + what + " (sneak-click cancels)");
    }

    public static void register() {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!world.isClient || kind < 0 || hand != Hand.MAIN_HAND) {
                return ActionResult.PASS;
            }
            if (System.currentTimeMillis() - armedAt > TIMEOUT_MILLIS) {
                kind = -1;
                return ActionResult.PASS;
            }
            if (!player.getMainHandStack().isOf(org.mtr.mod.Items.BRUSH.get().data)) {
                return ActionResult.PASS;
            }
            if (player.isSneaking()) {
                kind = -1;
                say("Signal link cancelled");
                return ActionResult.FAIL;
            }
            BlockPos clicked = hit.getBlockPos();
            BlockState state = world.getBlockState(clicked);
            boolean node = state.getBlock() instanceof org.mtr.mod.block.BlockNode;
            switch (kind) {
                case Signals.LINK_TRACK -> {
                    Rail rail = node ? facingRail(clicked) : null;
                    if (rail == null) {
                        say("Click a rail node while looking along one of its rails");
                        return ActionResult.FAIL;
                    }
                    Position[] ends = com.stationannouncer.mtr.track.TrackRails.canonicalNodes(rail);
                    send(Signals.LINK_TRACK, pack(ends[0]), pack(ends[1]));
                    done("Track linked: " + ends[0].getX() + "," + ends[0].getY() + "," + ends[0].getZ()
                            + " – " + ends[1].getX() + "," + ends[1].getY() + "," + ends[1].getZ());
                }
                case Signals.LINK_END -> {
                    if (!(state.getBlock() instanceof SignalBlock) || clicked.equals(signal)) {
                        say("Click another signal");
                        return ActionResult.FAIL;
                    }
                    send(Signals.LINK_END, clicked.asLong(), SignalEngine.NO_LINK);
                    done("Block now ends at the signal at " + clicked.toShortString());
                }
                default -> {
                    if (!node) {
                        say("Click the rail node where the switch is");
                        return ActionResult.FAIL;
                    }
                    send(Signals.LINK_SWITCH, clicked.asLong(), SignalEngine.NO_LINK);
                    done("Route head now reads the switch at " + clicked.toShortString());
                }
            }
            return ActionResult.FAIL;
        });
    }

    /** The rail through {@code node} that MTR says the player is looking along, or null. */
    private static Rail facingRail(BlockPos node) {
        try {
            var facing = org.mtr.mod.client.MinecraftClientData.getInstance().getFacingRailAndBlockPos(false);
            if (facing == null || facing.left() == null) {
                return null;
            }
            Rail rail = facing.left();
            for (Position end : com.stationannouncer.mtr.track.TrackRails.canonicalNodes(rail)) {
                if (end.getX() == node.getX() && end.getY() == node.getY() && end.getZ() == node.getZ()) {
                    return rail;
                }
            }
            return null;
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    private static long pack(Position position) {
        return BlockPos.asLong((int) position.getX(), (int) position.getY(), (int) position.getZ());
    }

    /** Sends a link for the signal being linked (also used by the screen's Clear button). */
    static void send(BlockPos signalPos, int linkKind, long a, long b) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(signalPos);
        buf.writeVarInt(linkKind);
        buf.writeLong(a);
        buf.writeLong(b);
        ClientPlayNetworking.send(Signals.LINK_SIGNAL_C2S, buf);
    }

    private static void send(int linkKind, long a, long b) {
        send(signal, linkKind, a, b);
    }

    private static void done(String message) {
        BlockPos pos = signal;
        kind = -1;
        say(message);
        MinecraftClient client = MinecraftClient.getInstance();
        // Reopen the screen once the update packet has had a moment to land.
        client.execute(() -> {
            if (client.world != null && client.world.getBlockEntity(pos) instanceof com.stationannouncer.mtr.SignalBlockEntity entity) {
                client.setScreen(new SignalScreen(entity));
            }
        });
    }

    private static void say(String message) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null) {
            client.player.sendMessage(Text.literal(message), true);
        }
    }
}
