package com.stationannouncer.client.mtraddon.crew;

import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;
import java.util.ArrayList;
import java.util.List;

/**
 * The conductor's PA phrase list ({@link ConductorPa}). Click a phrase, or press 1–9 (the
 * screen eats the number keys, so the hotbar never switches and the key stays in hand). Each
 * row shows the phrase as it would be said right now; one that has nothing to say here is
 * dimmed. Own phrases: type + Add at the bottom, × deletes. Compact: fits a 427×240 GUI.
 */
@Environment(EnvType.CLIENT)
public final class ConductorPaScreen extends FlatPaScreen {
    private static final int HIT_PHRASE = 1;
    private static final int HIT_DELETE = 2;
    private static final int HIT_ADD = 3;
    private static final int ROW = 14;

    private final FlatUi.TextBox newPhrase;
    private int scroll;
    private int maxScroll;

    public ConductorPaScreen() {
        super(Text.translatable("gui.station_announcer.conductor_pa.title"));
        newPhrase = new FlatUi.TextBox(net.minecraft.client.MinecraftClient.getInstance().textRenderer, 256, false);
        newPhrase.placeholder = Text.translatable("gui.station_announcer.conductor_pa.new").getString();
    }

    /** Built-ins then the player's own; index ≥ BUILT_IN.size() = user phrase. */
    private List<String> phrases() {
        List<String> all = new ArrayList<>(ConductorPa.BUILT_IN);
        all.addAll(ConductorPa.userPhrases());
        return all;
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        List<String> phrases = phrases();
        int w = Math.min(340, width - 16);
        int listMax = Math.max(ROW * 3, height - 16 - 20 - 26 - 8);
        int listH = Math.min(listMax, phrases.size() * ROW);
        int h = 20 + listH + 26 + 6;
        int x = (width - w) / 2;
        int y = Math.max(4, (height - h) / 2);

        FlatUi.rect(c, 0, 0, width, height, 0x66000000);
        FlatUi.pane(c, x, y, w, h);
        FlatUi.heading(c, textRenderer, title.getString(), x + 6, y + 6);
        String hint = Text.translatable("gui.station_announcer.conductor_pa.hint").getString();
        c.drawText(textRenderer, hint, x + w - 6 - textWidth(hint), y + 6, FlatUi.TEXT_FAINT, false);

        int listY = y + 20;
        maxScroll = Math.max(0, phrases.size() - listH / ROW);
        scroll = Math.max(0, Math.min(scroll, maxScroll));
        beginClip(c, x + 2, listY, w - 4, listH);
        for (int i = scroll; i < phrases.size(); i++) {
            int ry = listY + (i - scroll) * ROW;
            if (ry >= listY + listH) {
                break;
            }
            boolean user = i >= ConductorPa.BUILT_IN.size();
            String said = ConductorPa.fill(phrases.get(i));
            boolean empty = said.isEmpty();
            int rowW = w - 8 - (user ? 14 : 0);
            boolean hovered = FlatUi.inside(mx, my, x + 4, ry, rowW, ROW - 1);
            if (hovered && !empty) {
                FlatUi.rect(c, x + 4, ry, rowW, ROW - 1, FlatUi.HOVER);
            }
            String key = i < 9 ? String.valueOf(i + 1) : "";
            if (!key.isEmpty()) {
                FlatUi.rect(c, x + 6, ry + 1, 11, 11, empty ? FlatUi.INPUT : FlatUi.ACCENT_DIM);
                c.drawText(textRenderer, key, x + 6 + (11 - textWidth(key)) / 2 + 1, ry + 3, FlatUi.TEXT, false);
            }
            String shown = empty ? phrases.get(i) : said;
            c.drawText(textRenderer, trim(shown, rowW - 22), x + 22, ry + 3,
                    empty ? FlatUi.TEXT_FAINT : (hovered ? FlatUi.TEXT : FlatUi.TEXT_DIM), false);
            if (!empty) {
                hit(x + 4, ry, rowW, ROW - 1, HIT_PHRASE, i);
            }
            if (user) {
                int bx = x + w - 16;
                boolean hot = FlatUi.inside(mx, my, bx, ry + 1, 11, 11);
                c.drawText(textRenderer, "×", bx + 3, ry + 3, hot ? FlatUi.DANGER : FlatUi.TEXT_FAINT, false);
                hit(bx, ry + 1, 11, 11, HIT_DELETE, i - ConductorPa.BUILT_IN.size());
            }
        }
        endClip(c);
        if (maxScroll > 0) {
            FlatUi.scrollThumb(c, x + w - 3, listY, listH, phrases.size() * ROW, scroll * ROW);
        }

        int ay = listY + listH + 6;
        int addW = 40;
        box(c, newPhrase, x + 6, ay, w - 12 - addW - 4, 16, mx, my);
        button(c, mx, my, Text.translatable("gui.station_announcer.conductor_pa.add").getString(),
                x + w - 6 - addW, ay, addW, 16, FlatUi.ButtonStyle.FLAT,
                !newPhrase.getText().isBlank() && ConductorPa.userPhrases().size() < ConductorPa.MAX_USER, HIT_ADD, 0);
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case HIT_PHRASE -> say(arg);
            case HIT_DELETE -> ConductorPa.removeUser(arg);
            case HIT_ADD -> add();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
    }

    @Override
    protected boolean onEnter() {
        if (focused == newPhrase) {
            add();
            return true;
        }
        return false;
    }

    private void add() {
        ConductorPa.addUser(newPhrase.getText());
        newPhrase.load("");
        focus(null);
        scroll = Integer.MAX_VALUE; // clamped on draw: shows the new phrase
    }

    private void say(int index) {
        List<String> phrases = phrases();
        if (index < 0 || index >= phrases.size()) {
            return;
        }
        if (ConductorPa.send(phrases.get(index))) {
            close();
        } else {
            toast(Text.translatable("gui.station_announcer.conductor_pa.nothing").getString(), true);
        }
    }

    @Override
    public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (focused == null && key >= GLFW.GLFW_KEY_1 && key <= GLFW.GLFW_KEY_9) {
            say(key - GLFW.GLFW_KEY_1);
            return true; // never reaches the hotbar
        }
        if (focused == null && key >= GLFW.GLFW_KEY_KP_1 && key <= GLFW.GLFW_KEY_KP_9) {
            say(key - GLFW.GLFW_KEY_KP_1);
            return true;
        }
        return super.keyPressed(key, scanCode, modifiers);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        scroll -= (int) Math.signum(vertical);
        return true;
    }
}
