package com.stationannouncer.client.mtr;

import com.stationannouncer.mtr.ArchBridge;
import com.stationannouncer.mtr.ItemArchBridgeCreator;
import com.stationannouncer.mtr.SweepGeometry;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.ItemStack;
import net.minecraft.util.Hand;

/** Client side of the Arch Bridge Creator: the pick packet, the ghost, the panel and dev hooks. */
@Environment(EnvType.CLIENT)
public final class ArchClient {
    private ArchClient() {
    }

    public static void register() {
        ClientPlayNetworking.registerGlobalReceiver(ArchBridge.PICK_S2C, (client, handler, buf, sender) -> {
            double min = buf.readDouble();
            double max = buf.readDouble();
            int n = buf.readVarInt();
            double[] x = new double[n], y = new double[n], z = new double[n];
            for (int i = 0; i < n; i++) {
                x[i] = buf.readDouble();
                y[i] = buf.readDouble();
                z[i] = buf.readDouble();
            }
            client.execute(() -> {
                if (n < 2) {
                    // the server built (or dropped) the pick
                    ArchPreview.clear();
                    return;
                }
                ArchPreview.setPick(new SweepGeometry.Polyline(x, y, z), min, max);
                open(client);
            });
        });
        WorldRenderEvents.AFTER_TRANSLUCENT.register(ArchGhostRenderer::render);
        WorldRenderEvents.AFTER_ENTITIES.register(ArchGhostRenderer::renderTrack);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> client.execute(ArchPreview::clear));
    }

    /** Opens the panel for whichever hand holds the tool. */
    static void open(MinecraftClient client) {
        if (client.player == null) {
            return;
        }
        for (Hand hand : Hand.values()) {
            ItemStack held = client.player.getStackInHand(hand);
            if (held.getItem() instanceof ItemArchBridgeCreator) {
                if (!(client.currentScreen instanceof ArchScreen)) {
                    client.setScreen(new ArchScreen(hand, held));
                }
                return;
            }
        }
    }

    /** Dev hooks: {@code #arch-editor}, {@code #arch-set key value}, {@code #arch-build}, {@code #arch-close}. */
    public static void devHook(MinecraftClient client, String cmd) {
        if (client.player == null) {
            return;
        }
        String[] a = cmd.split("\\s+");
        if (cmd.startsWith("#arch-editor")) {
            ItemStack held = client.player.getMainHandStack();
            if (held.getItem() instanceof ItemArchBridgeCreator) {
                client.setScreen(new ArchScreen(Hand.MAIN_HAND, held));
            }
        } else if (cmd.startsWith("#arch-set") && a.length > 2 && client.currentScreen instanceof ArchScreen screen) {
            screen.devSet(a[1], a[2]);
        } else if (cmd.startsWith("#arch-build") && client.currentScreen instanceof ArchScreen screen) {
            screen.devBuild();
        } else if (cmd.startsWith("#arch-close")) {
            client.setScreen(null);
        }
    }
}
