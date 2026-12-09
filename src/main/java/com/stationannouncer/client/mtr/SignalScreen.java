package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.EscGuard;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.SignalBlock;
import com.stationannouncer.mtr.SignalBlockEntity;
import com.stationannouncer.mtr.Signals;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.BlockState;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

/**
 * Signal settings (MTR brush): timer kind, posted speed, timed length,
 * whether the lamps stand in a column or lie in a row, and the manual links
 * (track, block end, switch: each Auto until picked in the world with
 * {@link SignalLinkMode}). The panel sits low so the signal stays in view.
 */
@Environment(EnvType.CLIENT)
public class SignalScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 300;

    private static final int H_MODE = 1;
    private static final int H_LAYOUT = 2;
    private static final int H_SAVE = 3;
    private static final int H_CANCEL = 4;
    private static final int H_PICK = 5;
    private static final int H_AUTO = 6;
    private static final int S_SPEED = 1;
    private static final int S_SECTION = 2;

    private static final String[] MODES = {"No timer", "Grade timer (GT)", "Station timer (ST)"};

    private final SignalBlockEntity signal;
    private int mode;
    private int speed;
    private int section;
    private boolean horizontal;
    private final int savedMode;
    private final int savedSpeed;
    private final int savedSection;
    private final boolean savedHorizontal;

    public SignalScreen(SignalBlockEntity signal) {
        super(Text.literal(name(signal)));
        this.signal = signal;
        this.mode = signal.getMode();
        this.speed = signal.getSpeedKmh();
        this.section = signal.getSectionMeters();
        BlockState state = signal.getCachedState();
        this.horizontal = state.getBlock() instanceof SignalBlock && state.get(SignalBlock.HORIZONTAL);
        this.savedMode = mode;
        this.savedSpeed = speed;
        this.savedSection = section;
        this.savedHorizontal = horizontal;
    }

    private static String name(SignalBlockEntity signal) {
        if (signal.getCachedState().getBlock() instanceof SignalBlock block) {
            return switch (block.kind) {
                case SignalEngine.KIND_HOME -> "Home signal";
                case SignalEngine.KIND_DWARF -> "Dwarf signal";
                default -> "Automatic signal";
            };
        }
        return "Signal";
    }

    @Override
    public boolean hasUnsavedChanges() {
        return mode != savedMode || speed != savedSpeed || section != savedSection || horizontal != savedHorizontal;
    }

    @Override
    public void saveAndClose() {
        save();
    }

    @Override
    public void discardAndClose() {
        close();
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int w = W - 16;
        int result = signal.getResult();
        boolean bound = SignalEngine.bound(result);
        String status = !bound ? "No track found: put it within 5 blocks of a rail, lamps facing the train"
                : "On its track · showing " + aspectName(SignalEngine.top(result))
                + (SignalEngine.lunar(result) ? " + timer lamp" : "");
        boolean home = signal.getCachedState().getBlock() instanceof SignalBlock block && block.kind == SignalEngine.KIND_HOME;
        String note = null;
        String help;
        if (mode != SignalEngine.MODE_NONE) {
            int shown = SignalEngine.speedKmh(result);
            if (speed > 0 && section > 0) {
                note = String.format("Red for %.0f s after a train enters the last %d m", Math.max(0, section * 3.6 / speed - 2), section);
            } else if (shown > 0 && mode == savedMode) {
                note = "Now timing trains at " + shown + " km/h";
            } else {
                note = "Clears in the last seconds for a train at the posted speed";
            }
            help = mode == SignalEngine.MODE_ST
                    ? "Station timer: clears to yellow and lets the train close in when the station is occupied"
                    : "Automatic trains slow to the posted speed; too-fast manual drivers are tripped";
        } else {
            help = "Shows the track ahead: red = a train in the block, yellow = the next signal is red. "
                    + "Automatic trains stop at red.";
        }

        // The panel is as tall as what it shows this time, and sits low so the signal stays in view.
        int links = home ? 3 : 2;
        int h = 7 + 12 + lines(status, w - 10) * 10 + 4 + 21
                + (mode != SignalEngine.MODE_NONE ? 15 + 16 + lines(note, w) * 10 : 0)
                + lines(help, w) * 10 + 8 + links * 15 + 4 + 22;
        int x0 = (width - W) / 2;
        int y0 = Math.max(4, height - h - 10);
        FlatUi.rect(c, x0, y0, W, h, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, h, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        c.drawText(textRenderer, signal.getPos().toShortString(), x + textWidth(title.getString()) + 6, y, FlatUi.TEXT_FAINT, false);
        y += 12;

        FlatUi.rect(c, x, y + 1, 6, 6, bound ? FlatUi.OK : 0xFFE0B341);
        y = wrap(c, status, x + 10, y, w - 10, bound ? FlatUi.TEXT_DIM : 0xFFE0B341) + 4;

        int bx = x;
        for (int i = 0; i < MODES.length; i++) {
            int bw = textWidth(MODES[i]) + 12;
            button(c, mx, my, MODES[i], bx, y, bw, 16, mode == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                    true, H_MODE, i);
            bx += bw + 4;
        }
        y += 21;

        if (mode != SignalEngine.MODE_NONE) {
            slider(c, mx, my, S_SPEED, "Posted speed", 74, speed / 5, 0, SignalEngine.MAX_SPEED_KMH / 5,
                    speed == 0 ? "Auto (rail speed)" : speed + " km/h", x, y, w);
            y += 15;
            slider(c, mx, my, S_SECTION, "Timed length", 74, section / 5, 0, SignalEngine.MAX_SECTION / 5,
                    section == 0 ? "Auto (stopping distance)" : section + " m", x, y, w);
            y += 16;
            y = wrap(c, note, x, y, w, FlatUi.TEXT_DIM);
            y = wrap(c, help, x, y, w, FlatUi.TEXT_FAINT);
        } else {
            y = wrap(c, help, x, y, w, FlatUi.TEXT_DIM);
        }

        // ---- manual links (read live: the block entity update after a pick lands while this is open) ----
        y += 8;
        FlatUi.rect(c, x, y - 4, w, 1, FlatUi.BORDER_STRONG);
        linkRow(c, mx, my, x, y, w, Signals.LINK_TRACK, "Track",
                signal.getTrackA() == SignalEngine.NO_LINK ? null
                        : at(signal.getTrackA()) + " – " + at(signal.getTrackB()), "Auto: nearest rail");
        y += 15;
        linkRow(c, mx, my, x, y, w, Signals.LINK_END, "Block ends",
                signal.getEndSignal() == SignalEngine.NO_LINK ? null : "signal " + at(signal.getEndSignal()),
                "Auto: next signal ahead");
        y += 15;
        if (home) {
            linkRow(c, mx, my, x, y, w, Signals.LINK_SWITCH, "Switch",
                    signal.getSwitchNode() == SignalEngine.NO_LINK ? null : "node " + at(signal.getSwitchNode()),
                    "Auto: first switch ahead");
        }

        int by = y0 + h - 22;
        String layout = horizontal ? "Lamps: row" : "Lamps: column";
        button(c, mx, my, layout, x, by, textWidth(layout) + 12, 16, FlatUi.ButtonStyle.FLAT, true, H_LAYOUT, 0);
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, true, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 48 - 4 - 48, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
    }

    private int lines(String text, int w) {
        return text == null ? 0 : Math.max(1, textRenderer.wrapLines(Text.literal(text), w).size());
    }

    /** Draws {@code text} wrapped to {@code w}; returns the y below it. */
    private int wrap(DrawContext c, String text, int x, int y, int w, int color) {
        if (text == null) {
            return y;
        }
        for (net.minecraft.text.OrderedText line : textRenderer.wrapLines(Text.literal(text), w)) {
            c.drawText(textRenderer, line, x, y, color, false);
            y += 10;
        }
        return y;
    }

    private void linkRow(DrawContext c, int mx, int my, int x, int y, int w, int kind, String label, String linked, String auto) {
        c.drawText(textRenderer, label, x, y + 4, FlatUi.TEXT_DIM, false);
        int bw = 40;
        int right = x + w;
        button(c, mx, my, "Auto", right - bw, y, bw, 14, FlatUi.ButtonStyle.GHOST, linked != null, H_AUTO, kind);
        button(c, mx, my, "Pick…", right - 2 * bw - 4, y, bw, 14,
                linked == null ? FlatUi.ButtonStyle.FLAT : FlatUi.ButtonStyle.PRIMARY, true, H_PICK, kind);
        // A highlighted Pick… already says it is linked: the value gets the room.
        String value = linked == null ? auto : linked;
        c.drawText(textRenderer, trim(value, w - 66 - 2 * bw - 8), x + 64, y + 4,
                linked == null ? FlatUi.TEXT_FAINT : FlatUi.TEXT, false);
    }

    private static String at(long pos) {
        net.minecraft.util.math.BlockPos p = net.minecraft.util.math.BlockPos.fromLong(pos);
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    private static String aspectName(int aspect) {
        return switch (aspect) {
            case SignalEngine.GREEN -> "green";
            case SignalEngine.YELLOW -> "yellow";
            default -> "red";
        };
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_MODE -> mode = arg;
            case H_LAYOUT -> horizontal = !horizontal;
            case H_SAVE -> save();
            case H_CANCEL -> close();
            case H_PICK -> {
                if (hasUnsavedChanges()) {
                    sendSettings();
                }
                close();
                SignalLinkMode.arm(signal.getPos(), arg);
            }
            case H_AUTO -> SignalLinkMode.send(signal.getPos(), arg, SignalEngine.NO_LINK, SignalEngine.NO_LINK);
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_SPEED) {
            speed = value * 5;
        } else if (key == S_SECTION) {
            section = value * 5;
        }
    }

    @Override
    protected boolean onEnter() {
        save();
        return true;
    }

    private void save() {
        sendSettings();
        close();
    }

    private void sendSettings() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(signal.getPos());
        buf.writeVarInt(mode);
        buf.writeVarInt(speed);
        buf.writeVarInt(section);
        buf.writeBoolean(horizontal);
        ClientPlayNetworking.send(Signals.UPDATE_SIGNAL_C2S, buf);
    }
}
