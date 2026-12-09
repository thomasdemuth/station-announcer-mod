package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.SubwayWalls;
import com.stationannouncer.mtr.TileTabletBlock;
import com.stationannouncer.mtr.TileTabletBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

/**
 * Name-tablet settings (opened with the MTR brush): the text, and which of the
 * block's four tile rows the tablet sits on — the tablet is one tile tall, so
 * where in the block it lands is the difference between eye height and
 * knee height on a wall you have already built.
 */
@Environment(EnvType.CLIENT)
public class TileTabletScreen extends FlatFormScreen {
    private static final int S_ROW = 1;

    private final TileTabletBlockEntity tablet;
    private FlatUi.TextBox text;
    private int row;

    public TileTabletScreen(TileTabletBlockEntity tablet) {
        super(Text.translatable("gui.station_announcer.tile_tablet.title"), 236);
        this.tablet = tablet;
        this.row = tablet.getCachedState().get(TileTabletBlock.ROW);
    }

    @Override
    protected void setup() {
        text = new FlatUi.TextBox(textRenderer, TileTabletBlockEntity.MAX_TEXT_LENGTH, false);
        text.placeholder = Text.translatable("gui.station_announcer.tile_tablet.text.hint").getString();
        text.load(tablet.getText());
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        y = caption(c, Text.translatable("gui.station_announcer.tile_tablet.text").getString(), x, y);
        y = field(c, mx, my, text, x, y, w);
        // Rows are counted from the top in the blockstate; the slider counts
        // from 1 because "row 1" reads better than "row 0" on a wall.
        sliderRow(c, mx, my, S_ROW, Text.translatable("gui.station_announcer.tile_tablet.row", row + 1), 60,
                row + 1, 1, TileTabletBlock.ROWS, x, y, w);
        y += ROW;
        return note(c, Text.translatable("gui.station_announcer.tile_tablet.hint"), x, y, w, FlatUi.TEXT_FAINT);
    }

    @Override
    protected void onPress(int id, int arg) {
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_ROW) {
            row = value - 1;
        }
    }

    @Override
    protected String state() {
        return text.getText() + '\n' + row;
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(tablet.getPos());
        buf.writeString(text.getText().trim(), TileTabletBlockEntity.MAX_TEXT_LENGTH);
        buf.writeVarInt(row);
        ClientPlayNetworking.send(SubwayWalls.UPDATE_TILE_TABLET_C2S, buf);
        return true;
    }
}
