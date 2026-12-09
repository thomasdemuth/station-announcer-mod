package com.stationannouncer.client.mtr;

import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.DepartureBoardBlockEntity;
import com.stationannouncer.mtr.MtrPids;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings for the big concourse departure board: the header text and which
 * platforms it lists.
 *
 * <p>Saving writes to every cell of the merged board, not just the one that was
 * clicked — the server walks the rectangle. Nothing here needs to know how big
 * the board is.</p>
 */
@Environment(EnvType.CLIENT)
public class DepartureBoardScreen extends PickerFormScreen {
    private static final int S_TRACK = 1;

    private final DepartureBoardBlockEntity board;
    private FlatUi.TextBox header;
    private int trackRevealSeconds;

    public DepartureBoardScreen(DepartureBoardBlockEntity board) {
        super(Text.translatable("gui.station_announcer.departure_board.title"));
        this.board = board;
        this.trackRevealSeconds = board.getTrackRevealSeconds();
        List<Long> configured = new ArrayList<>();
        for (long id : board.getPlatformIds()) {
            configured.add(id);
        }
        this.picker = new PlatformPicker(board.getPos(), configured,
                DepartureBoardBlockEntity.MAX_PLATFORMS, PICKER_WIDTH);
    }

    @Override
    protected void setup() {
        header = new FlatUi.TextBox(textRenderer, DepartureBoardBlockEntity.MAX_TITLE_LENGTH, false);
        header.placeholder = Text.translatable("gui.station_announcer.departure_board.header_hint").getString();
        header.load(board.getTitle());
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        y = caption(c, Text.translatable("gui.station_announcer.departure_board.header").getString(), x, y);
        y = field(c, mx, my, header, x, y, w);
        y = trackSlider(this, c, mx, my, S_TRACK, trackRevealSeconds, x, y, w);
        y += 2;
        y = caption(c, Text.translatable("gui.station_announcer.railroad_pids.platforms").getString(), x, y);
        y = pickerRows(c, mx, my, x, y, 150);
        c.drawText(textRenderer, trim(Text.translatable("gui.station_announcer.railroad_pids.platforms_hint").getString(), w),
                x, y, FlatUi.TEXT_FAINT, false);
        return y + 11;
    }

    /**
     * The track-announcement slider, shared with the small railroad departure
     * board: in minutes on the slider, stored in seconds; 0 = always show the track.
     */
    static int trackSlider(PickerFormScreen screen, DrawContext c, int mx, int my, int key, int seconds, int x, int y, int w) {
        int minutes = seconds / 60;
        y = screen.caption(c, (minutes == 0
                ? Text.translatable("gui.station_announcer.departure_board.track_always")
                : Text.translatable("gui.station_announcer.departure_board.track_reveal", minutes)).getString(), x, y);
        screen.slider(c, mx, my, key, "", 0, minutes, 0, 30, minutes == 0 ? "—" : minutes + " min", x, y, w);
        return y + 15;
    }

    @Override
    protected void onPress(int id, int arg) {
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_TRACK) {
            trackRevealSeconds = value * 60;
        }
    }

    @Override
    protected String state() {
        return header.getText() + '\n' + trackRevealSeconds + '\n' + picked();
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(board.getPos());
        buf.writeString(header.getText(), DepartureBoardBlockEntity.MAX_TITLE_LENGTH);
        buf.writeVarInt(trackRevealSeconds);
        writePlatforms(buf, DepartureBoardBlockEntity.MAX_PLATFORMS);
        ClientPlayNetworking.send(MtrPids.UPDATE_DEPARTURE_BOARD_C2S, buf);
        return true;
    }
}
