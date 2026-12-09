package com.stationannouncer.client.mtraddon.nav;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.client.mtraddon.AddonClientConfig;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import org.jetbrains.annotations.Nullable;
import java.util.List;

/**
 * Settings for the journey directions, in {@code DrivingHudScreen}'s style:
 * the {@link AddonClientConfig} fields are edited IN PLACE so the card previews
 * live behind this (non-pausing) screen, Done persists to disk and Cancel puts
 * back the values captured at open. Per-player client config — no packets, no
 * permissions.
 */
@Environment(EnvType.CLIENT)
public class NavSettingsScreen extends FlatFormScreen {
    private static final int H_TOGGLE = 1;
    private static final int H_CORNER = 2;

    private static final List<String> CORNERS =
            List.of("top_left", "top_right", "bottom_left", "bottom_right");

    @Nullable
    private final Screen parent;

    // Captured at open, restored on Cancel.
    private final boolean oldHudEnabled;
    private final String oldCorner;
    private final boolean oldWaypoint;
    private final boolean oldChat;
    private final boolean oldAlerts;
    private final boolean oldSound;

    public NavSettingsScreen(@Nullable Screen parent) {
        super(Text.translatable("gui.station_announcer.nav.title"), 330);
        this.parent = parent;
        AddonClientConfig config = AddonClientConfig.get();
        oldHudEnabled = config.navHudEnabled;
        oldCorner = config.navHudCorner;
        oldWaypoint = config.navWaypointEnabled;
        oldChat = config.navChatEnabled;
        oldAlerts = config.navAlertsEnabled;
        oldSound = config.navSoundEnabled;
    }

    private static String t(String key) {
        return Text.translatable("gui.station_announcer.nav." + key).getString();
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        AddonClientConfig config = AddonClientConfig.get();
        int col = (w - 10) / 2;
        int rx = x + col + 10;
        // Left column: what is shown. Right column: where, and how loud.
        toggle(c, mx, my, t("hud_enabled"), config.navHudEnabled, x, y, col, H_TOGGLE, 0);
        String corner = CORNERS.contains(config.navHudCorner) ? config.navHudCorner : "top_right";
        cycle(c, mx, my, t("corner"), t("corner_" + corner), rx, y, col, true, H_CORNER, 0);
        y += ROW;
        toggle(c, mx, my, t("waypoint"), config.navWaypointEnabled, x, y, col, H_TOGGLE, 1);
        toggle(c, mx, my, t("alerts"), config.navAlertsEnabled, rx, y, col, H_TOGGLE, 3);
        y += ROW;
        toggle(c, mx, my, t("chat"), config.navChatEnabled, x, y, col, H_TOGGLE, 2);
        toggle(c, mx, my, t("sound"), config.navSoundEnabled, rx, y, col, H_TOGGLE, 4);
        y += ROW + 2;
        return note(c, Text.translatable("gui.station_announcer.nav.hint"), x, y, w, FlatUi.TEXT_FAINT);
    }

    @Override
    protected void onPress(int id, int arg) {
        AddonClientConfig config = AddonClientConfig.get();
        if (id == H_CORNER) {
            int index = CORNERS.indexOf(config.navHudCorner);
            config.navHudCorner = CORNERS.get(index < 0 ? 2 : (index + 1) % CORNERS.size());
        } else if (id == H_TOGGLE) {
            switch (arg) {
                case 0 -> config.navHudEnabled = !config.navHudEnabled;
                case 1 -> config.navWaypointEnabled = !config.navWaypointEnabled;
                case 2 -> config.navChatEnabled = !config.navChatEnabled;
                case 3 -> config.navAlertsEnabled = !config.navAlertsEnabled;
                default -> config.navSoundEnabled = !config.navSoundEnabled;
            }
        }
    }

    @Override
    protected String state() {
        AddonClientConfig config = AddonClientConfig.get();
        return config.navHudEnabled + " " + config.navHudCorner + " " + config.navWaypointEnabled + " "
                + config.navChatEnabled + " " + config.navAlertsEnabled + " " + config.navSoundEnabled;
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
        config.navHudEnabled = oldHudEnabled;
        config.navHudCorner = oldCorner;
        config.navWaypointEnabled = oldWaypoint;
        config.navChatEnabled = oldChat;
        config.navAlertsEnabled = oldAlerts;
        config.navSoundEnabled = oldSound;
        close();
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
