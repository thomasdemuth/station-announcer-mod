package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.mtraddon.AddonNetworking;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Step-free accessibility editor for one station, opened from the
 * "Accessibility…" button on MTR's Edit Station screen (beside the zone
 * fields). One master toggle marks the station step-free; the per-platform
 * toggles narrow it to specific platforms — with NONE ticked, every platform
 * counts as step-free (the hint says so). Saving sends the whole selection to
 * the server (op-gated there), which syncs every client and the dispatch map.
 */
@Environment(EnvType.CLIENT)
public class StationAccessibilityScreen extends FlatFormScreen {
    private static final int H_MASTER = 1;
    private static final int H_PLATFORM = 2;

    /** name+id pairs, gathered by the caller from the station's saved rails. */
    public record PlatformEntry(long id, String name) {
    }

    private final long stationId;
    private final String stationName;
    private final List<PlatformEntry> platforms;
    private final Screen parent;

    private boolean accessible;
    private final Set<Long> selected = new LinkedHashSet<>();

    public StationAccessibilityScreen(long stationId, String stationName,
                                      List<PlatformEntry> platforms, Screen parent) {
        super(Text.translatable("gui.station_announcer.accessibility.title"), 316);
        this.stationId = stationId;
        this.stationName = stationName;
        this.platforms = platforms;
        this.parent = parent;
        this.accessible = ClientAccessibility.isAccessibleStation(stationId);
        long[] configured = ClientAccessibility.platforms(stationId);
        if (configured != null) {
            for (long platform : configured) {
                selected.add(platform);
            }
        }
    }

    @Override
    protected String subtitle() {
        return stationName;
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        cycle(c, mx, my, "", Text.translatable(accessible
                ? "gui.station_announcer.accessibility.station_on"
                : "gui.station_announcer.accessibility.station_off").getString(), x, y, w, true, H_MASTER, 0);
        y += ROW + 2;
        if (!accessible) {
            return y;
        }
        y = note(c, Text.translatable(selected.isEmpty()
                ? "gui.station_announcer.accessibility.hint_all"
                : "gui.station_announcer.accessibility.hint_some", selected.size()), x, y, w, 0xFF8FA3C4);
        if (platforms.isEmpty()) {
            return note(c, Text.translatable("gui.station_announcer.accessibility.no_platforms"), x, y, w, 0xFF8FA3C4);
        }
        for (int i = 0; i < platforms.size(); i++) {
            PlatformEntry entry = platforms.get(i);
            boolean ticked = selected.contains(entry.id());
            toggle(c, mx, my, (ticked ? "♿ " : "") + entry.name(), ticked, x, y, w, H_PLATFORM, i);
            y += ROW - 2;
        }
        return y;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_MASTER) {
            accessible = !accessible;
        } else if (id == H_PLATFORM && arg >= 0 && arg < platforms.size()) {
            long platform = platforms.get(arg).id();
            if (!selected.remove(platform)) {
                selected.add(platform);
            }
        }
    }

    @Override
    protected String state() {
        return accessible + " " + new java.util.TreeSet<>(selected);
    }

    @Override
    protected boolean save() {
        // Ticking every platform is the same as ticking none — normalize to the
        // compact "all platforms" form so the icon logic stays simple everywhere.
        Set<Long> toSend = new LinkedHashSet<>(selected);
        toSend.removeIf(id -> platforms.stream().noneMatch(entry -> entry.id() == id));
        if (toSend.size() == platforms.size()) {
            toSend.clear();
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeLong(stationId);
        buf.writeBoolean(accessible);
        buf.writeVarInt(Math.min(toSend.size(), AddonNetworking.MAX_ACCESSIBLE_PLATFORMS));
        int written = 0;
        for (long id : toSend) {
            if (written++ >= AddonNetworking.MAX_ACCESSIBLE_PLATFORMS) {
                break;
            }
            buf.writeLong(id);
        }
        ClientPlayNetworking.send(AddonNetworking.UPDATE_ACCESSIBILITY_C2S, buf);
        return true;
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
