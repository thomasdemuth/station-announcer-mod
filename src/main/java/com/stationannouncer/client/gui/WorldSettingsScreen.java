package com.stationannouncer.client.gui;

import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtraddon.WorldSettings;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import org.jetbrains.annotations.Nullable;
import java.util.List;

/**
 * The server's feature switches ({@link WorldSettings#OPTIONS}) as one page of on/off rows, grouped by section.
 * Opened from the hub screen (World → World settings). The values are asked for on open; until they arrive, or on a
 * server without this mod's packet, the page says so. Operators (or the singleplayer owner) may change them; everyone
 * else sees them read-only. Nothing is sent until Done.
 */
@Environment(EnvType.CLIENT)
public class WorldSettingsScreen extends FlatFormScreen {
    private static final int H_TOGGLE = 1;

    /** Last state the server sent (null = none yet), and a counter so an open screen notices a new one. */
    private static volatile boolean[] serverValues;
    private static volatile boolean canEdit;
    private static volatile int generation;

    @Nullable
    private final Screen parent;
    private boolean[] values;
    private int seen = -1;

    public WorldSettingsScreen(@Nullable Screen parent) {
        super(Text.literal("World settings"), 380);
        this.parent = parent;
    }

    public static void registerClient() {
        ClientPlayNetworking.registerGlobalReceiver(WorldSettings.STATE_S2C, (client, handler, buf, responseSender) -> {
            boolean may = buf.readBoolean();
            int count = Math.min(256, buf.readVarInt());
            boolean[] read = new boolean[count];
            for (int i = 0; i < count; i++) {
                read[i] = buf.readBoolean();
            }
            client.execute(() -> {
                canEdit = may;
                serverValues = read;
                generation++;
            });
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            serverValues = null;
            generation++;
        });
    }

    @Override
    protected void setup() {
        serverValues = null; // never show a previous world's or a stale answer
        if (offered()) {
            ClientPlayNetworking.send(WorldSettings.REQUEST_C2S, PacketByteBufs.empty());
        }
    }

    /** False on the title screen (Mod Menu) and on a server without this packet. */
    private boolean offered() {
        return client != null && client.getNetworkHandler() != null && ClientPlayNetworking.canSend(WorldSettings.REQUEST_C2S);
    }

    @Override
    protected String subtitle() {
        return "for everyone on this server";
    }

    /** Adopts a newly arrived server state as both the shown and the saved values. */
    private void adopt() {
        if (seen != generation) {
            seen = generation;
            boolean[] server = serverValues;
            values = server == null ? null : server.clone();
            markSaved();
        }
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        adopt();
        if (values == null) {
            return note(c, Text.literal(client == null || client.getNetworkHandler() == null
                    ? "Join a world first: these belong to the world you are in."
                    : offered() ? "Asking the server…"
                    : "This server does not offer its settings here (it runs an older version of the mod)."),
                    x, y + 2, w, FlatUi.TEXT_DIM);
        }
        if (!canEdit) {
            y = note(c, Text.literal("Only operators can change these. You can look."), x, y + 1, w, FlatUi.TEXT_DIM) + 3;
        }
        List<WorldSettings.Option> options = WorldSettings.OPTIONS;
        int col = (w - 10) / 2;
        String section = "";
        int column = 0;
        boolean anyRestart = false;
        for (int i = 0; i < options.size() && i < values.length; i++) {
            WorldSettings.Option option = options.get(i);
            if (!option.section().equals(section)) {
                if (column == 1) {
                    y += ROW;
                }
                column = 0;
                section = option.section();
                y += section.isEmpty() ? 0 : 3;
                FlatUi.heading(c, textRenderer, section, x, y + 1);
                y += 11;
            }
            anyRestart |= option.restart();
            int cx = column == 0 ? x : x + col + 10;
            if (toggle(c, mx, my, option.label() + (option.restart() ? " *" : ""), values[i], cx, y, col, H_TOGGLE, i)) {
                tip(option.tip() + (option.restart() ? " Takes effect after a server restart." : ""));
            }
            if (column == 1) {
                y += ROW;
            }
            column ^= 1;
        }
        if (column == 1) {
            y += ROW;
        }
        if (anyRestart) {
            y = note(c, Text.literal("* takes effect after a server restart. Speeds and presets: Train rules."),
                    x, y + 4, w, FlatUi.TEXT_FAINT);
        }
        return y;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_TOGGLE && values != null && arg >= 0 && arg < values.length) {
            if (canEdit) {
                values[arg] = !values[arg];
            } else {
                toast("Operators only", true);
            }
        }
    }

    @Override
    protected String state() {
        if (values == null) {
            return "";
        }
        StringBuilder text = new StringBuilder(values.length);
        for (boolean value : values) {
            text.append(value ? '1' : '0');
        }
        return text.toString();
    }

    @Override
    protected boolean save() {
        boolean[] server = serverValues;
        if (values == null || server == null || !canEdit) {
            return true;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        int count = 0;
        for (int i = 0; i < values.length && i < server.length; i++) {
            if (values[i] != server[i]) {
                count++;
            }
        }
        if (count == 0) {
            return true;
        }
        buf.writeVarInt(count);
        for (int i = 0; i < values.length && i < server.length; i++) {
            if (values[i] != server[i]) {
                buf.writeVarInt(i);
                buf.writeBoolean(values[i]);
            }
        }
        ClientPlayNetworking.send(WorldSettings.SET_C2S, buf);
        return true;
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
