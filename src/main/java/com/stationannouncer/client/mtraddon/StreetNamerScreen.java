package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.EscGuard;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.mtraddon.dispatch.StreetStore;
import com.stationannouncer.mtraddon.dispatch.Streets;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;

/**
 * Street Namer screen: name + kind for the points just clicked, or (opened beside a street
 * named before) rename / re-kind / remove it. The map draws the kinds differently: avenues
 * and parkways wide, alleys and paths thin.
 */
@Environment(EnvType.CLIENT)
public class StreetNamerScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 230;
    private static final int H_SAVE = 1, H_CANCEL = 2, H_DELETE = 3, H_KIND = 4, H_CLEAR = 5;
    private static final String[] KIND_LABELS = {"Avenue", "Street", "Parkway", "Highway", "Alley", "Path"};

    private final Hand hand;
    private final String id;
    private final int points;
    private final FlatUi.TextBox name;
    private final String savedName;
    private final int savedKind;
    private int kind;

    /** A new street from the wand's points. */
    public StreetNamerScreen(Hand hand, int points) {
        this(hand, "", "", "street", points);
    }

    /** An existing street ({@code id} non-empty). */
    public StreetNamerScreen(Hand hand, String id, String currentName, String currentKind, int points) {
        super(Text.literal(id.isEmpty() ? "Name this street" : "Street"));
        this.hand = hand;
        this.id = id;
        this.points = points;
        this.name = new FlatUi.TextBox(MinecraftClient.getInstance().textRenderer, StreetStore.MAX_NAME, false);
        this.name.placeholder = "e.g. Atlantic Avenue";
        this.name.load(currentName);
        this.savedName = currentName;
        this.kind = Math.max(0, StreetStore.KINDS.indexOf(StreetStore.normaliseKind(currentKind)));
        this.savedKind = kind;
        focus(name);
    }

    @Override
    public boolean hasUnsavedChanges() {
        return !name.getText().trim().equals(savedName) || kind != savedKind;
    }

    @Override
    public void saveAndClose() {
        send(false);
    }

    @Override
    public void discardAndClose() {
        close();
    }

    @Override
    public void removed() {
        StreetsClient.editing = null;
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int h = 128;
        int x0 = (width - W) / 2;
        int y0 = Math.max(10, (height - h) / 2);
        FlatUi.rect(c, x0, y0, W, h, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, h, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int w = W - 16;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        String sub = points + " points";
        c.drawText(textRenderer, sub, x0 + W - 8 - textWidth(sub), y, FlatUi.TEXT_FAINT, false);
        y += 15;
        c.drawText(textRenderer, "Name", x, y + 3, FlatUi.TEXT_DIM, false);
        box(c, name, x + 34, y, w - 34, 14, mx, my);
        y += 20;
        c.drawText(textRenderer, "Kind", x, y + 3, FlatUi.TEXT_DIM, false);
        int bw = (w - 34 - 4) / 3;
        for (int i = 0; i < KIND_LABELS.length; i++) {
            int bx = x + 34 + (i % 3) * (bw + 2);
            int by = y + (i / 3) * 16;
            button(c, mx, my, KIND_LABELS[i], bx, by, bw, 14,
                    i == kind ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_KIND, i);
        }
        y += 36;
        c.drawText(textRenderer, trim(id.isEmpty() ? "Shown on Map+ and its exports under the name"
                : "Remove takes it off the map; the road stays", w), x, y, FlatUi.TEXT_FAINT, false);

        int by = y0 + h - 22;
        if (id.isEmpty()) {
            button(c, mx, my, "Clear points", x, by, 66, 16, FlatUi.ButtonStyle.GHOST, true, H_CLEAR, 0);
        } else {
            button(c, mx, my, "Remove", x, by, 52, 16, FlatUi.ButtonStyle.DANGER, true, H_DELETE, 0);
        }
        boolean ok = !name.getText().isBlank();
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, ok, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 100, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
    }

    @Override
    protected void onHit(int hitId, int arg, double mx, double my) {
        switch (hitId) {
            case H_SAVE -> send(false);
            case H_CANCEL -> close();
            case H_DELETE, H_CLEAR -> send(true);
            case H_KIND -> kind = Math.max(0, Math.min(StreetStore.KINDS.size() - 1, arg));
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
    }

    @Override
    protected boolean onEnter() {
        send(false);
        return true;
    }

    private void send(boolean delete) {
        if (!delete && name.getText().isBlank()) {
            toast("Give the street a name", true);
            return;
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(hand == Hand.OFF_HAND);
        buf.writeString(id, 32);
        buf.writeString(name.getText().trim(), StreetStore.MAX_NAME * 4);
        buf.writeString(StreetStore.KINDS.get(kind), 16);
        buf.writeBoolean(delete);
        ClientPlayNetworking.send(Streets.SAVE_C2S, buf);
        close();
    }
}
