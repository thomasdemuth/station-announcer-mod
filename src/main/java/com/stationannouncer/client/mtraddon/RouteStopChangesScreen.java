package com.stationannouncer.client.mtraddon;

import com.stationannouncer.StationAnnouncer;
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
import org.mtr.core.data.Depot;
import org.mtr.core.data.Platform;
import org.mtr.core.data.Route;
import org.mtr.core.data.RoutePlatformData;
import org.mtr.core.operation.DepotOperationByIds;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.mtr.libraries.it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.mtr.mod.InitClient;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.packet.PacketDepotGenerate;
import java.util.ArrayList;
import java.util.List;

/**
 * One line's temporary stop changes: per stop, "skip this stop" (trains run
 * through without stopping) and "add a stop after this one".
 *
 * <p>Both are runtime overlays on the depot's generation input — the saved route
 * is never edited — and, exactly like per-route dwell and platform groups, they
 * reach the trains at the NEXT depot path generation. The hint line says so and
 * the button at the bottom fires MTR's own {@code PacketDepotGenerate} for the
 * depots running this line, the same packet the dashboard's refresh sends.</p>
 */
@Environment(EnvType.CLIENT)
public class RouteStopChangesScreen extends FlatFormScreen {
    private static final int PANEL_WIDTH = 380;
    private static final int ROW_HEIGHT = 26;
    private static final int GAP = 4;
    private static final int BUTTON_WIDTH = 54;
    private static final int MAX_DURATION_MINUTES = 1440;
    private static final int SKIPPED = 0xFFFF5555;
    private static final int ADDED = 0xFF66DD88;
    private static final int H_SKIP = 1;
    private static final int H_ADD = 2;
    private static final int H_REGENERATE = 3;
    private static final int S_DURATION = 1;

    private record Row(int stopIndex, String label, long platformId) {
    }

    private final Route route;
    private final String routeName;
    private final Screen parent;
    private final List<Row> rows = new ArrayList<>();

    private int durationMinutes;
    private boolean regenerateSent;

    public RouteStopChangesScreen(Route route, String routeName, Screen parent) {
        super(Text.literal(routeName), PANEL_WIDTH + 16);
        this.route = route;
        this.routeName = routeName;
        this.parent = parent;
        ObjectArrayList<RoutePlatformData> routePlatforms = route.getRoutePlatforms();
        for (int i = 0; i < routePlatforms.size(); i++) {
            Platform platform = routePlatforms.get(i).platform;
            rows.add(new Row(i, platformLabel(platform), platform == null ? 0 : platform.getId()));
        }
    }

    /** "Station - Platform", falling back to the raw platform name. */
    static String platformLabel(Platform platform) {
        if (platform == null) {
            return "?";
        }
        String stationName = platform.area == null ? "" : PlatformSettingsScreen.firstLang(platform.area.getName());
        String platformName = PlatformSettingsScreen.firstLang(platform.getName());
        if (stationName.isEmpty()) {
            return platformName.isEmpty() ? "#" + platform.getId() : platformName;
        }
        return platformName.isEmpty() ? stationName : stationName + " - " + platformName;
    }

    @Override
    protected String subtitle() {
        return Text.translatable("gui.station_announcer.stop_changes.route_title").getString();
    }

    @Override
    protected boolean hasCancel() {
        return false; // every change is sent as it is clicked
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
        if (id == H_REGENERATE) {
            requestRegeneration();
            return;
        }
        if (arg < 0 || arg >= rows.size()) {
            return;
        }
        Row row = rows.get(arg);
        if (id == H_SKIP) {
            boolean skipped = ClientStopChanges.isDisabled(route.getId(), row.stopIndex());
            sendStopChange(route.getId(), row.stopIndex(), 0, skipped, 0, durationMinutes);
        } else if (id == H_ADD) {
            long[] added = ClientStopChanges.addedAfter(route.getId(), row.stopIndex());
            if (added != null) {
                sendStopChange(route.getId(), row.stopIndex(), 1, true, 0, 0);
            } else if (client != null) {
                client.setScreen(new AddedStopPickerScreen(route, row.stopIndex(),
                        row.platformId(), durationMinutes, this));
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_DURATION) {
            durationMinutes = value;
        }
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }

    @Override
    protected void footer(DrawContext context, int mouseX, int mouseY, int x, int y, int w) {
        String label = Text.translatable("gui.station_announcer.stop_changes.regenerate").getString();
        int bw = Math.min(w, textWidth(label) + 12);
        button(context, mouseX, mouseY, trim(label, bw - 6), x, y, bw, 16, FlatUi.ButtonStyle.FLAT,
                !regenerateSent, H_REGENERATE, 0);
    }

    @Override
    protected int body(DrawContext context, int mouseX, int mouseY, int x, int y, int w) {
        slider(context, mouseX, mouseY, S_DURATION, "", 0, durationMinutes, 0, MAX_DURATION_MINUTES,
                (durationMinutes == 0
                        ? Text.translatable("gui.station_announcer.stop_changes.duration_off")
                        : Text.translatable("gui.station_announcer.stop_changes.duration", durationMinutes)).getString(),
                x, y, w);
        y += ROW;

        long now = System.currentTimeMillis();
        int textLimit = w - BUTTON_WIDTH * 2 - GAP * 2 - 2;
        for (int i = 0; i < rows.size(); i++) {
            if (y + ROW_HEIGHT >= 0 && y <= height) {
                Row row = rows.get(i);
                if (FlatUi.inside(mouseX, mouseY, x, y, w, ROW_HEIGHT)) {
                    FlatUi.rect(context, x, y, w, ROW_HEIGHT - 1, FlatUi.HOVER);
                }
                FlatUi.rect(context, x, y + ROW_HEIGHT - 1, w, 1, FlatUi.BORDER);
                boolean skipped = ClientStopChanges.isDisabled(route.getId(), row.stopIndex());
                long[] added = ClientStopChanges.addedAfter(route.getId(), row.stopIndex());
                String name = (row.stopIndex() + 1) + ". " + row.label();
                context.drawText(textRenderer, textRenderer.trimToWidth(name, textLimit),
                        x + 2, y + 3, skipped ? SKIPPED : FlatUi.TEXT, false);

                String subtitle;
                int color = FlatUi.TEXT_DIM;
                if (skipped) {
                    long expiry = ClientStopChanges.disabledExpiry(route.getId(), row.stopIndex());
                    subtitle = Text.translatable("gui.station_announcer.stop_changes.skipped").getString()
                            + remaining(expiry, now);
                    color = SKIPPED;
                } else if (added != null) {
                    subtitle = Text.translatable("gui.station_announcer.stop_changes.adds",
                            platformLabel(findPlatform(added[0]))).getString()
                            + remaining(added.length > 1 ? added[1] : 0, now);
                    color = ADDED;
                } else {
                    subtitle = "";
                }
                if (added != null && skipped) {
                    subtitle = subtitle + " / " + Text.translatable("gui.station_announcer.stop_changes.adds",
                            platformLabel(findPlatform(added[0]))).getString();
                }
                if (!subtitle.isEmpty()) {
                    context.drawText(textRenderer, textRenderer.trimToWidth(subtitle, textLimit),
                            x + 2, y + 14, color, false);
                }

                button(context, mouseX, mouseY,
                        Text.translatable(skipped
                                ? "gui.station_announcer.stop_changes.restore"
                                : "gui.station_announcer.stop_changes.skip").getString(),
                        x + w - BUTTON_WIDTH * 2 - GAP, y + 4, BUTTON_WIDTH, 17,
                        skipped ? FlatUi.ButtonStyle.DANGER : FlatUi.ButtonStyle.FLAT, true, H_SKIP, i);
                button(context, mouseX, mouseY,
                        Text.translatable(added != null
                                ? "gui.station_announcer.stop_changes.remove_add"
                                : "gui.station_announcer.stop_changes.add").getString(),
                        x + w - BUTTON_WIDTH, y + 4, BUTTON_WIDTH, 17, FlatUi.ButtonStyle.FLAT, true, H_ADD, i);
            }
            y += ROW_HEIGHT;
        }
        y += 2;
        y = note(context, Text.translatable("gui.station_announcer.stop_changes.hint_generate"), x, y, w, FlatUi.TEXT_FAINT);
        return note(context, Text.translatable("gui.station_announcer.stop_changes.hint_track"), x, y, w, FlatUi.TEXT_FAINT);
    }

    private static String remaining(long expiry, long now) {
        if (expiry <= 0) {
            return "";
        }
        long minutes = Math.max(0, (expiry - now) / 60_000L);
        return " (" + Text.translatable("gui.station_announcer.stop_changes.remaining", minutes).getString() + ")";
    }

    static Platform findPlatform(long platformId) {
        return MinecraftClientData.getDashboardInstance().platformIdMap.get(platformId);
    }

    /** Shared by this screen and the added-stop picker. */
    static void sendStopChange(long routeId, int stopIndex, int kind, boolean clear,
                               long platformId, int durationMinutes) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeLong(routeId);
        buf.writeVarInt(stopIndex);
        buf.writeByte(kind);
        buf.writeBoolean(clear);
        buf.writeLong(platformId);
        buf.writeVarInt(Math.max(0, durationMinutes));
        ClientPlayNetworking.send(DisruptionNetworking.UPDATE_STOP_CHANGE_C2S, buf);
    }

    /** Same regeneration request the per-route dwell screen sends. */
    private void requestRegeneration() {
        try {
            LongOpenHashSet depotIds = new LongOpenHashSet();
            DepotOperationByIds operation = new DepotOperationByIds();
            for (Depot depot : route.depots) {
                if (depot != null && depotIds.add(depot.getId())) {
                    operation.addDepotId(depot.getId());
                }
            }
            if (depotIds.isEmpty()) {
                return;
            }
            InitClient.REGISTRY_CLIENT.sendPacketToServer(new PacketDepotGenerate(operation));
            regenerateSent = true;
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not request depot regeneration", e);
        }
    }
}
