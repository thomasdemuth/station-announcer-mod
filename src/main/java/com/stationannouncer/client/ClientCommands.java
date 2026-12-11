package com.stationannouncer.client;

import com.stationannouncer.client.gui.HubScreen;
import com.stationannouncer.client.mtraddon.ClientDispatchInfo;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.ClickEvent;
import net.minecraft.text.HoverEvent;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;

/**
 * Client-only commands, so the settings screen and the web map are reachable
 * without Mod Menu, a keybind or the MTR dashboard:
 * {@code /sa} (or {@code /stationannouncer}) opens the menu (hub screen), {@code /mapplus} prints a
 * clickable link to this server's Map+ (system map + journey planner).
 */
@Environment(EnvType.CLIENT)
public final class ClientCommands {
    private ClientCommands() {
    }

    public static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            for (String name : new String[]{"stationannouncer", "sa"}) {
                dispatcher.register(ClientCommandManager.literal(name).executes(context -> {
                    MinecraftClient client = MinecraftClient.getInstance();
                    // after the chat screen has closed, or it would replace ours
                    client.send(() -> client.setScreen(new HubScreen(null)));
                    return 1;
                }));
            }
            dispatcher.register(ClientCommandManager.literal("mapplus").executes(context -> {
                if (!ClientDispatchInfo.isAvailable()) {
                    context.getSource().sendFeedback(Text.translatable("msg.station_announcer.mapplus.unavailable")
                            .formatted(Formatting.GRAY));
                    return 0;
                }
                String url = ClientDispatchInfo.url() + "map.html?player="
                        + MinecraftClient.getInstance().getSession().getUsername();
                Text link = Text.literal(url).setStyle(Style.EMPTY.withColor(Formatting.AQUA).withUnderline(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT,
                                Text.translatable("msg.station_announcer.mapplus.hover"))));
                context.getSource().sendFeedback(Text.translatable("msg.station_announcer.mapplus.link", link));
                return 1;
            }));
        });
    }
}
