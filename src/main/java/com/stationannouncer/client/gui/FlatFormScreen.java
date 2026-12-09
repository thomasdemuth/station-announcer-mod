package com.stationannouncer.client.gui;

import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.client.mtraddon.FlatUi.TextBox;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.screen.ScreenTexts;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;

import java.util.List;

/**
 * A small settings form on {@link FlatPaScreen}: one centred panel with a
 * title, a body of rows that scrolls when the window is too short (the forms
 * must fit a 427x240 window), and a Done / Cancel footer. No vanilla widgets.
 *
 * <p>A subclass creates its text boxes in {@link #setup}, draws its rows in
 * {@link #body} (called twice a frame: once clipped away to measure, once for
 * real), sends its packet in {@link #save} and describes its edits in
 * {@link #state} — that string is what decides whether Esc has anything to
 * ask about ({@link EscGuard}).</p>
 */
@Environment(EnvType.CLIENT)
public abstract class FlatFormScreen extends FlatPaScreen implements EscGuard.Guarded {
    protected static final int H_DONE = 0x7F01;
    protected static final int H_CANCEL = 0x7F02;
    /** Height of one control row (cycle button, switch, slider). */
    protected static final int ROW = 17;

    private static final int HEADER = 20;
    private static final int FOOTER = 25;
    private static final int PAD = 8;

    private final int panelWidth;
    private boolean ready;
    private String baseline = "";
    private int scroll;
    private int contentHeight;
    private int viewHeight;
    private int viewTop;
    private int panelLeft;
    private List<OrderedText> tip;
    private boolean measuring;

    protected FlatFormScreen(Text title, int panelWidth) {
        super(title);
        this.panelWidth = panelWidth;
    }

    // ------------------------------------------------------------ subclass

    /** Called once, when the font exists: build text boxes here. */
    protected void setup() {
    }

    /** Draws the rows from {@code y} down, {@code w} wide; returns the y below the last row. */
    protected abstract int body(DrawContext c, int mx, int my, int x, int y, int w);

    /** Sends the edits; false keeps the screen open (the save was refused). */
    protected abstract boolean save();

    /** Everything editable, as one string: differs from its first value = unsaved changes. */
    protected abstract String state();

    /** A click on one of the body's own targets. */
    protected abstract void onPress(int id, int arg);

    /** Faint text after the title (a position, a name); may be empty. */
    protected String subtitle() {
        return "";
    }

    protected String doneLabel() {
        return ScreenTexts.DONE.getString();
    }

    /** False for forms whose changes apply at once: the footer is a single Done. */
    protected boolean hasCancel() {
        return true;
    }

    /** Extra controls on the footer's left; {@code y} is the button row, {@code w} the room up to the buttons. */
    protected void footer(DrawContext c, int mx, int my, int x, int y, int w) {
    }

    // --------------------------------------------------------------- frame

    @Override
    protected void init() {
        if (!ready) {
            ready = true;
            setup();
            baseline = state();
        }
    }

    /** Takes the current values as the saved ones (after an in-place apply). */
    protected void markSaved() {
        baseline = state();
    }

    /** True during the measuring pass: skip sounds and other side effects. */
    protected boolean measuring() {
        return measuring;
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        tip = null;
        if (client != null && client.world == null) {
            FlatUi.rect(c, 0, 0, width, height, FlatUi.GROUND); // opened from the title screen (Mod Menu): nothing behind
        }
        int w = Math.min(panelWidth, width - 8);
        int inner = w - PAD * 2;
        panelLeft = (width - w) / 2;

        measuring = true;
        beginClip(c, 0, 0, 0, 0);
        contentHeight = body(c, -1, -1, panelLeft + PAD, 0, inner) + 2;
        endClip(c);
        measuring = false;

        viewHeight = Math.max(20, Math.min(contentHeight, height - 8 - HEADER - FOOTER));
        scroll = MathHelper.clamp(scroll, 0, Math.max(0, contentHeight - viewHeight));
        int h = HEADER + viewHeight + FOOTER;
        int top = Math.max(2, (height - h) / 2);
        viewTop = top + HEADER;

        FlatUi.rect(c, panelLeft, top, w, h, 0xF4151518);
        FlatUi.outline(c, panelLeft, top, w, h, FlatUi.BORDER_STRONG);
        String name = trim(title.getString(), inner);
        c.drawText(textRenderer, name, panelLeft + PAD, top + 7, FlatUi.TEXT, false);
        String sub = subtitle();
        int subX = panelLeft + PAD + textWidth(name) + 6;
        if (!sub.isEmpty() && subX < panelLeft + w - PAD - 20) {
            c.drawText(textRenderer, trim(sub, panelLeft + w - PAD - subX), subX, top + 7, FlatUi.TEXT_FAINT, false);
        }
        FlatUi.rect(c, panelLeft + 1, viewTop - 2, w - 2, 1, FlatUi.BORDER);

        boolean over = FlatUi.inside(mx, my, panelLeft, viewTop, w, viewHeight);
        beginClip(c, panelLeft + 1, viewTop, w - 2, viewHeight);
        body(c, over ? mx : -1, over ? my : -1, panelLeft + PAD, viewTop - scroll, inner);
        endClip(c);
        FlatUi.scrollThumb(c, panelLeft + w - 1, viewTop, viewHeight, contentHeight, scroll);

        int by = viewTop + viewHeight + 4;
        FlatUi.rect(c, panelLeft + 1, by - 3, w - 2, 1, FlatUi.BORDER);
        String done = doneLabel();
        int dw = Math.max(48, textWidth(done) + 14);
        int right = panelLeft + w - PAD;
        button(c, mx, my, done, right - dw, by, dw, 16, FlatUi.ButtonStyle.PRIMARY, true, H_DONE, 0);
        int used = dw;
        if (hasCancel()) {
            String cancel = ScreenTexts.CANCEL.getString();
            int cw = Math.max(48, textWidth(cancel) + 14);
            button(c, mx, my, cancel, right - dw - 4 - cw, by, cw, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
            used += 4 + cw;
        }
        footer(c, mx, my, panelLeft + PAD, by, inner - used - 6);

        if (tip != null && !tip.isEmpty() && !EscGuard.isAsking(this)) {
            drawTip(c, mx, my);
        }
    }

    private void drawTip(DrawContext c, int mx, int my) {
        int tw = 0;
        for (OrderedText line : tip) {
            tw = Math.max(tw, textRenderer.getWidth(line));
        }
        int th = tip.size() * 10 + 6;
        int x = MathHelper.clamp(mx + 10, 2, Math.max(2, width - tw - 10));
        int y = my + 14 + th > height ? my - th - 4 : my + 14;
        c.getMatrices().push();
        c.getMatrices().translate(0, 0, 300);
        FlatUi.rect(c, x, y, tw + 8, th, 0xF8202026);
        FlatUi.outline(c, x, y, tw + 8, th, FlatUi.BORDER_STRONG);
        for (int i = 0; i < tip.size(); i++) {
            c.drawText(textRenderer, tip.get(i), x + 4, y + 4 + i * 10, FlatUi.TEXT_DIM, false);
        }
        c.getMatrices().pop();
    }

    // -------------------------------------------------------------- helpers

    /** Shows a hover note this frame (call while drawing the hovered row). */
    protected void tip(Text text) {
        tip = textRenderer.wrapLines(text, Math.min(220, width - 24));
    }

    protected void tip(String text) {
        tip(Text.literal(text));
    }

    /** Left edge and width the body was last drawn at (for hooks that place their own parts). */
    protected int panelLeft() {
        return panelLeft;
    }

    /** True when the point is inside the scrolled body. */
    protected boolean inBody(double mx, double my) {
        return my >= viewTop && my < viewTop + viewHeight;
    }

    /** A small caption above a control; returns the y below it. */
    public int caption(DrawContext c, String text, int x, int y) {
        c.drawText(textRenderer, text, x, y + 1, FlatUi.TEXT_DIM, false);
        return y + 11;
    }

    /** Wrapped faint text; returns the y below it. */
    protected int note(DrawContext c, Text text, int x, int y, int w, int color) {
        for (OrderedText line : textRenderer.wrapLines(text, w)) {
            c.drawText(textRenderer, line, x, y + 1, color, false);
            y += 10;
        }
        return y + 1;
    }

    /** A single-line text box 16 high; returns the y below it. */
    protected int field(DrawContext c, int mx, int my, TextBox box, int x, int y, int w) {
        box(c, box, x, y, w, 16, mx, my);
        return y + 19;
    }

    /**
     * "Label ........ [value]": a click steps to the next value. With an empty
     * label the button spans the row. Returns true while hovered.
     */
    protected boolean cycle(DrawContext c, int mx, int my, String label, String value, int x, int y, int w,
                            boolean enabled, int id, int arg) {
        if (label.isEmpty()) {
            button(c, mx, my, trim(value, w - 8), x, y, w, 15, FlatUi.ButtonStyle.FLAT, enabled, id, arg);
            return FlatUi.inside(mx, my, x, y, w, 15);
        }
        int bw = MathHelper.clamp(textWidth(value) + 14, 54, Math.max(54, w / 2));
        boolean hovered = FlatUi.inside(mx, my, x, y, w, 15);
        c.drawText(textRenderer, trim(label, w - bw - 6), x, y + 4, hovered ? FlatUi.TEXT : FlatUi.TEXT_DIM, false);
        FlatUi.button(c, textRenderer, trim(value, bw - 8), x + w - bw, y, bw, 15, hovered ? x + w - bw : -1, hovered ? y : -1,
                FlatUi.ButtonStyle.FLAT, enabled);
        if (enabled) {
            hit(x, y, w, 15, id, arg);
        }
        return hovered;
    }

    /** One row of equal cells, the chosen one filled; clicks arrive as {@code (id, index)}. Returns the hovered index or -1. */
    protected int segments(DrawContext c, int mx, int my, String[] labels, int chosen, int x, int y, int w, int id) {
        int hovered = FlatUi.segmented(c, textRenderer, labels, chosen, x, y, w, 15, mx, my);
        int n = labels.length;
        for (int i = 0; i < n; i++) {
            int cx = x + w * i / n;
            hit(cx, y, x + w * (i + 1) / n - cx, 15, id, i);
        }
        return hovered;
    }

    /** A labelled on/off row; returns true while hovered. */
    protected boolean toggle(DrawContext c, int mx, int my, String label, boolean on, int x, int y, int w, int id, int arg) {
        toggleRow(c, mx, my, trim(label, w - 24), on, x, y + 1, w, id, arg);
        return FlatUi.inside(mx, my, x, y + 1, w, 13);
    }

    /**
     * A slider captioned by a "Name: 12 units" style text: everything before the
     * first digit (or sign) is the label, the rest the value. Row height {@link #ROW}.
     */
    protected void sliderRow(DrawContext c, int mx, int my, int key, Text caption, int labelW, int value, int min, int max,
                             int x, int y, int w) {
        String text = caption.getString();
        int cut = 0;
        while (cut < text.length() && !Character.isDigit(text.charAt(cut)) && "±+-−".indexOf(text.charAt(cut)) < 0) {
            cut++;
        }
        String label = text.substring(0, cut).trim();
        if (label.endsWith(":")) {
            label = label.substring(0, label.length() - 1);
        }
        String shown = cut < text.length() ? text.substring(cut) : "";
        if (cut >= text.length()) {
            label = "";
            shown = text;
        }
        slider(c, mx, my, key, trim(label, Math.max(0, labelW - 4)), label.isEmpty() ? 0 : labelW, value, min, max, shown, x, y + 2, w);
    }

    // ---------------------------------------------------------------- input

    @Override
    protected final void onHit(int id, int arg, double mx, double my) {
        if (id == H_DONE) {
            saveAndClose();
        } else if (id == H_CANCEL) {
            discardAndClose();
        } else if (id != 0) {
            onPress(id, arg);
        }
    }

    @Override
    protected void onSlider(int key, int value) {
    }

    @Override
    protected boolean onEnter() {
        if (focused != null && focused.multiline) {
            return false;
        }
        saveAndClose();
        return true;
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (contentHeight > viewHeight) {
            scroll = MathHelper.clamp(scroll - (int) Math.round(vertical * 14), 0, contentHeight - viewHeight);
        }
        return true;
    }

    @Override
    public boolean hasUnsavedChanges() {
        return ready && !state().equals(baseline);
    }

    @Override
    public void saveAndClose() {
        if (save()) {
            close();
        }
    }

    @Override
    public void discardAndClose() {
        close();
    }
}
