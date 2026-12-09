package com.stationannouncer.client.gui;

import com.stationannouncer.client.ClientConfig;
import com.stationannouncer.client.mtraddon.AddonClientConfig;
import com.stationannouncer.client.mtraddon.DrivingHudScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.KeybindsScreen;
import net.minecraft.text.Text;
import org.jetbrains.annotations.Nullable;

/**
 * The mod's settings screen: everything a player can change on their own
 * client, in one place. Reached from Mod Menu's mod list, from the key bind
 * this mod registers, or from the driving HUD's own screen.
 *
 * <p>Two config files sit behind it — {@link ClientConfig} for the PA system
 * and {@link AddonClientConfig} for the dispatch addon — and nothing is
 * written until Done, so Cancel really does back out.</p>
 *
 * <p>Settings with a screen of their own are LINKED rather than copied: the
 * driving HUD has a dozen options and its own editor already, and duplicating
 * those controls here would leave two places to keep in step.</p>
 */
@Environment(EnvType.CLIENT)
public class StationAnnouncerConfigScreen extends FlatFormScreen {
    private static final int H_TOGGLE = 1;
    private static final int H_DISPLAY = 2;
    private static final int H_ENGINE = 3;
    private static final int H_CHIME_CATEGORY = 4;
    private static final int H_ESCAPE = 5;
    private static final int H_DRIVING_HUD = 6;
    private static final int H_KEYS = 7;
    private static final int H_OPEN_MAPS = 8;

    private static final String[] ENGINES = {"auto", "narrator", "system"};
    private static final String[] CHIME_CATEGORIES = {"master", "blocks", "ambient", "voice"};
    private static final String[] ESCAPE_ACTIONS = {"ask", "save", "discard"};
    private static final String[] TOGGLES = {"speech", "chime", "platform_screen", "route_screen", "lift_doors",
            "dashboard_folders", "disruptions", "tools", "offline_maps"};

    @Nullable
    private final Screen parent;

    // Working copies: nothing reaches the config objects until Done.
    private boolean tts;
    private boolean chime;
    private boolean actionBar;
    private String backend;
    private final String initialVoice;
    private FlatUi.TextBox voice;
    private String chimeCategory;
    private String escapeAction;
    private boolean platformScreen;
    private boolean routeScreen;
    private boolean dashboardFolders;
    private boolean liftDoors;
    private boolean disruptions;
    private boolean tools;
    private boolean offlineMaps;

    public StationAnnouncerConfigScreen(@Nullable Screen parent) {
        super(Text.translatable("gui.station_announcer.config.title"), 340);
        this.parent = parent;
        ClientConfig client = ClientConfig.get();
        this.tts = client.enableTts;
        this.chime = client.enableChime;
        this.actionBar = client.useActionBar();
        this.backend = client.backend();
        this.initialVoice = client.voice == null ? "" : client.voice;
        this.chimeCategory = client.chimeCategory == null ? "master" : client.chimeCategory;
        this.escapeAction = client.escapeAction == null ? "ask" : client.escapeAction;
        AddonClientConfig addon = AddonClientConfig.get();
        this.platformScreen = addon.replacePlatformScreen;
        this.routeScreen = addon.replaceRouteScreen;
        this.dashboardFolders = addon.dashboardFolders;
        this.liftDoors = addon.showLiftDoorSidesButton;
        this.disruptions = addon.showDisruptionsButton;
        this.tools = addon.showToolsButton;
        this.offlineMaps = addon.offlineMapCopies;
    }

    @Override
    protected void setup() {
        voice = new FlatUi.TextBox(textRenderer, 64, false);
        voice.placeholder = t("voice.hint");
        voice.load(initialVoice);
    }

    // ------------------------------------------------------------------ layout

    private static String t(String key) {
        return Text.translatable("gui.station_announcer.config." + key).getString();
    }

    private boolean toggleValue(int index) {
        return switch (index) {
            case 0 -> tts;
            case 1 -> chime;
            case 2 -> platformScreen;
            case 3 -> routeScreen;
            case 4 -> liftDoors;
            case 5 -> dashboardFolders;
            case 6 -> disruptions;
            case 7 -> tools;
            default -> offlineMaps;
        };
    }

    /** An on/off row whose label and hover note come from one key. */
    private void onOff(DrawContext c, int mx, int my, int index, int x, int y, int w) {
        if (toggle(c, mx, my, t(TOGGLES[index]), toggleValue(index), x, y, w, H_TOGGLE, index)) {
            tip(Text.translatable("gui.station_announcer.config." + TOGGLES[index] + ".tip"));
        }
    }

    private void choice(DrawContext c, int mx, int my, String key, String value, boolean valueTip, int x, int y, int w, int id) {
        if (cycle(c, mx, my, t(key), t(key + "." + value), x, y, w, true, id, 0)) {
            tip(Text.translatable("gui.station_announcer.config." + key + (valueTip ? "." + value : "") + ".tip"));
        }
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        int col = (w - 10) / 2;
        int rx = x + col + 10;

        FlatUi.heading(c, textRenderer, t("section.announcements"), x, y + 1);
        y += 11;
        onOff(c, mx, my, 0, x, y, col);
        onOff(c, mx, my, 1, rx, y, col);
        y += ROW;
        cycle(c, mx, my, t("display"), t("display." + (actionBar ? "actionbar" : "chat")), x, y, col, true, H_DISPLAY, 0);
        choice(c, mx, my, "engine", backend, true, rx, y, col, H_ENGINE);
        y += ROW;
        choice(c, mx, my, "chime_category", chimeCategory, true, x, y, w, H_CHIME_CATEGORY);
        y += ROW;
        choice(c, mx, my, "escape", escapeAction, false, x, y, w, H_ESCAPE);
        y += ROW;
        String voiceLabel = t("voice");
        int labelW = textWidth(voiceLabel) + 8;
        boolean overVoice = FlatUi.inside(mx, my, x, y, w, 16);
        c.drawText(textRenderer, voiceLabel, x, y + 4, overVoice ? FlatUi.TEXT : FlatUi.TEXT_DIM, false);
        box(c, voice, x + labelW, y, w - labelW, 16, mx, my);
        if (overVoice && !voice.isFocused()) {
            tip(Text.translatable("gui.station_announcer.config.voice.tip"));
        }
        y += 21;

        FlatUi.heading(c, textRenderer, t("section.dispatch"), x, y + 1);
        y += 11;
        onOff(c, mx, my, 2, x, y, col);
        onOff(c, mx, my, 3, rx, y, col);
        y += ROW;
        onOff(c, mx, my, 4, x, y, col);
        onOff(c, mx, my, 5, rx, y, col);
        y += ROW;
        onOff(c, mx, my, 6, x, y, col);
        onOff(c, mx, my, 7, rx, y, col);
        y += ROW;
        // Map+ offline copies: the switch, and where they are
        onOff(c, mx, my, 8, x, y, col);
        if (button(c, mx, my, trim(t("offline_maps.open"), col - 8), rx, y, col, 15, FlatUi.ButtonStyle.FLAT, true,
                H_OPEN_MAPS, 0)) {
            tip(Text.translatable("gui.station_announcer.config.offline_maps.open.tip"));
        }
        y += ROW + 2;
        // Both of these have their own screens; link rather than duplicate.
        button(c, mx, my, t("driving_hud"), x, y, col, 15, FlatUi.ButtonStyle.FLAT, true, H_DRIVING_HUD, 0);
        button(c, mx, my, t("keys"), rx, y, col, 15, FlatUi.ButtonStyle.FLAT, true, H_KEYS, 0);
        return y + ROW;
    }

    private static String next(String[] values, String current) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(current)) {
                return values[(i + 1) % values.length];
            }
        }
        return values[0];
    }

    @Override
    protected void onPress(int id, int arg) {
        switch (id) {
            case H_TOGGLE -> {
                switch (arg) {
                    case 0 -> tts = !tts;
                    case 1 -> chime = !chime;
                    case 2 -> platformScreen = !platformScreen;
                    case 3 -> routeScreen = !routeScreen;
                    case 4 -> liftDoors = !liftDoors;
                    case 5 -> dashboardFolders = !dashboardFolders;
                    case 6 -> disruptions = !disruptions;
                    case 7 -> tools = !tools;
                    default -> offlineMaps = !offlineMaps;
                }
            }
            case H_DISPLAY -> actionBar = !actionBar;
            case H_ENGINE -> backend = next(ENGINES, backend);
            case H_CHIME_CATEGORY -> chimeCategory = next(CHIME_CATEGORIES, chimeCategory);
            case H_ESCAPE -> escapeAction = next(ESCAPE_ACTIONS, escapeAction);
            case H_DRIVING_HUD -> {
                write();   // the HUD screen writes the same file
                markSaved();
                MinecraftClient.getInstance().setScreen(new DrivingHudScreen(this));
            }
            case H_KEYS -> MinecraftClient.getInstance().setScreen(
                    new KeybindsScreen(this, MinecraftClient.getInstance().options));
            case H_OPEN_MAPS -> {
                java.nio.file.Path folder = com.stationannouncer.client.mtraddon.OfflineMapSaver.folder();
                try {
                    java.nio.file.Files.createDirectories(folder);
                } catch (java.io.IOException ignored) {
                    // the OS opener will say it is missing
                }
                net.minecraft.util.Util.getOperatingSystem().open(folder.toFile());
            }
            default -> {
            }
        }
    }

    // --------------------------------------------------------------- lifecycle

    @Override
    protected String state() {
        return tts + " " + chime + " " + actionBar + " " + backend + " " + chimeCategory + " " + escapeAction + " "
                + platformScreen + " " + routeScreen + " " + dashboardFolders + " " + liftDoors + " " + disruptions
                + " " + tools + " " + offlineMaps + "\n" + voice.getText();
    }

    @Override
    protected boolean save() {
        write();
        return true;
    }

    private void write() {
        ClientConfig client = ClientConfig.get();
        client.enableTts = tts;
        client.enableChime = chime;
        client.displayMode = actionBar ? "actionbar" : "chat";
        client.ttsBackend = backend;
        client.chimeCategory = chimeCategory;
        client.escapeAction = escapeAction;
        client.voice = voice.getText().trim();
        ClientConfig.persist();

        AddonClientConfig addon = AddonClientConfig.get();
        addon.replacePlatformScreen = platformScreen;
        addon.replaceRouteScreen = routeScreen;
        addon.dashboardFolders = dashboardFolders;
        addon.showLiftDoorSidesButton = liftDoors;
        addon.showDisruptionsButton = disruptions;
        addon.showToolsButton = tools;
        addon.offlineMapCopies = offlineMaps;
        AddonClientConfig.persist();
    }

    @Override
    public void close() {
        MinecraftClient.getInstance().setScreen(parent);
    }
}
