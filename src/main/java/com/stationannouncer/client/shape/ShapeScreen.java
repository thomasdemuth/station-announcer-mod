package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.ShapeBlockEntity;
import com.stationannouncer.block.shape.ShapeData;
import com.stationannouncer.client.gui.EscGuard;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.block.Block;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

/**
 * Shape Block quick editor (MTR brush): makes the block ONE cross-section pushed through
 * it — paint the 16×16 section (click or drag; the first pixel touched decides paint or
 * erase), choose the way it runs, trim its ends, start from a preset. Saving replaces
 * whatever 3D shape the block had; free 3D editing is the Shape Wand's job.
 */
@Environment(EnvType.CLIENT)
public class ShapeScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 366;
    private static final int H = 206;
    private static final int CELL = 9;
    private static final int GRID = CELL * 16;

    private static final int H_AXIS = 1;
    private static final int H_TOOL = 2;
    private static final int H_PRESET = 3;
    private static final int H_PICK = 4;
    private static final int H_SAVE = 5;
    private static final int H_CANCEL = 6;
    private static final int S_FROM = 1;
    private static final int S_TO = 2;

    private static final String[] AXES = {"East–West", "Up–Down", "North–South"};
    private static final String[] VIEWS = {"Looking east: north is left", "From above: north is at the top", "Looking north: west is left"};
    private static final String[] TOOLS = {"Clear", "Fill", "Invert", "Mirror", "Upside down", "Rotate"};
    private static final String[] PRESETS = {"Half", "Quarter", "L", "Wedge", "Diagonal", "Round", "Arc", "Post"};

    private final ShapeBlockEntity shape;
    private final ShapeData saved;
    private final long[] bits;
    private int axis;
    private int from;
    private int to;
    private final Block material;

    private int gridX;
    private int gridY;
    private boolean dirty;
    private boolean painting;
    private boolean paintValue;

    public ShapeScreen(ShapeBlockEntity shape) {
        super(Text.literal("Shape Block"));
        this.shape = shape;
        this.saved = shape.data();
        this.axis = ShapeData.Z;
        this.bits = saved.section(axis);
        this.from = 0;
        this.to = 16;
        this.material = saved.material();
    }

    private ShapeData current() {
        return ShapeData.extrude(bits, axis, from, to, material);
    }

    private static boolean get(long[] bits, int u, int v) {
        if (u < 0 || v < 0 || u > 15 || v > 15) {
            return false;
        }
        int i = v * 16 + u;
        return (bits[i >> 6] >>> (i & 63) & 1L) != 0;
    }

    private static void set(long[] bits, int u, int v, boolean on) {
        int i = v * 16 + u;
        if (on) {
            bits[i >> 6] |= 1L << (i & 63);
        } else {
            bits[i >> 6] &= ~(1L << (i & 63));
        }
    }

    private static boolean empty(long[] bits) {
        return (bits[0] | bits[1] | bits[2] | bits[3]) == 0;
    }

    @Override
    public boolean hasUnsavedChanges() {
        return dirty && !empty(bits);
    }

    @Override
    public void saveAndClose() {
        save();
    }

    @Override
    public void discardAndClose() {
        close();
    }

    /** Screen row of section row v: vertical sections are drawn with up at the top. */
    private int row(int v) {
        return axis == ShapeData.Y ? v : 15 - v;
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int x0 = (width - W) / 2;
        int y0 = Math.max(2, (height - H) / 2);
        FlatUi.rect(c, x0, y0, W, H, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, H, FlatUi.BORDER_STRONG);
        c.drawText(textRenderer, title, x0 + 8, y0 + 7, FlatUi.TEXT, false);
        c.drawText(textRenderer, shape.getPos().toShortString(), x0 + 12 + textWidth(title.getString()), y0 + 7, FlatUi.TEXT_FAINT, false);

        // ---- the section ----
        gridX = x0 + 8;
        gridY = y0 + 20;
        FlatUi.rect(c, gridX - 1, gridY - 1, GRID + 2, GRID + 2, FlatUi.BORDER_STRONG);
        for (int v = 0; v < 16; v++) {
            for (int u = 0; u < 16; u++) {
                boolean on = get(bits, u, v);
                int px = gridX + u * CELL;
                int py = gridY + row(v) * CELL;
                int color = on ? 0xFFD8DADF : ((u / 4 + v / 4) % 2 == 0 ? 0xFF24262B : 0xFF1D1F23);
                FlatUi.rect(c, px, py, CELL - 1, CELL - 1, color);
            }
        }
        if (FlatUi.inside(mx, my, gridX, gridY, GRID, GRID)) {
            int u = (mx - gridX) / CELL;
            int r = (my - gridY) / CELL;
            FlatUi.outline(c, gridX + u * CELL - 1, gridY + r * CELL - 1, CELL + 1, CELL + 1, FlatUi.ACCENT);
        }
        c.drawText(textRenderer, VIEWS[axis], gridX, gridY + GRID + 4, FlatUi.TEXT_FAINT, false);
        int count = empty(bits) ? 0 : FreeShapeModel.quadCount(current());
        String cost = empty(bits) ? "Paint at least one pixel" : count + " faces";
        c.drawText(textRenderer, cost, gridX, gridY + GRID + 15,
                empty(bits) ? 0xFFE0B341 : count > 96 ? 0xFFE0B341 : FlatUi.TEXT_FAINT, false);

        // ---- the controls ----
        int x = gridX + GRID + 10;
        int w = x0 + W - 8 - x;
        int y = y0 + 20;
        c.drawText(textRenderer, "Runs", x, y - 11, FlatUi.TEXT_DIM, false);
        int bx = x;
        for (int i = 0; i < 3; i++) {
            int bw = textWidth(AXES[i]) + 8;
            button(c, mx, my, AXES[i], bx, y, bw, 15, axis == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_AXIS, i);
            bx += bw + 2;
        }
        y += 20;
        slider(c, mx, my, S_FROM, "Starts", 34, from, 0, 15, from + " px", x, y, w);
        y += 14;
        slider(c, mx, my, S_TO, "Ends", 34, to, 1, 16, to + " px", x, y, w);
        y += 19;
        y = buttons(c, mx, my, TOOLS, H_TOOL, x, y, w, FlatUi.ButtonStyle.FLAT) + 5;
        c.drawText(textRenderer, "Start from", x, y, FlatUi.TEXT_DIM, false);
        y += 11;
        y = buttons(c, mx, my, PRESETS, H_PRESET, x, y, w, FlatUi.ButtonStyle.GHOST) + 5;
        c.drawText(textRenderer, "Texture", x, y + 4, FlatUi.TEXT_DIM, false);
        int pw = textWidth("Pick…") + 10;
        c.drawText(textRenderer, trim(material.getName().getString(), w - 44 - pw - 4), x + 44, y + 4, FlatUi.TEXT, false);
        button(c, mx, my, "Pick…", x + w - pw, y, pw, 15, FlatUi.ButtonStyle.FLAT, true, H_PICK, 0);

        int by = y0 + H - 22;
        boolean ok = !empty(bits);
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, ok, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 48 - 4 - 48, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
    }

    /** A wrapping row of small buttons; returns the y below it. */
    private int buttons(DrawContext c, int mx, int my, String[] labels, int id, int x, int y, int w, FlatUi.ButtonStyle style) {
        int bx = x;
        for (int i = 0; i < labels.length; i++) {
            int bw = textWidth(labels[i]) + 8;
            if (bx + bw > x + w) {
                bx = x;
                y += 17;
            }
            button(c, mx, my, labels[i], bx, y, bw, 15, style, true, id, i);
            bx += bw + 2;
        }
        return y + 17;
    }

    // ------------------------------------------------------------- painting

    private boolean paintAt(double mx, double my, boolean first) {
        if (!FlatUi.inside(mx, my, gridX, gridY, GRID, GRID)) {
            return false;
        }
        int u = Math.min(15, (int) (mx - gridX) / CELL);
        int r = Math.min(15, (int) (my - gridY) / CELL);
        int v = axis == ShapeData.Y ? r : 15 - r;
        if (first) {
            paintValue = !get(bits, u, v);
        }
        set(bits, u, v, paintValue);
        dirty = true;
        return true;
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (button == 0 && paintAt(mx, my, true)) {
            painting = true;
            return true;
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        if (painting) {
            paintAt(mx, my, false);
            return true;
        }
        return super.mouseDragged(mx, my, button, dx, dy);
    }

    @Override
    public boolean mouseReleased(double mx, double my, int button) {
        painting = false;
        return super.mouseReleased(mx, my, button);
    }

    // --------------------------------------------------------------- actions

    private interface Rule {
        boolean on(int u, int v);
    }

    private void fill(Rule rule) {
        for (int v = 0; v < 16; v++) {
            for (int u = 0; u < 16; u++) {
                set(bits, u, v, rule.on(u, v));
            }
        }
    }

    /** Like {@link #fill}, for rules that read the section they rewrite. */
    private void remap(Rule rule) {
        long[] out = new long[4];
        for (int v = 0; v < 16; v++) {
            for (int u = 0; u < 16; u++) {
                set(out, u, v, rule.on(u, v));
            }
        }
        System.arraycopy(out, 0, bits, 0, 4);
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        if (id == H_AXIS || id == H_TOOL || id == H_PRESET) {
            dirty = true;
        }
        switch (id) {
            case H_AXIS -> axis = arg;
            case H_TOOL -> {
                switch (arg) {
                    case 0 -> fill((u, v) -> false);
                    case 1 -> fill((u, v) -> true);
                    case 2 -> remap((u, v) -> !get(bits, u, v));
                    case 3 -> remap((u, v) -> get(bits, 15 - u, v));
                    case 4 -> remap((u, v) -> get(bits, u, 15 - v));
                    default -> remap((u, v) -> get(bits, v, 15 - u));
                }
            }
            case H_PRESET -> {
                switch (arg) {
                    case 0 -> fill((u, v) -> v < 8);
                    case 1 -> fill((u, v) -> u < 8 && v < 8);
                    case 2 -> fill((u, v) -> u < 4 || v < 4);
                    case 3 -> fill((u, v) -> u + v < 16);
                    case 4 -> fill((u, v) -> Math.abs(u - v) <= 2);
                    case 5 -> fill((u, v) -> (u - 7.5) * (u - 7.5) + (v - 7.5) * (v - 7.5) <= 64.5);
                    case 6 -> fill((u, v) -> (u + 0.5) * (u + 0.5) + (v + 0.5) * (v + 0.5) <= 256.0);
                    default -> fill((u, v) -> u >= 6 && u < 10 && v >= 6 && v < 10);
                }
            }
            case H_PICK -> {
                if (hasUnsavedChanges()) {
                    ShapesClient.send(shape.getPos(), bits, axis, from, to, material);
                }
                close();
                ShapesClient.pickMaterialFor(shape.getPos());
            }
            case H_SAVE -> save();
            case H_CANCEL -> close();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        dirty = true;
        if (key == S_FROM) {
            from = Math.min(value, 15);
            to = Math.max(to, from + 1);
        } else if (key == S_TO) {
            to = Math.max(value, 1);
            from = Math.min(from, to - 1);
        }
    }

    @Override
    protected boolean onEnter() {
        save();
        return true;
    }

    private void save() {
        if (!empty(bits)) {
            ShapesClient.send(shape.getPos(), bits, axis, from, to, material);
        }
        close();
    }
}
