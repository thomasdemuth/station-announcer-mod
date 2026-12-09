package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.MtrStationDecor;
import com.stationannouncer.mtr.StopMarkerBlock;
import com.stationannouncer.mtr.StopMarkerBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Plate editor for a stop marker (opened with the MTR brush): one row per
 * plate with its colour and legend, buttons to add or drop a plate, and — on
 * wall units — the flush/bracket/blade choice.
 */
@Environment(EnvType.CLIENT)
public class StopMarkerScreen extends FlatFormScreen {
    private static final int COLOR_WIDTH = 64;
    private static final int H_COLOR = 1;
    private static final int H_ADD = 2;
    private static final int H_REMOVE = 3;
    private static final int H_STYLE = 4;

    private final StopMarkerBlockEntity marker;
    private final List<StopMarkerBlockEntity.SignColor> colors = new ArrayList<>();
    private final List<FlatUi.TextBox> legends = new ArrayList<>();
    private StopMarkerBlock.Style style;

    public StopMarkerScreen(StopMarkerBlockEntity marker) {
        super(Text.translatable("gui.station_announcer.stop_marker.title"), 256);
        this.marker = marker;
        this.style = StopMarkerBlock.Style.of(marker.getCachedState());
    }

    private boolean isWall() {
        return marker.getCachedState().get(StopMarkerBlock.MOUNT) == StopMarkerBlock.Mount.WALL;
    }

    @Override
    protected void setup() {
        for (StopMarkerBlockEntity.Sign sign : marker.getSigns()) {
            addPlate(sign.color(), sign.text());
        }
    }

    private void addPlate(StopMarkerBlockEntity.SignColor color, String text) {
        FlatUi.TextBox box = new FlatUi.TextBox(textRenderer, StopMarkerBlockEntity.MAX_TEXT_LENGTH, false);
        box.placeholder = Text.translatable("gui.station_announcer.stop_marker.legend.hint").getString();
        box.load(text);
        colors.add(color);
        legends.add(box);
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        for (int i = 0; i < legends.size(); i++) {
            StopMarkerBlockEntity.SignColor color = colors.get(i);
            button(c, mx, my, Text.translatable("gui.station_announcer.stop_marker.color." + color.id).getString(),
                    x, y, COLOR_WIDTH, 16, FlatUi.ButtonStyle.FLAT, true, H_COLOR, i);
            box(c, legends.get(i), x + COLOR_WIDTH + 4, y, w - COLOR_WIDTH - 4, 16, mx, my);
            y += 19;
        }
        y += 2;
        int half = (w - 4) / 2;
        button(c, mx, my, Text.translatable("gui.station_announcer.stop_marker.add").getString(), x, y, half, 16,
                FlatUi.ButtonStyle.FLAT, legends.size() < StopMarkerBlockEntity.MAX_SIGNS, H_ADD, 0);
        button(c, mx, my, Text.translatable("gui.station_announcer.stop_marker.remove").getString(), x + half + 4, y,
                w - half - 4, 16, FlatUi.ButtonStyle.FLAT, legends.size() > 1, H_REMOVE, 0);
        y += 20;

        if (isWall()) {
            y = caption(c, Text.translatable("gui.station_announcer.stop_marker.mounting").getString(), x, y);
            StopMarkerBlock.Style[] values = StopMarkerBlock.Style.values();
            String[] labels = new String[values.length];
            for (int i = 0; i < values.length; i++) {
                labels[i] = Text.translatable("gui.station_announcer.stop_marker." + key(values[i])).getString();
            }
            int hovered = segments(c, mx, my, labels, style.ordinal(), x, y, w, H_STYLE);
            if (hovered >= 0) {
                tip(Text.translatable("gui.station_announcer.stop_marker." + key(values[hovered]) + ".tip"));
            }
            y += ROW;
        }
        return y;
    }

    private static String key(StopMarkerBlock.Style value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    @Override
    protected void onPress(int id, int arg) {
        switch (id) {
            case H_COLOR -> {
                StopMarkerBlockEntity.SignColor[] values = StopMarkerBlockEntity.SignColor.values();
                colors.set(arg, values[(colors.get(arg).ordinal() + 1) % values.length]);
            }
            case H_ADD -> {
                if (legends.size() < StopMarkerBlockEntity.MAX_SIGNS) {
                    addPlate(StopMarkerBlockEntity.SignColor.BLACK, "");
                }
            }
            case H_REMOVE -> {
                if (legends.size() > 1) {
                    FlatUi.TextBox gone = legends.remove(legends.size() - 1);
                    colors.remove(colors.size() - 1);
                    if (focused == gone) {
                        focus(null);
                    }
                }
            }
            case H_STYLE -> style = StopMarkerBlock.Style.values()[arg];
            default -> {
            }
        }
    }

    @Override
    protected String state() {
        StringBuilder out = new StringBuilder(style.name());
        for (int i = 0; i < legends.size(); i++) {
            out.append('\n').append(colors.get(i)).append(':').append(legends.get(i).getText());
        }
        return out.toString();
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(marker.getPos());
        buf.writeEnumConstant(style);
        buf.writeVarInt(legends.size());
        for (int i = 0; i < legends.size(); i++) {
            buf.writeEnumConstant(colors.get(i));
            buf.writeString(legends.get(i).getText(), StopMarkerBlockEntity.MAX_TEXT_LENGTH);
        }
        ClientPlayNetworking.send(MtrStationDecor.UPDATE_STOP_MARKER_C2S, buf);
        return true;
    }
}
