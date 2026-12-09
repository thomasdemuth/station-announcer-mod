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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Creates or edits one service disruption, as labelled sections on the flat
 * form ({@link FlatFormScreen}, no vanilla widgets):
 *
 * <ol>
 *   <li><b>Affected lines</b> — the collapsible {@link LinePicker} inline (no
 *       separate screen to bounce through), with an expand/collapse-all control on
 *       the caption row and a live "n routes on m lines" hint underneath;</li>
 *   <li><b>Message</b> — a full-width field with the three templates as obvious
 *       buttons directly beneath it;</li>
 *   <li><b>Severity</b> — four clickable badges in their real board colours, so the
 *       choice is visible rather than hidden behind a cycling button, with the
 *       Active toggle beside them;</li>
 *   <li><b>Schedule</b> — start delay and duration sliders.</li>
 * </ol>
 *
 * <p>Presentation only: the C2S packet, its field order and every server-side rule
 * are unchanged. The picker shrinks ({@code fitTo}) on a short window and the
 * form scrolls when even that is not enough.</p>
 */
@Environment(EnvType.CLIENT)
public class DisruptionEditScreen extends FlatFormScreen {
    private static final int PANEL_WIDTH = 360;
    private static final int SMALL_HEIGHT = 16;
    private static final int MAX_START_MINUTES = 240;
    private static final int MAX_DURATION_MINUTES = 1440;
    private static final int EXPANDER_WIDTH = 58;

    private static final int H_EXPAND = 1;
    private static final int H_TEMPLATE = 2;
    private static final int H_SEVERITY = 3;
    private static final int H_ACTIVE = 4;
    private static final int S_START = 1;
    private static final int S_DURATION = 2;

    private static final String[] TEMPLATES = {
            "gui.station_announcer.disruptions.template.delays",
            "gui.station_announcer.disruptions.template.suspended",
            "gui.station_announcer.disruptions.template.planned"};

    private final Screen parent;
    private final long id;
    private final Set<Long> routeIds = new LinkedHashSet<>();
    private final LinePicker picker;

    private FlatUi.TextBox messageBox;
    private final String initialMessage;
    private int severity;
    private boolean active;
    private int startInMinutes;
    private int durationMinutes;

    public DisruptionEditScreen(ClientDisruptions.Entry existing, Screen parent) {
        super(Text.translatable(existing == null
                ? "gui.station_announcer.disruptions.new_title"
                : "gui.station_announcer.disruptions.edit_title"), PANEL_WIDTH + 16);
        this.parent = parent;
        long now = System.currentTimeMillis();
        if (existing == null) {
            this.id = 0;
            this.initialMessage = "";
            this.severity = 1; // MINOR — the everyday case
            this.active = true;
            this.startInMinutes = 0;
            this.durationMinutes = 0;
        } else {
            this.id = existing.id();
            this.initialMessage = existing.message();
            this.severity = existing.severity();
            this.active = existing.active();
            this.startInMinutes = existing.startMillis() > now
                    ? (int) Math.min(MAX_START_MINUTES, (existing.startMillis() - now) / 60_000L) : 0;
            this.durationMinutes = existing.endMillis() > now
                    ? (int) Math.max(1, Math.min(MAX_DURATION_MINUTES, (existing.endMillis() - now) / 60_000L)) : 0;
            routeIds.addAll(existing.routeIds());
        }
        this.picker = new LinePicker(routeIds, PANEL_WIDTH);
    }

    @Override
    protected void setup() {
        messageBox = new FlatUi.TextBox(textRenderer, DisruptionNetworking.MAX_MESSAGE_LENGTH, false);
        messageBox.load(initialMessage);
    }

    private String message() {
        return messageBox == null ? initialMessage.trim() : messageBox.getText().trim();
    }

    /** The fields Done sends (times as the sliders' minutes, routes as a set). */
    @Override
    protected String state() {
        return message() + "|" + severity + "|" + active + "|" + startInMinutes + "|" + durationMinutes
                + "|" + new java.util.TreeSet<>(routeIds);
    }

    @Override
    public boolean hasUnsavedChanges() {
        // Done sends nothing while the message is blank, so there is nothing to save either.
        return !message().isBlank() && super.hasUnsavedChanges();
    }

    // -------------------------------------------------------------- drawing

    @Override
    protected int body(DrawContext context, int mouseX, int mouseY, int x, int y, int w) {
        // Everything except the picker is fixed; the picker absorbs a short window.
        int fixed = 12 + 11 + 12 + 19 + SMALL_HEIGHT + 5 + SMALL_HEIGHT + 5 + ROW * 2;
        picker.fitTo(Math.max(54, height - 8 - 45 - fixed - 4));

        AddonUi.caption(context, textRenderer,
                Text.translatable("gui.station_announcer.disruptions.section_lines"), x, y + 2);
        int expanderX = x + w - EXPANDER_WIDTH;
        AddonUi.inlineButton(context, textRenderer,
                Text.translatable(picker.anyExpanded()
                        ? "gui.station_announcer.disruptions.collapse_all"
                        : "gui.station_announcer.disruptions.expand_all").getString(),
                expanderX, y - 1, EXPANDER_WIDTH, 12, mouseX, mouseY, FlatUi.TEXT_DIM);
        hit(expanderX, y - 1, EXPANDER_WIDTH, 12, H_EXPAND, 0);
        y += 12;
        picker.setPosition(x, y);
        picker.render(context, textRenderer, mouseX, mouseY);
        y += picker.getHeight() + 1;
        context.drawText(textRenderer, picker.hint(), x, y, FlatUi.TEXT_FAINT, false);
        y += 11;

        AddonUi.caption(context, textRenderer,
                Text.translatable("gui.station_announcer.disruptions.section_message"), x, y + 2);
        y += 12;
        y = field(context, mouseX, mouseY, messageBox, x, y, w);

        int third = (w - 8) / 3;
        for (int i = 0; i < TEMPLATES.length; i++) {
            int bx = x + (third + 4) * i;
            int bw = i == TEMPLATES.length - 1 ? x + w - bx : third;
            button(context, mouseX, mouseY, Text.translatable(TEMPLATES[i] + ".label").getString(),
                    bx, y, bw, SMALL_HEIGHT, FlatUi.ButtonStyle.FLAT, true, H_TEMPLATE, i);
        }
        y += SMALL_HEIGHT + 5;

        int badgeX = x;
        for (int i = 0; i < 4; i++) {
            String label = Text.translatable(DisruptionsScreen.severityKey(i)).getString();
            int badgeWidth = textRenderer.getWidth(label) + 14;
            boolean chosen = severity == i;
            int color = chosen ? DisruptionsScreen.severityColor(i) : FlatUi.PANE_RAISED;
            boolean hovered = FlatUi.inside(mouseX, mouseY, badgeX, y, badgeWidth, SMALL_HEIGHT);
            FlatUi.rect(context, badgeX, y, badgeWidth, SMALL_HEIGHT, hovered && !chosen ? 0xFF34343C : color);
            if (chosen) {
                FlatUi.rect(context, badgeX, y + SMALL_HEIGHT - 2, badgeWidth, 2, 0xFFFFFFFF);
            }
            context.drawText(textRenderer, label, badgeX + (badgeWidth - textRenderer.getWidth(label)) / 2, y + 4,
                    chosen ? AddonUi.readableOn(color) : FlatUi.TEXT_DIM, false);
            hit(badgeX, y, badgeWidth, SMALL_HEIGHT, H_SEVERITY, i);
            badgeX += badgeWidth + 4;
        }
        String activeLabel = Text.translatable(active
                ? "gui.station_announcer.disruptions.toggle_on"
                : "gui.station_announcer.disruptions.toggle_off").getString();
        button(context, mouseX, mouseY, activeLabel, x + w - 88, y, 88, SMALL_HEIGHT,
                active ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_ACTIVE, 0);
        y += SMALL_HEIGHT + 5;

        slider(context, mouseX, mouseY, S_START, "", 0, startInMinutes, 0, MAX_START_MINUTES,
                (startInMinutes == 0
                        ? Text.translatable("gui.station_announcer.disruptions.start_now")
                        : Text.translatable("gui.station_announcer.disruptions.start_in", startInMinutes)).getString(),
                x, y, w);
        y += ROW;
        slider(context, mouseX, mouseY, S_DURATION, "", 0, durationMinutes, 0, MAX_DURATION_MINUTES,
                (durationMinutes == 0
                        ? Text.translatable("gui.station_announcer.disruptions.duration_off")
                        : Text.translatable("gui.station_announcer.disruptions.duration", durationMinutes)).getString(),
                x, y, w);
        return y + ROW;
    }

    // ------------------------------------------------------------ behaviour

    @Override
    protected void onPress(int id, int arg) {
        switch (id) {
            case H_EXPAND -> picker.setAllExpanded(!picker.anyExpanded());
            case H_TEMPLATE -> messageBox.load(Text.translatable(TEMPLATES[arg]).getString());
            case H_SEVERITY -> severity = arg;
            case H_ACTIVE -> active = !active;
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_START) {
            startInMinutes = value;
        } else if (key == S_DURATION) {
            durationMinutes = value;
        }
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0 && inBody(mouseX, mouseY) && picker.mouseClicked(mouseX, mouseY)) {
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double horizontalAmount, double verticalAmount) {
        return (inBody(mouseX, mouseY) && picker.mouseScrolled(mouseX, mouseY, verticalAmount))
                || super.mouseScrolled(mouseX, mouseY, horizontalAmount, verticalAmount);
    }

    /** Sends the upsert; a blank message sends nothing (and still closes, as before). */
    @Override
    protected boolean save() {
        String text = message();
        if (text.isBlank()) {
            return true;
        }
        long now = System.currentTimeMillis();
        List<Long> routes = picker.selectedInOrder();
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(false); // upsert
        buf.writeLong(id);
        buf.writeVarInt(severity);
        buf.writeBoolean(active);
        buf.writeLong(startInMinutes <= 0 ? 0 : now + startInMinutes * 60_000L);
        buf.writeLong(durationMinutes <= 0 ? 0 : now + (startInMinutes + durationMinutes) * 60_000L);
        buf.writeString(text, DisruptionNetworking.MAX_MESSAGE_LENGTH);
        int count = Math.min(routes.size(), DisruptionNetworking.MAX_ROUTES);
        buf.writeVarInt(count);
        for (int i = 0; i < count; i++) {
            buf.writeLong(routes.get(i));
        }
        ClientPlayNetworking.send(DisruptionNetworking.UPDATE_DISRUPTION_C2S, buf);
        return true;
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
