package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.MtrStationDecor;
import com.stationannouncer.mtr.StationDecorBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

/**
 * Name screen for the mosaic band and named columns: one text field. Empty
 * means "follow the MTR station this block is inside".
 */
@Environment(EnvType.CLIENT)
public class StationSignScreen extends FlatFormScreen {
    private final StationDecorBlockEntity decor;
    private FlatUi.TextBox name;

    public StationSignScreen(StationDecorBlockEntity decor) {
        super(Text.translatable("gui.station_announcer.sign.title"), 236);
        this.decor = decor;
    }

    @Override
    protected void setup() {
        name = new FlatUi.TextBox(textRenderer, StationDecorBlockEntity.MAX_NAME_LENGTH, false);
        name.placeholder = Text.translatable("gui.station_announcer.sign.name.hint").getString();
        name.load(decor.getCustomName());
        focus(name);
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        y = caption(c, Text.translatable("gui.station_announcer.sign.name").getString(), x, y);
        return field(c, mx, my, name, x, y, w);
    }

    @Override
    protected void onPress(int id, int arg) {
    }

    @Override
    protected String state() {
        return name.getText();
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(decor.getPos());
        buf.writeString(name.getText().trim(), StationDecorBlockEntity.MAX_NAME_LENGTH);
        // Shared channel: echo the holding-light settings back unchanged.
        buf.writeInt(decor.getLightOnSeconds());
        buf.writeInt(decor.getLightOffSeconds());
        buf.writeByte(decor.getHoldIndicator().ordinal());
        ClientPlayNetworking.send(MtrStationDecor.UPDATE_DECOR_C2S, buf);
        return true;
    }
}
