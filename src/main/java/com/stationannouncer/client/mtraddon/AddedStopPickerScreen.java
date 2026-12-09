package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.FlatFormScreen;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Position;
import org.mtr.core.data.Route;
import org.mtr.mod.client.MinecraftClientData;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Picks the platform a temporary extra stop uses. The shared
 * {@code PlatformPicker} is scoped to one station (or a 16-block radius), which is
 * right for hold rules and platform groups but wrong here — the new stop is by
 * definition at a DIFFERENT station along the line. So this list covers every
 * platform the client knows, ordered by distance from the stop it will follow, and
 * capped so a huge network still renders instantly. The nearest candidates are the
 * plausible ones, which puts the platform you want at the top.
 *
 * <p>The choice is only a proposal: the server refuses it (with an action-bar
 * reason) unless the platform actually lies on the line's existing track path.</p>
 */
@Environment(EnvType.CLIENT)
public class AddedStopPickerScreen extends FlatFormScreen {
    private static final int PANEL_WIDTH = 380;
    private static final int ROW_HEIGHT = 18;
    private static final int MAX_OPTIONS = 200;
    private static final int H_OPTION = 1;

    private record Option(long platformId, String label, int distance) {
    }

    private final Route route;
    private final int afterStopIndex;
    private final int durationMinutes;
    private final Screen parent;
    private final List<Option> options = new ArrayList<>();

    private long selected;
    public AddedStopPickerScreen(Route route, int afterStopIndex, long anchorPlatformId,
                                 int durationMinutes, Screen parent) {
        super(Text.translatable("gui.station_announcer.stop_changes.pick_title"), PANEL_WIDTH + 16);
        this.route = route;
        this.afterStopIndex = afterStopIndex;
        this.durationMinutes = durationMinutes;
        this.parent = parent;

        Platform anchor = RouteStopChangesScreen.findPlatform(anchorPlatformId);
        Position origin = anchor == null ? null : safeMid(anchor);
        for (Platform platform : MinecraftClientData.getDashboardInstance().platforms) {
            if (platform == null || platform.getId() == anchorPlatformId) {
                continue;
            }
            options.add(new Option(platform.getId(), RouteStopChangesScreen.platformLabel(platform),
                    distance(origin, platform)));
        }
        options.sort(Comparator.<Option>comparingInt(Option::distance).thenComparing(Option::label));
        if (options.size() > MAX_OPTIONS) {
            options.subList(MAX_OPTIONS, options.size()).clear();
        }
    }

    private static Position safeMid(Platform platform) {
        try {
            return platform.getMidPosition();
        } catch (Exception e) {
            return null;
        }
    }

    private static int distance(Position origin, Platform platform) {
        Position mid = safeMid(platform);
        if (origin == null || mid == null) {
            return Integer.MAX_VALUE;
        }
        double dx = mid.getX() - origin.getX();
        double dy = mid.getY() - origin.getY();
        double dz = mid.getZ() - origin.getZ();
        return (int) Math.round(Math.sqrt(dx * dx + dy * dy + dz * dz));
    }

    @Override
    protected String state() {
        return String.valueOf(selected);
    }

    /** Proposes the picked platform (nothing picked = nothing sent). */
    @Override
    protected boolean save() {
        if (selected != 0) {
            RouteStopChangesScreen.sendStopChange(route.getId(), afterStopIndex, 1, false,
                    selected, durationMinutes);
        }
        return true;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_OPTION && arg >= 0 && arg < options.size()) {
            long picked = options.get(arg).platformId();
            selected = selected == picked ? 0 : picked;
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
        y = note(context, Text.translatable("gui.station_announcer.stop_changes.hint_pick"), x, y, w, FlatUi.TEXT_FAINT) + 1;
        if (options.isEmpty()) {
            context.drawText(textRenderer,
                    Text.translatable("gui.station_announcer.stop_changes.no_platforms"),
                    x + 4, y + 5, FlatUi.TEXT_DIM, false);
            return y + ROW_HEIGHT;
        }
        for (int i = 0; i < options.size(); i++) {
            if (y + ROW_HEIGHT >= 0 && y <= height) {
                Option option = options.get(i);
                boolean isSelected = option.platformId() == selected;
                if (isSelected) {
                    FlatUi.rect(context, x, y, w, ROW_HEIGHT, FlatUi.SELECTED);
                    FlatUi.rect(context, x, y, 2, ROW_HEIGHT, FlatUi.ACCENT);
                } else if (FlatUi.inside(mouseX, mouseY, x, y, w, ROW_HEIGHT)) {
                    FlatUi.rect(context, x, y, w, ROW_HEIGHT, FlatUi.HOVER);
                }
                context.drawText(textRenderer, textRenderer.trimToWidth(option.label(), w - 70),
                        x + 6, y + 5, FlatUi.TEXT, false);
                if (option.distance() != Integer.MAX_VALUE) {
                    context.drawText(textRenderer,
                            Text.translatable("gui.station_announcer.stop_changes.distance", option.distance()),
                            x + w - 62, y + 5, FlatUi.TEXT_DIM, false);
                }
                hit(x, y, w, ROW_HEIGHT, H_OPTION, i);
            }
            y += ROW_HEIGHT;
        }
        return y;
    }
}
