package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.mtraddon.crew.CrewProtocol;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import org.jetbrains.annotations.Nullable;
import java.util.List;

/**
 * Feature 4's settings screen, opened with the Driving HUD keybinding
 * (default H, rebindable in vanilla Controls). Edits
 * {@link AddonClientConfig}'s HUD fields IN PLACE so the panel previews live
 * behind the (non-pausing) screen; Done persists to disk, Cancel restores the
 * values captured at open. Everything is per-player client config — no
 * packets, no permissions. The bottom row holds the train-crew settings (crew
 * panel, vigilance on/off and interval).
 */
@Environment(EnvType.CLIENT)
public class DrivingHudScreen extends FlatFormScreen {
    private static final int H_TOGGLE = 1;
    private static final int H_STYLE = 2;
    private static final int H_CORNER = 3;
    private static final int S_HZ = 1;
    private static final int S_LOOKAHEAD = 2;
    private static final int S_THRESHOLD = 3;
    private static final int S_VIGILANCE = 4;
    private static final List<String> STYLES = List.of("cab", "cab_mph", "classic");

    private static final List<String> CORNERS =
            List.of("top_left", "top_right", "bottom_left", "bottom_right");

    @Nullable
    private final Screen parent;

    // Captured at open, restored on Cancel.
    private final boolean oldEnabled;
    private final boolean oldShowSpeedLimits;
    private final boolean oldShowSignals;
    private final boolean oldShowNextStop;
    private final boolean oldShowOnTime;
    private final boolean oldShowDoors;
    private final int oldUpdateHz;
    private final int oldLookaheadMeters;
    private final int oldOnTimeThresholdSeconds;
    private final String oldCorner;
    private final int oldMargin;
    private final boolean oldCrewPanelEnabled;
    private final boolean oldCrewVigilanceEnabled;
    private final int oldCrewVigilanceSeconds;
    private final String oldHudStyle;
    private final boolean oldCabMph;
    private final boolean oldSkipStartup;

    public DrivingHudScreen(@Nullable Screen parent) {
        super(Text.translatable("gui.station_announcer.driving_hud.title"), 380);
        this.parent = parent;
        AddonClientConfig config = AddonClientConfig.get();
        oldEnabled = config.hudEnabled;
        oldShowSpeedLimits = config.hudShowSpeedLimits;
        oldShowSignals = config.hudShowSignals;
        oldShowNextStop = config.hudShowNextStop;
        oldShowOnTime = config.hudShowOnTime;
        oldShowDoors = config.hudShowDoors;
        oldUpdateHz = config.hudUpdateHz;
        oldLookaheadMeters = config.hudLookaheadMeters;
        oldOnTimeThresholdSeconds = config.hudOnTimeThresholdSeconds;
        oldCorner = config.hudCorner;
        oldMargin = config.hudMargin;
        oldCrewPanelEnabled = config.crewPanelEnabled;
        oldCrewVigilanceEnabled = config.crewVigilanceEnabled;
        oldCrewVigilanceSeconds = config.crewVigilanceSeconds;
        oldHudStyle = config.hudStyle;
        oldCabMph = config.cabMph;
        oldSkipStartup = config.crewSkipStartup;
    }

    private static String t(String key) {
        return Text.translatable("gui.station_announcer.driving_hud." + key).getString();
    }

    private static Text t(String key, int value) {
        return Text.translatable("gui.station_announcer.driving_hud." + key, value);
    }

    private static String style(AddonClientConfig config) {
        return config.isClassicHud() ? "classic" : config.cabMph ? "cab_mph" : "cab";
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        AddonClientConfig config = AddonClientConfig.get();
        int col = (w - 10) / 2;
        int rx = x + col + 10;
        int label = Math.min(84, col / 2);
        // Left column: element toggles (they apply to the classic panel) and the HUD style.
        // Right column: tunables and the crew settings.
        toggle(c, mx, my, t("enabled"), config.hudEnabled, x, y, col, H_TOGGLE, 0);
        sliderRow(c, mx, my, S_HZ, t("update_hz", config.hudUpdateHz), label, config.hudUpdateHz, 1, 10, rx, y, col);
        y += ROW;
        toggle(c, mx, my, t("show_next_stop"), config.hudShowNextStop, x, y, col, H_TOGGLE, 1);
        sliderRow(c, mx, my, S_LOOKAHEAD, t("lookahead", config.hudLookaheadMeters), label,
                config.hudLookaheadMeters, 250, 5000, rx, y, col);
        y += ROW;
        toggle(c, mx, my, t("show_on_time"), config.hudShowOnTime, x, y, col, H_TOGGLE, 2);
        sliderRow(c, mx, my, S_THRESHOLD, t("threshold", config.hudOnTimeThresholdSeconds), label,
                config.hudOnTimeThresholdSeconds, 5, 60, rx, y, col);
        y += ROW;
        toggle(c, mx, my, t("show_speed_limits"), config.hudShowSpeedLimits, x, y, col, H_TOGGLE, 3);
        String corner = CORNERS.contains(config.hudCorner) ? config.hudCorner : CORNERS.get(0);
        cycle(c, mx, my, t("corner"), t("corner_" + corner), rx, y, col, true, H_CORNER, 0);
        y += ROW;
        toggle(c, mx, my, t("show_signals"), config.hudShowSignals, x, y, col, H_TOGGLE, 4);
        toggle(c, mx, my, t("skip_startup"), config.crewSkipStartup, rx, y, col, H_TOGGLE, 6);
        y += ROW;
        toggle(c, mx, my, t("show_doors"), config.hudShowDoors, x, y, col, H_TOGGLE, 5);
        toggle(c, mx, my, t("crew_vigilance"), config.crewVigilanceEnabled, rx, y, col, H_TOGGLE, 7);
        y += ROW;
        cycle(c, mx, my, t("style"), t("style_" + style(config)), x, y, col, true, H_STYLE, 0);
        int vigilance = MathHelper.clamp(config.crewVigilanceSeconds, CrewProtocol.MIN_VIGIL_SECONDS,
                CrewProtocol.MAX_VIGIL_SECONDS);
        sliderRow(c, mx, my, S_VIGILANCE, t("crew_vigilance_seconds", vigilance), label, vigilance,
                CrewProtocol.MIN_VIGIL_SECONDS, CrewProtocol.MAX_VIGIL_SECONDS, rx, y, col);
        y += ROW + 2;
        return note(c, Text.translatable("gui.station_announcer.driving_hud.hint"), x, y, w, FlatUi.TEXT_FAINT);
    }

    @Override
    protected void onPress(int id, int arg) {
        AddonClientConfig config = AddonClientConfig.get();
        if (id == H_CORNER) {
            config.hudCorner = CORNERS.get((Math.max(0, CORNERS.indexOf(config.hudCorner)) + 1) % CORNERS.size());
        } else if (id == H_STYLE) {
            String value = STYLES.get((STYLES.indexOf(style(config)) + 1) % STYLES.size());
            config.hudStyle = value.equals("classic") ? "classic" : "cab";
            config.cabMph = value.equals("cab_mph");
        } else if (id == H_TOGGLE) {
            switch (arg) {
                case 0 -> config.hudEnabled = !config.hudEnabled;
                case 1 -> config.hudShowNextStop = !config.hudShowNextStop;
                case 2 -> config.hudShowOnTime = !config.hudShowOnTime;
                case 3 -> config.hudShowSpeedLimits = !config.hudShowSpeedLimits;
                case 4 -> config.hudShowSignals = !config.hudShowSignals;
                case 5 -> config.hudShowDoors = !config.hudShowDoors;
                case 6 -> config.crewSkipStartup = !config.crewSkipStartup;
                default -> config.crewVigilanceEnabled = !config.crewVigilanceEnabled;
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        AddonClientConfig config = AddonClientConfig.get();
        switch (key) {
            case S_HZ -> config.hudUpdateHz = value;
            case S_LOOKAHEAD -> config.hudLookaheadMeters = value;
            case S_THRESHOLD -> config.hudOnTimeThresholdSeconds = value;
            case S_VIGILANCE -> config.crewVigilanceSeconds = value;
            default -> {
            }
        }
    }

    @Override
    protected String state() {
        AddonClientConfig config = AddonClientConfig.get();
        return config.hudEnabled + " " + config.hudShowSpeedLimits + " " + config.hudShowSignals + " "
                + config.hudShowNextStop + " " + config.hudShowOnTime + " " + config.hudShowDoors + " "
                + config.hudUpdateHz + " " + config.hudLookaheadMeters + " " + config.hudOnTimeThresholdSeconds + " "
                + config.hudCorner + " " + config.crewVigilanceEnabled + " " + config.crewVigilanceSeconds + " "
                + config.hudStyle + " " + config.cabMph + " " + config.crewSkipStartup;
    }

    @Override
    protected boolean save() {
        AddonClientConfig.persist();
        return true;
    }

    /** Cancel, and Esc → Discard: put back the values captured at open. */
    @Override
    public void discardAndClose() {
        AddonClientConfig config = AddonClientConfig.get();
        config.hudEnabled = oldEnabled;
        config.hudShowSpeedLimits = oldShowSpeedLimits;
        config.hudShowSignals = oldShowSignals;
        config.hudShowNextStop = oldShowNextStop;
        config.hudShowOnTime = oldShowOnTime;
        config.hudShowDoors = oldShowDoors;
        config.hudUpdateHz = oldUpdateHz;
        config.hudLookaheadMeters = oldLookaheadMeters;
        config.hudOnTimeThresholdSeconds = oldOnTimeThresholdSeconds;
        config.hudCorner = oldCorner;
        config.hudMargin = oldMargin;
        config.crewPanelEnabled = oldCrewPanelEnabled;
        config.crewVigilanceEnabled = oldCrewVigilanceEnabled;
        config.crewVigilanceSeconds = oldCrewVigilanceSeconds;
        config.hudStyle = oldHudStyle;
        config.cabMph = oldCabMph;
        config.crewSkipStartup = oldSkipStartup;
        close();
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
