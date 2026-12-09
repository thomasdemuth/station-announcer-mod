package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.mtr.MtrPids;
import com.stationannouncer.mtr.PidsBlockEntity;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Config screen for the PIDS NYC Hanging Mini (right-click without a brush).
 *
 * <p>Beyond the "Next train" toggle, the timing window is adjustable — how
 * long before arrival the sign lights and how long after it stays lit — and
 * each track the sign watches can override its arrow. LEFT/RIGHT overrides
 * are AS SEEN FROM THE BLOCK'S FRONT FACE; the renderer mirrors them on the
 * back face, so one setting points both faces at the same physical track.
 * Auto keeps the computed bearing toward the platform, which is right whenever
 * the sign isn't tucked somewhere the crow-flies direction misleads (the far
 * side of a mezzanine wall, the top of a stair).</p>
 */
@Environment(EnvType.CLIENT)
public class MiniPidsScreen extends FlatFormScreen {
    private static final int[] ARROWS = {PidsBlockEntity.ARROW_AUTO, PidsBlockEntity.ARROW_LEFT,
            PidsBlockEntity.ARROW_RIGHT, PidsBlockEntity.ARROW_DOWN};
    private static final int H_NEXT = 1;
    private static final int H_ARROW = 2;
    private static final int S_ON = 1;
    private static final int S_OFF = 2;

    /** The auto-detection radius the renderer itself uses when no platforms are picked. */
    private static final int AUTO_PLATFORM_RADIUS = 5;

    private final PidsBlockEntity pids;
    private boolean nextTrainMode;
    private int onSeconds;
    private int offSeconds;

    /** One row per watched track, insertion-ordered like the sign's own list. */
    private final Map<Long, Integer> arrows = new LinkedHashMap<>();
    private final List<Long> platforms = new ArrayList<>();

    public MiniPidsScreen(PidsBlockEntity pids) {
        super(Text.translatable("gui.station_announcer.mini.title"), 256);
        this.pids = pids;
        this.nextTrainMode = pids.isNextTrainMode();
        this.onSeconds = pids.getNextTrainOnSeconds();
        this.offSeconds = pids.getNextTrainOffSeconds();

        // The tracks this sign actually watches: its configured platforms, or
        // the same nearby sweep the renderer falls back to. Existing overrides
        // are listed even if their platform is not currently found — a sign
        // keeps its setting through an MTR data hiccup instead of dropping it.
        pids.getPlatformIds().forEach((long id) -> {
            if (!platforms.contains(id)) {
                platforms.add(id);
            }
        });
        if (platforms.isEmpty()) {
            try {
                org.mtr.mod.InitClient.findClosePlatform(
                        new org.mtr.mapping.holder.BlockPos(pids.getPos()), AUTO_PLATFORM_RADIUS,
                        platform -> {
                            if (!platforms.contains(platform.getId())) {
                                platforms.add(platform.getId());
                            }
                        });
            } catch (Exception ignored) {
                // MTR data mid-sync — the list just comes back short
            }
        }
        pids.getNextTrainArrows().forEach((id, dir) -> {
            if (!platforms.contains(id)) {
                platforms.add(id);
            }
            arrows.put(id, dir);
        });
    }

    // ------------------------------------------------------------------ layout

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        toggle(c, mx, my, Text.translatable("gui.station_announcer.next_train").getString(), nextTrainMode, x, y, w, H_NEXT, 0);
        y += ROW;
        sliderRow(c, mx, my, S_ON, Text.translatable("gui.station_announcer.next_train.on", onSeconds), 50,
                onSeconds, PidsBlockEntity.MIN_ON_SECONDS, PidsBlockEntity.MAX_ON_SECONDS, x, y, w);
        y += ROW;
        sliderRow(c, mx, my, S_OFF, Text.translatable("gui.station_announcer.next_train.off", offSeconds), 50,
                offSeconds, 0, PidsBlockEntity.MAX_OFF_SECONDS, x, y, w);
        y += ROW;

        if (!platforms.isEmpty()) {
            y += 3;
            y = caption(c, Text.translatable("gui.station_announcer.next_train.arrows").getString(), x, y);
            for (int i = 0; i < platforms.size(); i++) {
                long platformId = platforms.get(i);
                if (cycle(c, mx, my, platformLabel(platformId),
                        arrowLabel(arrows.getOrDefault(platformId, PidsBlockEntity.ARROW_AUTO)).getString(),
                        x, y, w, true, H_ARROW, i)) {
                    tip(Text.translatable("gui.station_announcer.next_train.arrow.tip"));
                }
                y += ROW;
            }
        }
        return y;
    }

    private static Text arrowLabel(int value) {
        return switch (value) {
            case PidsBlockEntity.ARROW_LEFT -> Text.translatable("gui.station_announcer.next_train.arrow.left");
            case PidsBlockEntity.ARROW_RIGHT -> Text.translatable("gui.station_announcer.next_train.arrow.right");
            case PidsBlockEntity.ARROW_DOWN -> Text.translatable("gui.station_announcer.next_train.arrow.down");
            default -> Text.translatable("gui.station_announcer.next_train.arrow.auto");
        };
    }

    /** "Platform 1", or the raw id when MTR has not synced that platform yet. */
    private static String platformLabel(long platformId) {
        try {
            org.mtr.core.data.Platform platform =
                    org.mtr.mod.client.MinecraftClientData.getInstance().platformIdMap.get(platformId);
            if (platform != null) {
                String name = RailroadRouteData.firstLang(platform.getName());
                if (!name.isEmpty()) {
                    return name;
                }
            }
        } catch (Exception ignored) {
            // MTR data mid-sync
        }
        return "#" + platformId;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_NEXT) {
            nextTrainMode = !nextTrainMode;
        } else if (id == H_ARROW && arg < platforms.size()) {
            long platformId = platforms.get(arg);
            int current = arrows.getOrDefault(platformId, PidsBlockEntity.ARROW_AUTO);
            int index = 0;
            for (int i = 0; i < ARROWS.length; i++) {
                if (ARROWS[i] == current) {
                    index = i;
                }
            }
            arrows.put(platformId, ARROWS[(index + 1) % ARROWS.length]);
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
        StringBuilder out = new StringBuilder().append(nextTrainMode).append('|').append(onSeconds).append('|').append(offSeconds);
        arrows.forEach((id, dir) -> {
            if (dir != PidsBlockEntity.ARROW_AUTO) {
                out.append('|').append(id).append('=').append(dir);
            }
        });
        return out.toString();
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBlockPos(pids.getPos());
        buf.writeBoolean(nextTrainMode);
        buf.writeVarInt(onSeconds);
        buf.writeVarInt(offSeconds);
        // AUTO entries are not sent: absent = auto, and the server replaces
        // the stored map wholesale.
        List<Map.Entry<Long, Integer>> overrides = arrows.entrySet().stream()
                .filter(entry -> entry.getValue() != PidsBlockEntity.ARROW_AUTO)
                .limit(PidsBlockEntity.MAX_ARROW_OVERRIDES)
                .toList();
        buf.writeVarInt(overrides.size());
        for (Map.Entry<Long, Integer> entry : overrides) {
            buf.writeLong(entry.getKey());
            buf.writeByte(entry.getValue());
        }
        ClientPlayNetworking.send(MtrPids.UPDATE_MINI_C2S, buf);
        return true;
    }
}
