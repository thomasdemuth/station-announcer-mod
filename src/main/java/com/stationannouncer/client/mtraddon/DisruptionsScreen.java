package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.mtraddon.disruption.DisruptionNetworking;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import org.mtr.core.data.Route;
import org.mtr.mod.client.MinecraftClientData;
import java.util.ArrayList;
import java.util.List;

/**
 * Feature 6's management hub, opened by the "Disruptions" button injected on MTR's
 * dashboard. A FlatUi board ({@link FlatFormScreen}, no vanilla widgets): one
 * scannable row per disruption carrying its severity badge,
 * message, affected-line chips, state and time window, with the three actions
 * (toggle / edit / delete) inline on the row instead of select-then-act.
 *
 * <p>Presentation only — the packets, the data model and every server behaviour
 * are exactly as before. The toggle sends the same upsert packet the editor does,
 * with only {@code active} flipped.</p>
 */
@Environment(EnvType.CLIENT)
public class DisruptionsScreen extends FlatFormScreen {
    static final int PANEL_WIDTH = 360;
    static final int WIDGET_HEIGHT = 20;
    private static final int ROW_HEIGHT = 30;

    private static final int TOGGLE_WIDTH = 30;
    private static final int EDIT_WIDTH = 32;
    private static final int POSTERS_WIDTH = 44;
    private static final int DELETE_WIDTH = 14;
    private static final int ACTIONS_WIDTH = TOGGLE_WIDTH + EDIT_WIDTH + POSTERS_WIDTH + DELETE_WIDTH + 12;

    private static final int H_ROW = 1;
    private static final int H_TOGGLE = 2;
    private static final int H_EDIT = 3;
    private static final int H_POSTERS = 4;
    private static final int H_DELETE = 5;
    private static final int H_NEW = 6;
    private static final int H_STOPS = 7;

    private static final int SEVERE = 0xFFD23B3B;
    private static final int MAJOR = 0xFFD9822B;
    private static final int MINOR = 0xFFD9C22B;
    private static final int INFO = 0xFF3C7DD9;

    /** Kept for the sibling screens that still read the palette from here. */
    static final int TEXT_DIM = AddonUi.TEXT_DIM;
    static final int TEXT_FAINT = AddonUi.TEXT_FAINT;

    private final Screen parent;
    private List<ClientDisruptions.Entry> rows = List.of();

    public DisruptionsScreen(Screen parent) {
        super(Text.translatable("gui.station_announcer.disruptions.title"), PANEL_WIDTH + 16);
        this.parent = parent;
    }

    // ------------------------------------------------------------ behaviour

    @Override
    protected boolean hasCancel() {
        return false; // every action applies at once
    }

    @Override
    protected String state() {
        return "";
    }

    @Override
    protected boolean save() {
        return true;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (client == null) {
            return;
        }
        if (id == H_NEW) {
            client.setScreen(new DisruptionEditScreen(null, this));
            return;
        }
        if (id == H_STOPS) {
            client.setScreen(new StopChangeRoutesScreen(this));
            return;
        }
        if (arg < 0 || arg >= rows.size()) {
            return;
        }
        ClientDisruptions.Entry entry = rows.get(arg);
        switch (id) {
            case H_TOGGLE -> sendToggle(entry);
            case H_POSTERS -> client.setScreen(new PosterListScreen(entry.id(), this));
            case H_DELETE -> sendDelete(entry.id());
            // Clicking the body of a row opens it — the obvious expectation.
            case H_EDIT, H_ROW -> client.setScreen(new DisruptionEditScreen(entry, this));
            default -> {
            }
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }

    // -------------------------------------------------------------- drawing

    @Override
    protected int body(DrawContext context, int mouseX, int mouseY, int x, int y, int w) {
        // Keep the freshly synced list in hand every frame.
        rows = ClientDisruptions.all();
        int changes = ClientStopChanges.count();
        context.drawText(textRenderer,
                changes > 0
                        ? Text.translatable("gui.station_announcer.stop_changes.marker", changes)
                        : Text.translatable("gui.station_announcer.disruptions.summary", rows.size()),
                x, y + 1, changes > 0 ? MAJOR : FlatUi.TEXT_FAINT, false);
        y += 13;
        if (rows.isEmpty()) {
            String none = Text.translatable("gui.station_announcer.disruptions.none").getString();
            context.drawText(textRenderer, none, x + (w - textWidth(none)) / 2, y + 18, FlatUi.TEXT_FAINT, false);
            return y + 46;
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < rows.size(); i++) {
            if (y + ROW_HEIGHT >= 0 && y <= height) {
                boolean hovered = FlatUi.inside(mouseX, mouseY, x, y, w, ROW_HEIGHT);
                hit(x, y, w, ROW_HEIGHT, H_ROW, i);
                drawRow(context, rows.get(i), i, x, y, w, hovered, mouseX, mouseY, now);
            }
            y += ROW_HEIGHT;
        }
        return y;
    }

    @Override
    protected void footer(DrawContext context, int mouseX, int mouseY, int x, int y, int w) {
        String fresh = Text.translatable("gui.station_announcer.disruptions.new").getString();
        int freshWidth = Math.min(textWidth(fresh) + 12, w / 2);
        button(context, mouseX, mouseY, trim(fresh, freshWidth - 6), x, y, freshWidth, 16,
                FlatUi.ButtonStyle.FLAT, true, H_NEW, 0);
        String stops = Text.translatable("gui.station_announcer.stop_changes.button").getString();
        int stopsWidth = Math.min(textWidth(stops) + 12, w - freshWidth - 4);
        button(context, mouseX, mouseY, trim(stops, stopsWidth - 6), x + freshWidth + 4, y, stopsWidth, 16,
                FlatUi.ButtonStyle.FLAT, true, H_STOPS, 0);
    }

    private void drawRow(DrawContext context, ClientDisruptions.Entry entry, int index, int left, int rowY, int w,
                         boolean hovered, int mouseX, int mouseY, long now) {
        int right = left + w;
        boolean live = entry.isActiveAt(now);
        if (hovered) {
            context.fill(left, rowY, right, rowY + ROW_HEIGHT, FlatUi.HOVER);
        }
        context.fill(left, rowY + ROW_HEIGHT - 1, right, rowY + ROW_HEIGHT, FlatUi.BORDER);
        // A severity spine down the left edge, so the board reads at a glance.
        context.fill(left, rowY, left + 3, rowY + ROW_HEIGHT - 1,
                live ? severityColor(entry.severity()) : 0xFF3A3A45);

        int textLeft = left + 7;
        int actionsLeft = right - ACTIONS_WIDTH;
        int textRight = actionsLeft - 6;

        // Line 1: severity badge + message preview.
        int x = textLeft;
        x += AddonUi.chip(context, textRenderer,
                Text.translatable(severityKey(entry.severity())).getString(),
                x, rowY + 3, live ? severityColor(entry.severity()) : 0xFF4A4A55) + 5;
        context.drawText(textRenderer,
                textRenderer.trimToWidth(entry.message(), Math.max(10, textRight - x)),
                x, rowY + 4, live ? FlatUi.TEXT : FlatUi.TEXT_FAINT, false);

        // Line 2: the affected lines as colour chips, then the time window.
        String window = window(entry, now);
        int windowWidth = window.isEmpty() ? 0 : textRenderer.getWidth(window) + 4;
        int chipLimit = textRight - windowWidth;
        int chipX = textLeft;
        List<LineChip> chips = lineChips(entry);
        if (chips.isEmpty()) {
            context.drawText(textRenderer,
                    Text.translatable("gui.station_announcer.disruptions.no_lines"),
                    chipX, rowY + 18, FlatUi.TEXT_FAINT, false);
        } else {
            for (int i = 0; i < chips.size(); i++) {
                LineChip chip = chips.get(i);
                int chipWidth = textRenderer.getWidth(chip.label()) + 8;
                if (chipX + chipWidth > chipLimit) {
                    context.drawText(textRenderer, "+" + (chips.size() - i), chipX, rowY + 18, FlatUi.TEXT_FAINT, false);
                    break;
                }
                chipX += AddonUi.chip(context, textRenderer, chip.label(), chipX, rowY + 16, chip.color()) + 3;
            }
        }
        if (!window.isEmpty()) {
            context.drawText(textRenderer, window, textRight - windowWidth + 4, rowY + 18, FlatUi.TEXT_FAINT, false);
        }

        // Inline actions.
        int actionX = actionsLeft;
        int actionY = rowY + (ROW_HEIGHT - 14) / 2;
        AddonUi.inlineButton(context, textRenderer,
                Text.translatable(entry.active()
                        ? "gui.station_announcer.disruptions.on"
                        : "gui.station_announcer.disruptions.off").getString(),
                actionX, actionY, TOGGLE_WIDTH, 14, mouseX, mouseY,
                entry.active() ? FlatUi.OK : FlatUi.TEXT_FAINT);
        hit(actionX, rowY, TOGGLE_WIDTH, ROW_HEIGHT, H_TOGGLE, index);
        actionX += TOGGLE_WIDTH + 4;
        AddonUi.inlineButton(context, textRenderer,
                Text.translatable("gui.station_announcer.disruptions.edit").getString(),
                actionX, actionY, EDIT_WIDTH, 14, mouseX, mouseY, FlatUi.TEXT);
        hit(actionX, rowY, EDIT_WIDTH, ROW_HEIGHT, H_EDIT, index);
        actionX += EDIT_WIDTH + 4;
        int posterCount = ClientPosters.forDisruption(entry.id()).size();
        AddonUi.inlineButton(context, textRenderer,
                Text.translatable("gui.station_announcer.disruptions.posters").getString()
                        + (posterCount > 0 ? " " + posterCount : ""),
                actionX, actionY, POSTERS_WIDTH, 14, mouseX, mouseY, posterCount > 0 ? FlatUi.TEXT : FlatUi.TEXT_DIM);
        hit(actionX, rowY, POSTERS_WIDTH, ROW_HEIGHT, H_POSTERS, index);
        actionX += POSTERS_WIDTH + 4;
        AddonUi.inlineButton(context, textRenderer, "x",
                actionX, actionY, DELETE_WIDTH, 14, mouseX, mouseY, FlatUi.DANGER);
        hit(actionX, rowY, DELETE_WIDTH, ROW_HEIGHT, H_DELETE, index);
    }

    /** One affected line as it appears on a row. */
    private record LineChip(String label, int color) {
    }

    /**
     * The affected lines, collapsed to one chip per LINE (colour + the name before
     * {@code ||}) so a disruption covering both directions shows a single chip —
     * the same grouping rule {@link LinePicker} uses.
     */
    private static List<LineChip> lineChips(ClientDisruptions.Entry entry) {
        List<LineChip> chips = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (long routeId : entry.routeIds()) {
            Route route = findRoute(routeId);
            if (route == null) {
                if (seen.add("#" + routeId)) {
                    chips.add(new LineChip("#" + routeId, 0xFF4A4A55));
                }
                continue;
            }
            String[] split = AddonUi.splitLineAndDirection(route.getName());
            int color = 0xFF000000 | route.getColor();
            String label = split[0].isEmpty() ? "#" + routeId : split[0];
            if (seen.add(color + " " + label)) {
                chips.add(new LineChip(label, color));
            }
        }
        return chips;
    }

    /** "starts in 12 min" / "ends in 45 min" / "" when the disruption has no window. */
    private static String window(ClientDisruptions.Entry entry, long now) {
        if (entry.startMillis() > now) {
            return Text.translatable("gui.station_announcer.disruptions.window_starts",
                    Math.max(1, (entry.startMillis() - now) / 60_000L)).getString();
        }
        if (entry.endMillis() > now) {
            return Text.translatable("gui.station_announcer.disruptions.window_ends",
                    Math.max(1, (entry.endMillis() - now) / 60_000L)).getString();
        }
        return "";
    }

    static Route findRoute(long routeId) {
        try {
            for (Route route : MinecraftClientData.getDashboardInstance().routes) {
                if (route.getId() == routeId) {
                    return route;
                }
            }
        } catch (Exception ignored) {
            // dashboard data mid-sync
        }
        return null;
    }

    static int severityColor(int severity) {
        return switch (severity) {
            case 3 -> SEVERE;
            case 2 -> MAJOR;
            case 1 -> MINOR;
            default -> INFO;
        };
    }

    static String severityKey(int severity) {
        return switch (severity) {
            case 3 -> "gui.station_announcer.disruptions.severity.severe";
            case 2 -> "gui.station_announcer.disruptions.severity.major";
            case 1 -> "gui.station_announcer.disruptions.severity.minor";
            default -> "gui.station_announcer.disruptions.severity.info";
        };
    }

    // ------------------------------------------------------------- packets

    /** Same upsert packet the editor sends, with only {@code active} flipped. */
    private static void sendToggle(ClientDisruptions.Entry entry) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(false); // upsert
        buf.writeLong(entry.id());
        buf.writeVarInt(entry.severity());
        buf.writeBoolean(!entry.active());
        buf.writeLong(entry.startMillis());
        buf.writeLong(entry.endMillis());
        buf.writeString(entry.message(), DisruptionNetworking.MAX_MESSAGE_LENGTH);
        int count = Math.min(entry.routeIds().size(), DisruptionNetworking.MAX_ROUTES);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            buf.writeLong(entry.routeIds().get(i));
        }
        ClientPlayNetworking.send(DisruptionNetworking.UPDATE_DISRUPTION_C2S, buf);
    }

    private static void sendDelete(long id) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(true); // delete
        buf.writeLong(id);
        buf.writeVarInt(0);
        buf.writeBoolean(false);
        buf.writeLong(0);
        buf.writeLong(0);
        buf.writeString("", DisruptionNetworking.MAX_MESSAGE_LENGTH);
        buf.writeVarInt(0);
        ClientPlayNetworking.send(DisruptionNetworking.UPDATE_DISRUPTION_C2S, buf);
    }
}
