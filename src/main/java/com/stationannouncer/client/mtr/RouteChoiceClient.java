package com.stationannouncer.client.mtr;

import com.stationannouncer.client.StationAnnouncerKeys;
import com.stationannouncer.mtr.Points;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.network.PacketByteBuf;
import org.lwjgl.glfw.GLFW;

/**
 * The driver's route-choice key: each press sets the next facing switch ahead to its next way round
 * (normal, diverging left, diverging right). The server finds the switch and a way back onto the route
 * ({@link com.stationannouncer.mtraddon.signal.RouteChoice}) and answers on the action bar.
 */
public final class RouteChoiceClient {
    private static KeyBinding key;

    private RouteChoiceClient() {
    }

    public static void register() {
        key = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.station_announcer.route_choice", InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_R, StationAnnouncerKeys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (key.wasPressed()) {
                if (client.player == null || !ClientPlayNetworking.canSend(Points.ROUTE_CHOICE_C2S)) {
                    continue;
                }
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeVarInt(0); // the next way round
                ClientPlayNetworking.send(Points.ROUTE_CHOICE_C2S, buf);
            }
        });
    }
}
