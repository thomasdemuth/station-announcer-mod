package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.Points;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;

/**
 * The server-wide train rules in one place (dashboard rail, "Train rules"): the three presets and the curve / switch
 * speed realism. Operators (or the singleplayer owner) only; the server answers others with a line of text.
 */
@Environment(EnvType.CLIENT)
public class TrainRulesScreen extends FlatPaScreen {
    private static final int W = 300;
    private static final int H_PRESET = 1;
    private static final int H_SAVE = 2;
    private static final int H_CLOSE = 3;
    private static final int S_REALISM = 1;
    private static final int S_ROOM = 2;
    private static final String ROOM_HELP = "Empty signal blocks a train leaves behind the one ahead. With 1, the "
            + "signal behind a train and the one before it are both red, the next one back is yellow.";
    private static final String[] PRESETS = {"Off", "Minecraft", "Realistic"};
    private static final String[] PRESET_HELP = {
            "Off: trains run by MTR's own rules. Signals still show their colours.",
            "Minecraft: curve speeds at Minecraft's scale, 2 s switches, red signals and timers hold trains.",
            "Realistic: real-world curve speeds (slow in tight curves), 5 s switches, reds and timers hold trains."};
    private static final String REALISM_HELP = "How much curves and switches slow trains. 100% is real-world physics, "
            + "50% fits Minecraft's scale, lower is faster still. Hold the brush to see each limit on the track.";

    private final Screen parent;
    private int realism = PointsClient.CURVE_REALISM < 0 ? -1 : Math.round(PointsClient.CURVE_REALISM / 5.0f);
    private int savedRealism = realism;
    private int applied = -1;
    private int room = PointsClient.SIGNAL_ROOM;
    private int savedRoom = room;

    public TrainRulesScreen(Screen parent) {
        super(Text.literal("Train rules"));
        this.parent = parent;
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int w = W - 16;
        String presetHelp = applied >= 0 ? "Applied. " + PRESET_HELP[applied]
                : "One click sets everything for the whole server: curve speeds, red signals, timers and switches.";
        int h = 7 + 14 + 20 + lines(presetHelp, w) * 10 + 8
                + (realism < 0 ? lines("This server has not sent its settings.", w) * 10 : 18 + lines(REALISM_HELP, w) * 10) + 8 + 22
                + (room < 0 ? 0 : 8 + 18 + lines(ROOM_HELP, w) * 10);
        int x0 = (width - W) / 2;
        int y0 = Math.max(4, (height - h) / 2);
        FlatUi.rect(c, x0, y0, W, h, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, h, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        y += 14;

        c.drawText(textRenderer, "Preset", x, y + 4, FlatUi.TEXT_DIM, false);
        int bx = x + 62;
        for (int i = 0; i < PRESETS.length; i++) {
            int bw = textRenderer.getWidth(PRESETS[i]) + 14;
            button(c, mx, my, PRESETS[i], bx, y, bw, 16, applied == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                    true, H_PRESET, i);
            bx += bw + 3;
        }
        y += 20;
        y = wrap(c, presetHelp, x, y, w, FlatUi.TEXT_FAINT) + 8;

        if (realism < 0) {
            wrap(c, "This server has not sent its settings.", x, y, w, FlatUi.TEXT_FAINT);
        } else {
            slider(c, mx, my, S_REALISM, "Speed realism", 74, realism, 0, 20,
                    realism == 20 ? "100% · real physics" : realism == 10 ? "50% · Minecraft scale"
                            : realism == 0 ? "0% · arcade" : realism * 5 + "%", x, y, w);
            y += 18;
            y = wrap(c, REALISM_HELP, x, y, w, FlatUi.TEXT_FAINT);
        }
        if (room >= 0) {
            y += 8;
            slider(c, mx, my, S_ROOM, "Room behind", 74, room, 0, 3,
                    room == 0 ? "None: up to the train's signal" : room == 1 ? "1 empty block" : room + " empty blocks", x, y, w);
            y += 18;
            wrap(c, ROOM_HELP, x, y, w, FlatUi.TEXT_FAINT);
        }

        int by = y0 + h - 22;
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY,
                realism != savedRealism || room != savedRoom, H_SAVE, 0);
        button(c, mx, my, "Close", x0 + W - 8 - 48 - 4 - 48, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CLOSE, 0);
    }

    private int lines(String text, int w) {
        return Math.max(1, textRenderer.wrapLines(Text.literal(text), w).size());
    }

    private int wrap(DrawContext c, String text, int x, int y, int w, int color) {
        for (OrderedText line : textRenderer.wrapLines(Text.literal(text), w)) {
            c.drawText(textRenderer, line, x, y, color, false);
            y += 10;
        }
        return y;
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_PRESET -> {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeVarInt(arg);
                ClientPlayNetworking.send(Points.RAIL_PRESET_C2S, buf);
                applied = arg;
                if (arg > 0 && realism >= 0) {
                    realism = arg == 2 ? 20 : 10;
                    savedRealism = realism;
                }
            }
            case H_SAVE -> {
                if (realism >= 0 && realism != savedRealism) {
                    PacketByteBuf buf = PacketByteBufs.create();
                    buf.writeVarInt(realism * 5);
                    ClientPlayNetworking.send(Points.CURVES_REALISM_C2S, buf);
                    savedRealism = realism;
                }
                if (room >= 0 && room != savedRoom) {
                    PacketByteBuf buf = PacketByteBufs.create();
                    buf.writeVarInt(room);
                    ClientPlayNetworking.send(Points.SIGNAL_ROOM_C2S, buf);
                    savedRoom = room;
                }
            }
            case H_CLOSE -> close();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_REALISM) {
            realism = value;
        } else if (key == S_ROOM) {
            room = value;
        }
    }
}
