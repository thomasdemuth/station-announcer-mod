package com.stationannouncer.client.gui;

import com.stationannouncer.block.AmbienceBlockEntity;
import com.stationannouncer.net.AnnouncerNetworking;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.List;

/** Settings screen for the ambience block: loop selection, volume, radius. */
@Environment(EnvType.CLIENT)
public class AmbienceScreen extends FlatFormScreen {
    private static final List<String> SOUNDS = List.of(AmbienceBlockEntity.SOUND_HUM, AmbienceBlockEntity.SOUND_VENT);
    private static final int H_SOUND = 1;
    private static final int S_VOLUME = 1;
    private static final int S_RADIUS = 2;

    private final AmbienceBlockEntity ambience;
    private String sound;
    private int volume;
    private int radius;

    public AmbienceScreen(AmbienceBlockEntity ambience) {
        super(Text.translatable("gui.station_announcer.ambience.title"), 236);
        this.ambience = ambience;
        this.sound = ambience.getSound();
        this.volume = ambience.getVolume();
        this.radius = ambience.getRadius();
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        y = caption(c, Text.translatable("gui.station_announcer.ambience.sound").getString(), x, y);
        String[] labels = new String[SOUNDS.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = Text.translatable("gui.station_announcer.ambience." + SOUNDS.get(i)).getString();
        }
        segments(c, mx, my, labels, SOUNDS.indexOf(sound), x, y, w, H_SOUND);
        y += ROW + 3;
        sliderRow(c, mx, my, S_VOLUME, Text.translatable("gui.station_announcer.volume", volume), 50,
                volume, 0, 100, x, y, w);
        y += ROW;
        sliderRow(c, mx, my, S_RADIUS, Text.translatable("gui.station_announcer.radius", radius), 50,
                radius, AmbienceBlockEntity.MIN_RADIUS, AmbienceBlockEntity.MAX_RADIUS, x, y, w);
        return y + ROW;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_SOUND) {
            sound = SOUNDS.get(arg);
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_VOLUME) {
            volume = value;
        } else if (key == S_RADIUS) {
            radius = value;
        }
    }

    @Override
    protected String state() {
        return sound + '|' + volume + '|' + radius;
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(ambience.getPos());
        buf.writeString(sound, 16);
        buf.writeVarInt(volume);
        buf.writeVarInt(radius);
        ClientPlayNetworking.send(AnnouncerNetworking.UPDATE_AMBIENCE_C2S, buf);
        return true;
    }
}
