package com.stationannouncer.client.mtr;

import com.stationannouncer.block.ZebraBoardBlockEntity;
import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.ZebraLabels;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.Locale;

/**
 * Zebra board label editor (opened with the MTR brush): the label text and
 * where on the block the plate sits. Empty text removes the label.
 */
@Environment(EnvType.CLIENT)
public class ZebraBoardScreen extends FlatFormScreen {
    private static final int H_ALIGN = 1;

    private final ZebraBoardBlockEntity board;
    private FlatUi.TextBox text;
    private ZebraBoardBlockEntity.Align align;

    public ZebraBoardScreen(ZebraBoardBlockEntity board) {
        super(Text.translatable("gui.station_announcer.zebra_label.title"), 236);
        this.board = board;
        this.align = board.getAlign();
    }

    @Override
    protected void setup() {
        text = new FlatUi.TextBox(textRenderer, ZebraBoardBlockEntity.MAX_TEXT_LENGTH, false);
        text.placeholder = Text.translatable("gui.station_announcer.zebra_label.text.hint").getString();
        text.load(board.getText());
        focus(text);
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        y = caption(c, Text.translatable("gui.station_announcer.zebra_label.text").getString(), x, y);
        y = field(c, mx, my, text, x, y, w);
        ZebraBoardBlockEntity.Align[] values = ZebraBoardBlockEntity.Align.values();
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = Text.translatable("gui.station_announcer.zebra_label.align."
                    + values[i].name().toLowerCase(Locale.ROOT)).getString();
        }
        segments(c, mx, my, labels, align.ordinal(), x, y, w, H_ALIGN);
        y += ROW + 2;
        return note(c, Text.translatable("gui.station_announcer.zebra_label.hint"), x, y, w, FlatUi.TEXT_FAINT);
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_ALIGN) {
            align = ZebraBoardBlockEntity.Align.byOrdinal(arg);
        }
    }

    @Override
    protected String state() {
        return text.getText() + '\n' + align;
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(board.getPos());
        buf.writeString(text.getText().trim(), ZebraBoardBlockEntity.MAX_TEXT_LENGTH);
        buf.writeByte(align.ordinal());
        ClientPlayNetworking.send(ZebraLabels.UPDATE_ZEBRA_LABEL_C2S, buf);
        return true;
    }
}
