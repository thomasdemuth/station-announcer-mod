package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.FlatFormScreen;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import org.mtr.core.data.Depot;
import org.mtr.core.data.Route;
import org.mtr.mod.client.MinecraftClientData;
import java.util.ArrayList;
import java.util.List;

/**
 * Picks the line whose temporary stop changes you want to manage. Every route
 * carries a marker when it has an active change, plus the last path-generation
 * status of the depots that run it — a temporary change only reaches the trains
 * when the depot regenerates, and a skip whose neighbours cannot be joined by
 * track shows up there as MTR's own {@code PATH_NOT_FOUND}.
 */
@Environment(EnvType.CLIENT)
public class StopChangeRoutesScreen extends FlatFormScreen {
    private static final int PANEL_WIDTH = 380;
    private static final int ROW_HEIGHT = 26;
    private static final int GAP = 4;
    private static final int EDIT_WIDTH = 60;
    private static final int MAX_ROWS_TOTAL = 512;
    private static final int MARKER = 0xFFFFAA33;
    private static final int BAD = 0xFFFF5555;
    private static final int H_EDIT = 1;

    private record Row(Route route, String name, int stops) {
    }

    private final Screen parent;
    private final List<Row> rows = new ArrayList<>();
    public StopChangeRoutesScreen(Screen parent) {
        super(Text.translatable("gui.station_announcer.stop_changes.title"), PANEL_WIDTH + 16);
        this.parent = parent;
        for (Route route : MinecraftClientData.getDashboardInstance().routes) {
            if (rows.size() >= MAX_ROWS_TOTAL) {
                break;
            }
            // MTR packs the direction into the name after a DOUBLE pipe
            // ("Line 1||Northbound"); show both parts so sub-routes are tellable apart.
            String[] split = AddonUi.splitLineAndDirection(route.getName());
            String label = split[1].isEmpty() ? split[0] : split[0] + " - " + split[1];
            rows.add(new Row(route, label.isEmpty() ? "#" + route.getId() : label,
                    route.getRoutePlatforms().size()));
        }
        // Lines that already carry a change float to the top, then alphabetical.
        rows.sort((a, b) -> {
            boolean aChanged = ClientStopChanges.hasChanges(a.route().getId());
            boolean bChanged = ClientStopChanges.hasChanges(b.route().getId());
            if (aChanged != bChanged) {
                return aChanged ? -1 : 1;
            }
            return a.name().compareToIgnoreCase(b.name());
        });
    }

    @Override
    protected boolean hasCancel() {
        return false; // a chooser: nothing to discard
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
        if (id == H_EDIT && arg >= 0 && arg < rows.size() && client != null) {
            Row row = rows.get(arg);
            client.setScreen(new RouteStopChangesScreen(row.route(), row.name(), this));
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }

    @Override
    protected int body(DrawContext context, int mouseX, int mouseY, int x, int y, int w) {
        y = note(context, Text.translatable("gui.station_announcer.stop_changes.hint_marker"), x, y, w, MARKER) + 1;
        int textLimit = w - EDIT_WIDTH - GAP - 2;
        String edit = Text.translatable("gui.station_announcer.stop_changes.edit").getString();
        for (int i = 0; i < rows.size(); i++) {
            if (y + ROW_HEIGHT >= 0 && y <= height) {
                Row row = rows.get(i);
                if (FlatUi.inside(mouseX, mouseY, x, y, w, ROW_HEIGHT)) {
                    FlatUi.rect(context, x, y, w, ROW_HEIGHT - 1, FlatUi.HOVER);
                }
                FlatUi.rect(context, x, y + ROW_HEIGHT - 1, w, 1, FlatUi.BORDER);
                boolean changed = ClientStopChanges.hasChanges(row.route().getId());
                String name = (changed ? "* " : "") + row.name();
                context.drawText(textRenderer, textRenderer.trimToWidth(name, textLimit),
                        x + 2, y + 3, 0xFF000000 | row.route().getColor(), false);
                String status = generationStatus(row.route());
                String subtitle = Text.translatable("gui.station_announcer.stop_changes.stops", row.stops()).getString()
                        + (changed ? " - " + Text.translatable("gui.station_announcer.stop_changes.has_changes").getString() : "")
                        + (status.isEmpty() ? "" : " - " + status);
                context.drawText(textRenderer, textRenderer.trimToWidth(subtitle, textLimit),
                        x + 2, y + 14, status.isEmpty() ? FlatUi.TEXT_DIM : BAD, false);
                // The whole row opens the line; the button is the visible affordance.
                hit(x, y, w, ROW_HEIGHT, H_EDIT, i);
                button(context, mouseX, mouseY, edit, x + w - EDIT_WIDTH, y + 4, EDIT_WIDTH, 17,
                        FlatUi.ButtonStyle.FLAT, true, H_EDIT, i);
            }
            y += ROW_HEIGHT;
        }
        return y;
    }

    /** Non-empty only when a depot running this line failed its last generation. */
    private static String generationStatus(Route route) {
        try {
            for (Depot depot : route.depots) {
                if (depot != null && depot.getLastGeneratedStatus() == Depot.GeneratedStatus.PATH_NOT_FOUND) {
                    return Text.translatable("gui.station_announcer.stop_changes.path_not_found").getString();
                }
            }
        } catch (Exception ignored) {
            // dashboard data mid-sync — the marker is informational only
        }
        return "";
    }
}
