package com.stationannouncer.client.mtr;

import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.mtr.points.PointsState;
import com.stationannouncer.client.mtr.points.RenderPoints;
import com.stationannouncer.mtr.PointMachineBlockEntity;
import com.stationannouncer.mtr.Points;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.client.MinecraftClient;

import java.util.List;
import java.util.function.Consumer;

/**
 * Client side of the points: receives the state of the switches nearby and
 * hands it to {@link RenderPoints} (the turnout renderer ported from MTR pull
 * request 1526: the track's own rails slide as blades, frogs, long bearers,
 * a point machine with rods). The drawing itself is hooked into MTR's render
 * pass by {@code MainRendererPointsMixin} / {@code RenderRailsPointsMixin}.
 * One call from {@link MtrPidsClient}.
 */
@Environment(EnvType.CLIENT)
public final class PointsClient {
    private PointsClient() {
    }

    /** The server's curve speed settings, for the driving HUD (MTR-only servers: off). */
    public static volatile com.stationannouncer.mtraddon.signal.CurveSpeed.Settings CURVES =
            new com.stationannouncer.mtraddon.signal.CurveSpeed.Settings(false, 1.0, 15, 0);

    /** The server's {@code curves.realism} (0..100), -1 = unknown (older server, or curve speeds not sent). */
    public static volatile int CURVE_REALISM = -1;
    /** The server's {@code signals.clearBlocks} (0..3), -1 = unknown. */
    public static volatile int SIGNAL_ROOM = -1;

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(Points.POINTS_STATE_S2C, (client, handler, buf, responseSender) -> {
            List<Points.Wire> list = Points.Wire.readAll(buf);
            client.execute(() -> PointsState.set(list));
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            PointsState.clear();
            CURVES = new com.stationannouncer.mtraddon.signal.CurveSpeed.Settings(false, 1.0, 15, 0);
            CURVE_REALISM = -1;
            SIGNAL_ROOM = -1;
        });
        ClientPlayNetworking.registerGlobalReceiver(Points.CURVES_S2C, (client, handler, buf, responseSender) -> {
            com.stationannouncer.mtraddon.signal.CurveSpeed.Settings settings = new com.stationannouncer.mtraddon.signal.CurveSpeed.Settings(
                    buf.readBoolean(), buf.readDouble(), buf.readVarInt(), buf.readVarInt());
            int realism = buf.isReadable() ? buf.readVarInt() : -1;
            int room = buf.isReadable() ? buf.readVarInt() : -1;
            client.execute(() -> {
                CURVES = settings;
                CURVE_REALISM = realism;
                SIGNAL_ROOM = room;
            });
        });
        RouteChoiceClient.register();
        // Brush orbs open each switch's settings (the drawn point machine and its right-click are gone).
        com.stationannouncer.client.mtr.points.SwitchOrbs.register();

        Consumer<BlockEntity> previous = StationAnnouncer.GUI_OPENER;
        StationAnnouncer.GUI_OPENER = blockEntity -> {
            if (blockEntity instanceof PointMachineBlockEntity machine) {
                MinecraftClient.getInstance().setScreen(new PointMachineScreen(machine));
            } else {
                previous.accept(blockEntity);
            }
        };
    }
}
