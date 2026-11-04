package com.stationannouncer.client.mtraddon.nav;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtraddon.LineStyles;
import com.stationannouncer.mtraddon.nav.GuideNetworking;
import com.stationannouncer.mtraddon.nav.TransitGuideItem;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The Transit Guide (item right-click): a phone-sized planner in the Citymapper mould.
 * "Where to?" searches every station of this world (the list comes from the server,
 * since MTR only syncs nearby stations), each shown with the bullets of its lines;
 * picking one plans through {@code /nav} so the HUD card, chat itinerary and waypoint
 * all work exactly as before. With a trip running, the guide shows every step and where
 * on the train to ride ("Board near the FRONT · for Exit A").
 */
@Environment(EnvType.CLIENT)
public class TransitGuideScreen extends FlatPaScreen {
    private static final int HIT_STATION = 1;
    private static final int HIT_STEPFREE = 2;
    private static final int HIT_END = 3;
    private static final int HIT_NEW = 4;
    private static final int HIT_CLOSE = 5;
    private static final int HIT_RECENT = 6;
    private static final int MAX_RECENT = 6;

    /** One destination: name + its lines' bullets. */
    public record StationEntry(String name, List<String> labels, List<Integer> colors) {
    }

    private static volatile List<StationEntry> stations = List.of();
    private static volatile boolean received;
    private static boolean stepFree;
    private static List<String> recent;

    private final FlatUi.TextBox search;
    private boolean planning;   // false + active trip = trip view
    private int scroll;
    private int listTop, listBottom, rowH = 18;

    // --------------------------------------------------------------- wiring

    /** Client init: the item's opener and the station-list receiver. */
    public static void register() {
        TransitGuideItem.OPENER = hand -> MinecraftClient.getInstance().setScreen(new TransitGuideScreen());
        ClientPlayNetworking.registerGlobalReceiver(GuideNetworking.STATIONS_S2C, (client, handler, buf, sender) -> {
            List<StationEntry> list;
            try {
                list = read(buf);
            } catch (Exception e) {
                StationAnnouncer.LOGGER.warn("Ignoring a malformed Transit Guide station list", e);
                return;
            }
            client.execute(() -> {
                stations = list;
                received = true;
            });
        });
    }

    private static List<StationEntry> read(PacketByteBuf buf) {
        int count = buf.readVarInt();
        if (count < 0 || count > GuideNetworking.MAX_STATIONS) {
            throw new IllegalArgumentException("station count " + count);
        }
        List<StationEntry> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String name = buf.readString(64);
            int lines = buf.readVarInt();
            if (lines < 0 || lines > GuideNetworking.MAX_LINES) {
                throw new IllegalArgumentException("line count " + lines);
            }
            List<String> labels = new ArrayList<>(lines);
            List<Integer> colors = new ArrayList<>(lines);
            for (int j = 0; j < lines; j++) {
                labels.add(buf.readString(8));
                colors.add(buf.readInt() & 0xFFFFFF);
            }
            out.add(new StationEntry(name, List.copyOf(labels), List.copyOf(colors)));
        }
        return List.copyOf(out);
    }

    // --------------------------------------------------------------- screen

    public TransitGuideScreen() {
        super(Text.translatable("item.station_announcer.transit_guide"));
        search = new FlatUi.TextBox(MinecraftClient.getInstance().textRenderer, 64, false);
        search.placeholder = Text.translatable("gui.station_announcer.guide.where").getString();
        search.onChange(text -> scroll = 0);
        planning = !ClientNav.isActive();
        if (recent == null) {
            recent = loadRecent();
        }
        ClientPlayNetworking.send(GuideNetworking.STATIONS_REQUEST_C2S, PacketByteBufs.create());
    }

    @Override
    protected void init() {
        super.init();
        if (planning) {
            focus(search);
        }
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        renderBackground(c, mx, my, 0);
        int w = Math.min(250, width - 16);
        int h = Math.min(300, height - 12);
        int x = (width - w) / 2;
        int y = (height - h) / 2;
        FlatUi.pane(c, x, y, w, h);
        // header: title + close
        FlatUi.rect(c, x, y, w, 22, FlatUi.PANE_RAISED);
        c.drawText(textRenderer, title, x + 8, y + 7, FlatUi.TEXT, false);
        button(c, mx, my, "×", x + w - 20, y + 3, 16, 16, FlatUi.ButtonStyle.GHOST, true, HIT_CLOSE, 0);

        if (!planning && ClientNav.isActive()) {
            drawTrip(c, mx, my, x, y + 26, w, h - 26);
        } else {
            drawPlanner(c, mx, my, x, y + 26, w, h - 26);
        }
    }

    private void drawPlanner(DrawContext c, int mx, int my, int x, int y, int w, int h) {
        box(c, search, x + 8, y, w - 16, 16, mx, my);
        toggleRow(c, mx, my, Text.translatable("gui.station_announcer.guide.stepfree").getString(), stepFree,
                x + 8, y + 21, w - 16, HIT_STEPFREE, 0);
        int top = y + 39;
        String q = search.getText().trim().toLowerCase(Locale.ROOT);
        List<StationEntry> shown = new ArrayList<>();
        String section;
        if (q.isEmpty() && !recent.isEmpty()) {
            section = Text.translatable("gui.station_announcer.guide.recent").getString();
            for (String name : recent) {
                StationEntry e = find(name);
                shown.add(e != null ? e : new StationEntry(name, List.of(), List.of()));
            }
        } else {
            section = Text.translatable("gui.station_announcer.guide.stations").getString();
            List<StationEntry> starts = new ArrayList<>();
            for (StationEntry e : stations) {
                String lower = e.name().toLowerCase(Locale.ROOT);
                if (q.isEmpty() || lower.startsWith(q)) {
                    starts.add(e);
                } else if (lower.contains(q)) {
                    shown.add(e);
                }
            }
            starts.addAll(shown);
            shown = starts;
        }
        c.drawText(textRenderer, section.toUpperCase(Locale.ROOT), x + 10, top, FlatUi.TEXT_FAINT, false);
        listTop = top + 11;
        listBottom = y + h - 8;
        if (shown.isEmpty()) {
            String msg = !received ? Text.translatable("gui.station_announcer.guide.loading").getString()
                    : Text.translatable("gui.station_announcer.guide.none").getString();
            c.drawText(textRenderer, msg, x + 10, listTop + 4, FlatUi.TEXT_DIM, false);
            return;
        }
        int maxScroll = Math.max(0, shown.size() * rowH - (listBottom - listTop));
        scroll = Math.max(0, Math.min(scroll, maxScroll));
        beginClip(c, x + 4, listTop, w - 8, listBottom - listTop);
        int ry = listTop - scroll;
        boolean recentMode = q.isEmpty() && !recent.isEmpty();
        for (int i = 0; i < shown.size(); i++, ry += rowH) {
            if (ry + rowH < listTop || ry > listBottom) {
                continue;
            }
            StationEntry e = shown.get(i);
            boolean hot = FlatUi.inside(mx, my, x + 4, ry, w - 8, rowH - 1) && my >= listTop && my < listBottom;
            if (hot) {
                FlatUi.rect(c, x + 4, ry, w - 8, rowH - 1, FlatUi.HOVER);
            }
            int bx = x + w - 10;
            // bullets, right-aligned
            for (int j = Math.min(e.labels().size(), 5) - 1; j >= 0; j--) {
                bx -= drawBullet(c, bx, ry + 3, e.labels().get(j), e.colors().get(j)) + 2;
            }
            c.drawText(textRenderer, trim(e.name(), bx - (x + 12) - 4), x + 12, ry + 5, FlatUi.TEXT, false);
            hit(x + 4, Math.max(ry, listTop), w - 8, Math.min(ry + rowH - 1, listBottom) - Math.max(ry, listTop),
                    recentMode ? HIT_RECENT : HIT_STATION, i);
        }
        endClip(c);
        lastShown = shown;
    }

    private List<StationEntry> lastShown = List.of();

    private void drawTrip(DrawContext c, int mx, int my, int x, int y, int w, int h) {
        c.drawText(textRenderer, Text.translatable("gui.station_announcer.guide.to").getString().toUpperCase(Locale.ROOT),
                x + 10, y, FlatUi.TEXT_FAINT, false);
        c.drawText(textRenderer, trim(ClientNav.destination(), w - 20), x + 10, y + 10, FlatUi.TEXT, false);
        int ry = y + 26;
        int bottom = y + h - 26;
        List<ClientNav.StepView> steps = ClientNav.steps();
        beginClip(c, x + 4, ry, w - 8, bottom - ry);
        for (ClientNav.StepView step : steps) {
            int rows = 2 + (step.tip().isEmpty() ? 0 : 1);
            int sh = rows * 10 + 6;
            if (step.current()) {
                FlatUi.rect(c, x + 4, ry - 2, w - 8, sh, FlatUi.SELECTED);
                FlatUi.rect(c, x + 4, ry - 2, 2, sh, FlatUi.ACCENT);
            }
            int tx = x + 12;
            if (step.color() != 0 || !step.label().isEmpty()) {
                String lbl = step.label() == null ? "" : step.label();
                tx += bulletAt(c, tx, ry, Math.max(11, textRenderer.getWidth(lbl) + 4), lbl, step.color()) + 4;
            } else {
                c.drawText(textRenderer, "»", tx, ry + 1, FlatUi.TEXT_DIM, false);
                tx += 10;
            }
            int textColor = step.done() ? FlatUi.TEXT_FAINT : FlatUi.TEXT;
            c.drawText(textRenderer, trim(step.title(), x + w - 10 - tx), tx, ry + 1, textColor, false);
            c.drawText(textRenderer, trim(step.detail(), x + w - 10 - tx), tx, ry + 11,
                    step.done() ? FlatUi.TEXT_FAINT : FlatUi.TEXT_DIM, false);
            if (!step.tip().isEmpty()) {
                FlatUi.rect(c, tx - 2, ry + 20, 2, 10, FlatUi.OK);
                c.drawText(textRenderer, trim(step.tip(), x + w - 12 - tx), tx + 3, ry + 21,
                        step.done() ? FlatUi.TEXT_FAINT : FlatUi.OK, false);
            }
            ry += sh + 3;
        }
        endClip(c);
        int by = y + h - 22;
        button(c, mx, my, Text.translatable("gui.station_announcer.guide.end").getString(), x + 8, by, (w - 20) / 2, 16,
                FlatUi.ButtonStyle.DANGER, true, HIT_END, 0);
        button(c, mx, my, Text.translatable("gui.station_announcer.guide.new").getString(), x + 12 + (w - 20) / 2, by,
                (w - 20) / 2, 16, FlatUi.ButtonStyle.PRIMARY, true, HIT_NEW, 0);
    }

    /** A small rounded bullet in the line colour; returns its width. */
    private int drawBullet(DrawContext c, int right, int y, String label, int color) {
        String text = label == null ? "" : label;
        int bw = Math.max(11, textRenderer.getWidth(text) + 4);
        return bulletAt(c, right - bw, y, bw, text, color);
    }

    private int bulletAt(DrawContext c, int left, int y, int bw, String text, int color) {
        int argb = 0xFF000000 | color;
        c.fill(left + 1, y, left + bw - 1, y + 11, argb);
        c.fill(left, y + 1, left + bw, y + 10, argb);
        int ink = LineStyles.needsDarkText(argb) ? 0xFF111111 : 0xFFFFFFFF;
        c.drawText(textRenderer, text, left + (bw - textRenderer.getWidth(text) + 1) / 2, y + 2, ink, false);
        return bw;
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case HIT_CLOSE -> close();
            case HIT_STEPFREE -> stepFree = !stepFree;
            case HIT_STATION, HIT_RECENT -> {
                if (arg >= 0 && arg < lastShown.size()) {
                    go(lastShown.get(arg).name());
                }
            }
            case HIT_END -> {
                sendCommand("nav stop");
                ClientNav.stop();
                planning = true;
                focus(search);
            }
            case HIT_NEW -> {
                planning = true;
                focus(search);
            }
            default -> {
            }
        }
    }

    private void go(String name) {
        remember(name);
        sendCommand(stepFree ? "nav stepfree " + name : "nav " + name);
        close();
    }

    private static void sendCommand(String command) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player != null && client.player.networkHandler != null) {
            client.player.networkHandler.sendChatCommand(command);
        }
    }

    @Override
    protected boolean onEnter() {
        if (planning && !lastShown.isEmpty()) {
            go(lastShown.get(0).name());
            return true;
        }
        return false;
    }

    @Override
    protected void onSlider(int key, int value) {
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        if (planning && mouseY >= listTop && mouseY < listBottom) {
            scroll -= (int) Math.round(verticalAmount * rowH * 2);
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    private static StationEntry find(String name) {
        for (StationEntry e : stations) {
            if (e.name().equalsIgnoreCase(name)) {
                return e;
            }
        }
        return null;
    }

    // ------------------------------------------------------------ recent trips

    private static Path recentFile() {
        return FabricLoader.getInstance().getConfigDir().resolve("station_announcer").resolve("transit_guide_recent.json");
    }

    private static List<String> loadRecent() {
        try {
            Path file = recentFile();
            if (Files.exists(file)) {
                List<String> list = new Gson().fromJson(Files.readString(file), new TypeToken<List<String>>() {
                }.getType());
                if (list != null) {
                    return new ArrayList<>(list.subList(0, Math.min(list.size(), MAX_RECENT)));
                }
            }
        } catch (Exception ignored) {
            // a broken file is just no recents
        }
        return new ArrayList<>();
    }

    private static void remember(String name) {
        recent.removeIf(n -> n.equalsIgnoreCase(name));
        recent.add(0, name);
        while (recent.size() > MAX_RECENT) {
            recent.remove(recent.size() - 1);
        }
        try {
            Path file = recentFile();
            Files.createDirectories(file.getParent());
            Files.writeString(file, new Gson().toJson(recent));
        } catch (Exception ignored) {
            // recents are a convenience
        }
    }
}
