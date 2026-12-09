package com.stationannouncer.client.mtr;

import com.stationannouncer.client.mtraddon.ClientHoldRules;
import com.stationannouncer.client.mtraddon.ClientHoldState;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.MtrStationDecor;
import com.stationannouncer.mtr.StationDecorBlockEntity;
import com.stationannouncer.mtr.StationDecorBlockEntity.HoldIndicator;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.List;
import java.util.Locale;

/**
 * Holding-light settings (opened with the MTR brush).
 *
 * <p>The platform is chosen with the shared {@link PlatformPicker} — the same
 * list the PIDS screens use, so a light and the board above it are configured
 * the same way — capped at one selection; nothing ticked means "the nearest
 * platform", which is what an unconfigured light already does. Both timing
 * edges can be left on Auto, using the light's own defaults (yellow 5 s before
 * arrival / 6 s before departure, green 3 s before departure / 15 s after).</p>
 *
 * <p>Yellow lights additionally choose what to do about the dispatch addon's
 * platform hold rules: ignore them, stay lit while a train is held, or act purely
 * as a hold indicator. Green ones do not — green means "time to leave", which a
 * hold is precisely the absence of.</p>
 *
 * <p>Everything is saved through the shared decor channel.</p>
 */
@Environment(EnvType.CLIENT)
public class HoldingLightScreen extends PickerFormScreen {
    private static final int TEXT_HELD = 0xFFFFC03C;
    private static final int H_HOLD = 1;
    private static final int S_ON = 1;
    private static final int S_OFF = 2;

    /** Slider position that means "leave it on the light's own default". */
    private static final int AUTO = StationDecorBlockEntity.UNSET_SECONDS;

    /** How far the light hunts for a platform when none is picked (as the renderer does). */
    private static final int AUTO_PLATFORM_RADIUS = 8;

    private final StationDecorBlockEntity decor;
    private final boolean green;
    private int onSeconds;
    private int offSeconds;
    private HoldIndicator holdIndicator;

    public HoldingLightScreen(StationDecorBlockEntity decor) {
        super(Text.translatable("gui.station_announcer.holding_light.title"));
        this.decor = decor;
        this.green = decor.getCachedState().getBlock() instanceof com.stationannouncer.mtr.HoldingLightBlock light
                && light.green;
        this.onSeconds = decor.getLightOnSeconds();
        this.offSeconds = decor.getLightOffSeconds();
        this.holdIndicator = decor.getHoldIndicator();

        // The platform id is stored in the shared custom-name field as a string.
        long stored = storedPlatform(decor);
        this.picker = new PlatformPicker(decor.getPos(),
                stored == 0 ? List.of() : List.of(stored), 1, PICKER_WIDTH);
    }

    private static long storedPlatform(StationDecorBlockEntity decor) {
        String stored = decor.getCustomName().trim();
        if (stored.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(stored);
        } catch (NumberFormatException exception) {
            return 0; // not a platform id (a name left over from another decor block)
        }
    }

    // ------------------------------------------------------------- timing text

    private Text timingCaption(String key, int seconds) {
        int shown = seconds == AUTO ? defaultFor(key) : seconds;
        return seconds == AUTO
                ? Text.translatable("gui.station_announcer.holding_light." + key + ".auto", shown)
                : Text.translatable("gui.station_announcer.holding_light." + key, shown);
    }

    private int defaultFor(String key) {
        if (key.equals("on_delay")) {
            return green ? 3 : 5;
        }
        return green ? 15 : 6;
    }

    // ------------------------------------------------------------------ layout

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        y = caption(c, Text.translatable("gui.station_announcer.holding_light.platform").getString(), x, y);
        y = pickerRows(c, mx, my, x, y, green ? 140 : 180);

        long chosen = picker.getSingleSelected();
        String label = chosen == 0 ? "" : picker.labelFor(chosen);
        c.drawText(textRenderer, trim((chosen == 0 || label.isEmpty()
                        ? Text.translatable("gui.station_announcer.holding_light.hint_auto")
                        : Text.translatable("gui.station_announcer.holding_light.hint_platform", label)).getString(), w),
                x, y, FlatUi.TEXT_FAINT, false);
        y += 12;

        // -1 is the far-left "Auto" notch on both sliders.
        y = caption(c, timingCaption("on_delay", onSeconds).getString(), x, y);
        slider(c, mx, my, S_ON, "", 0, onSeconds, AUTO, StationDecorBlockEntity.MAX_LIGHT_SECONDS,
                onSeconds == AUTO ? "Auto" : onSeconds + " s", x, y, w);
        y += 15;
        y = caption(c, timingCaption("off_delay", offSeconds).getString(), x, y);
        slider(c, mx, my, S_OFF, "", 0, offSeconds, AUTO, StationDecorBlockEntity.MAX_LIGHT_SECONDS,
                offSeconds == AUTO ? "Auto" : offSeconds + " s", x, y, w);
        y += 15;

        if (!green) {
            y += 2;
            y = caption(c, Text.translatable("gui.station_announcer.holding_light.hold").getString(), x, y);
            HoldIndicator[] values = HoldIndicator.values();
            String[] labels = new String[values.length];
            for (int i = 0; i < values.length; i++) {
                labels[i] = holdLabel(values[i]).getString();
            }
            int hovered = segments(c, mx, my, labels, holdIndicator.ordinal(), x, y, w, H_HOLD);
            if (hovered >= 0) {
                tip(Text.translatable("gui.station_announcer.holding_light.hold."
                        + values[hovered].name().toLowerCase(Locale.ROOT) + ".tip"));
            }
            y += ROW;
            y = drawHoldHint(c, x, y, w);
        }
        return y;
    }

    private static Text holdLabel(HoldIndicator value) {
        return Text.translatable("gui.station_announcer.holding_light.hold." + value.name().toLowerCase(Locale.ROOT));
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_HOLD) {
            holdIndicator = HoldIndicator.values()[arg];
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_ON) {
            onSeconds = value;
        } else if (key == S_OFF) {
            offSeconds = value;
        }
    }

    // --------------------------------------------------------------- lifecycle

    @Override
    protected String state() {
        return picker.getSingleSelected() + "|" + onSeconds + "|" + offSeconds + "|" + holdIndicator;
    }

    @Override
    protected boolean save() {
        long chosen = picker.getSingleSelected();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(decor.getPos());
        buf.writeString(chosen == 0 ? "" : String.valueOf(chosen), StationDecorBlockEntity.MAX_NAME_LENGTH);
        buf.writeInt(onSeconds);
        buf.writeInt(offSeconds);
        buf.writeByte(holdIndicator.ordinal());
        ClientPlayNetworking.send(MtrStationDecor.UPDATE_DECOR_C2S, buf);
        return true;
    }

    // ---------------------------------------------------------------- drawing

    /** The platform this light will actually watch: the ticked one, else the nearest. */
    private long effectivePlatform() {
        long chosen = picker.getSingleSelected();
        return chosen != 0 ? chosen : MtrDataCache.closestPlatform(decor.getPos(), AUTO_PLATFORM_RADIUS);
    }

    /**
     * What the hold setting will actually do here: whether the watched platform
     * has a rule at all (a light set to follow holds on a platform nobody holds
     * at would simply never light), and whether one is in force right now — which
     * doubles as the in-game check that the wiring works.
     */
    private int drawHoldHint(DrawContext c, int x, int y, int w) {
        if (holdIndicator == HoldIndicator.OFF) {
            return note(c, Text.translatable("gui.station_announcer.holding_light.hold.hint_off"), x, y, w, FlatUi.TEXT_FAINT);
        }
        long platformId = effectivePlatform();
        if (platformId != 0 && ClientHoldState.isHeld(platformId)) {
            return note(c, Text.translatable("gui.station_announcer.holding_light.hold.hint_held"), x, y, w, TEXT_HELD);
        }
        ClientHoldRules.Rule rule = platformId == 0 ? null : ClientHoldRules.get(platformId);
        return note(c, rule == null
                ? Text.translatable("gui.station_announcer.holding_light.hold.hint_no_rule")
                : Text.translatable("gui.station_announcer.holding_light.hold.hint_rule", rule.watched().size()),
                x, y, w, FlatUi.TEXT_FAINT);
    }
}
