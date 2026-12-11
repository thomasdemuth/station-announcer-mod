package com.stationannouncer.client.mtr.points;

import com.stationannouncer.mtr.Points.Wire;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.network.PacketByteBuf;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.tool.Vector;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.client.MinecraftClientData;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The switches near the player, as last told by the server, turned into
 * {@link Points} for {@link RenderPoints} (rails are looked up in MTR's own
 * client data, so a switch whose rails are not loaded yet is simply skipped).
 */
public final class PointsState {
    private static List<Wire> wires = List.of();
    private static long receivedAt;
    private static List<Points> built = List.of();
    private static long builtAt;

    private PointsState() {
    }

    public static void set(List<Wire> list) {
        wires = list;
        receivedAt = System.currentTimeMillis();
        builtAt = 0;
    }

    public static void clear() {
        wires = List.of();
        built = List.of();
    }

    static void forEach(Consumer<Points> consumer) {
        long now = System.currentTimeMillis();
        // Rails arrive and change: resolve again a few times a second.
        if (now - builtAt > 400) {
            builtAt = now;
            built = build();
        }
        built.forEach(consumer);
    }

    private static List<Points> build() {
        List<Points> list = new ArrayList<>(wires.size());
        MinecraftClientData data = MinecraftClientData.getInstance();
        for (Wire wire : wires) {
            Position node = new Position(wire.node()[0], wire.node()[1], wire.node()[2]);
            Object2ObjectOpenHashMap<Position, Rail> exits = data.positionsToRail.get(node);
            if (exits == null) {
                continue;
            }
            ObjectArrayList<Rail> rails = new ObjectArrayList<>();
            ObjectArrayList<Position> ends = new ObjectArrayList<>();
            double dx = 0;
            double dz = 0;
            for (int i = 0; i < wire.branches(); i++) {
                Position end = new Position(wire.ends()[i * 3], wire.ends()[i * 3 + 1], wire.ends()[i * 3 + 2]);
                Rail rail = exits.get(end);
                if (rail == null) {
                    break;
                }
                rails.add(rail);
                ends.add(end);
                Vector at = SignalEngine.point(rail, node, 0);
                Vector out = SignalEngine.point(rail, node, Math.min(1, rail.railMath.getLength()));
                double norm = Math.max(1.0e-6, Math.hypot(out.x - at.x, out.z - at.z));
                dx += (out.x - at.x) / norm;
                dz += (out.z - at.z) / norm;
            }
            double norm = Math.hypot(dx, dz);
            if (rails.size() != wire.branches() || rails.size() < 2 || norm < 1.0e-6) {
                continue;
            }
            Points points = new Points(node, new Points.Angle(dx / norm, dz / norm), rails, ends);
            points.current = Math.min(wire.position(), rails.size() - 1);
            points.target = Math.min(wire.target(), rails.size() - 1);
            points.throwMillis = wire.throwMillis();
            points.doneAt = receivedAt + wire.remainingMillis();
            points.setThrow = wire.setThrow();
            points.setPriority = wire.setPriority();
            points.setNormal = wire.setNormal();
            points.block = wire.block();
            list.add(points);
        }
        return list;
    }

    /** The switch at {@code node} whose first exit ends at {@code end}, as last built, or null. */
    static Points find(Position node, Position end) {
        for (Points points : built) {
            if (points.position.equals(node) && points.getExitEnd(0).equals(end)) {
                return points;
            }
        }
        return null;
    }

    /** Right-click on a drawn point machine. */
    static void sendThrow(Points points) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeLong(points.position.getX());
        buf.writeLong(points.position.getY());
        buf.writeLong(points.position.getZ());
        Position end = points.getExitEnd(0);
        buf.writeLong(end.getX());
        buf.writeLong(end.getY());
        buf.writeLong(end.getZ());
        ClientPlayNetworking.send(com.stationannouncer.mtr.Points.THROW_POINTS_C2S, buf);
    }
}
