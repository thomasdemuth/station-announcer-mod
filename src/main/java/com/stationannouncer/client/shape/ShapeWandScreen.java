package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.ShapeEdits;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

/**
 * The Shape Wand's menu: the mode, what to draw in a box (whole, slope, round), how deep a
 * flat selection goes, then the action — Fill / Pull out, Carve / Push in, Paint. Undo
 * steps back. Sits low so the selection stays in view.
 */
@Environment(EnvType.CLIENT)
public class ShapeWandScreen extends FlatPaScreen {
    private static final int W = 340;

    private static final int H_KIND = 1;
    private static final int H_SIDE = 2;
    private static final int H_TOP = 3;
    private static final int H_ACT = 4;
    private static final int H_UNDO = 6;
    private static final int H_CLEAR = 7;
    private static final int H_CLOSE = 8;
    private static final int H_RUN = 9;
    private static final int H_MODE = 10;
    private static final int H_BRUSH_OP = 11;
    private static final int H_SQUARE = 12;
    private static final int S_DEPTH = 1;
    private static final int S_WIDTH = 2;
    private static final int S_RADIUS = 3;

    private static final String[] KINDS = {"Whole", "Slope", "Round"};
    private static final String[] SIDES = {"North", "East", "South", "West"};
    private static final String[] RUNS = {"East–West", "Up–Down", "North–South", "Longest side"};

    public ShapeWandScreen() {
        super(Text.literal("Shape Wand"));
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int mode = ShapeWandClient.mode;
        boolean ready = ShapeWandClient.complete();
        boolean box = mode == ShapeWandClient.MODE_BOX;
        boolean slope = box && ShapeWandClient.kind == ShapeEdits.SLOPE;
        boolean round = box && ShapeWandClient.kind == ShapeEdits.ROUND;
        boolean deep = ShapeWandClient.usesDepth();
        boolean beam = mode == ShapeWandClient.MODE_BEAM;
        boolean brush = mode == ShapeWandClient.MODE_BRUSH;
        int h = 7 + 12 + 21 + 12 + (box ? 21 : 0) + (slope || round ? 21 : 0) + (deep ? 16 : 0) + (beam ? 16 : 0) + (brush ? 37 : 0) + 14 + 24;
        int x0 = (width - W) / 2;
        int y0 = Math.max(4, height - h - 10);
        FlatUi.rect(c, x0, y0, W, h, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, h, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int w = W - 16;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        String tip = "sneak + right-click the air: next mode";
        c.drawText(textRenderer, tip, x + w - textWidth(tip), y, FlatUi.TEXT_FAINT, false);
        y += 12;

        int bx = x;
        for (int i = 0; i < ShapeWandClient.MODES.length; i++) {
            int bw = textWidth(ShapeWandClient.MODES[i]) + 14;
            button(c, mx, my, ShapeWandClient.MODES[i], bx, y, bw, 16, mode == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                    true, H_MODE, i);
            bx += bw + 3;
        }
        y += 21;
        c.drawText(textRenderer, trim(ShapeWandClient.describe(), w), x, y, ready ? FlatUi.TEXT_DIM : FlatUi.TEXT_FAINT, false);
        y += 12;

        if (box) {
            bx = x;
            for (int i = 0; i < KINDS.length; i++) {
                int bw = textWidth(KINDS[i]) + 14;
                button(c, mx, my, KINDS[i], bx, y, bw, 16, ShapeWandClient.kind == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                        true, H_KIND, i);
                bx += bw + 3;
            }
            String hint = switch (ShapeWandClient.kind) {
                case ShapeEdits.SLOPE -> "a ramp across the selection";
                case ShapeEdits.ROUND -> "a column, pipe or arch";
                default -> "the whole selection";
            };
            c.drawText(textRenderer, trim(hint, x + w - bx - 4), bx + 4, y + 4, FlatUi.TEXT_FAINT, false);
            y += 21;
        }
        if (slope) {
            c.drawText(textRenderer, "Rises to", x, y + 4, FlatUi.TEXT_DIM, false);
            bx = x + 44;
            for (int i = 0; i < SIDES.length; i++) {
                int bw = textWidth(SIDES[i]) + 10;
                button(c, mx, my, SIDES[i], bx, y, bw, 16,
                        (ShapeWandClient.slope & 3) == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_SIDE, i);
                bx += bw + 2;
            }
            boolean top = (ShapeWandClient.slope & ShapeEdits.SLOPE_CEILING) != 0;
            String label = top ? "Hangs from top" : "Stands on floor";
            button(c, mx, my, label, x + w - textWidth(label) - 10, y, textWidth(label) + 10, 16, FlatUi.ButtonStyle.GHOST, true, H_TOP, 0);
            y += 21;
        }
        if (round) {
            c.drawText(textRenderer, "Runs", x, y + 4, FlatUi.TEXT_DIM, false);
            bx = x + 30;
            for (int i = 0; i < RUNS.length; i++) {
                int bw = textWidth(RUNS[i]) + 8;
                button(c, mx, my, RUNS[i], bx, y, bw, 16,
                        ShapeWandClient.round == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_RUN, i);
                bx += bw + 2;
            }
            y += 21;
        }
        if (beam) {
            slider(c, mx, my, S_WIDTH, "Width", 34, ShapeWandClient.width, 1, ShapeEdits.MAX_WIDTH, ShapeWandClient.width + " px", x, y, w);
            y += 16;
        }
        if (brush) {
            slider(c, mx, my, S_RADIUS, "Size", 34, ShapeWandClient.radius, 1, ShapeEdits.MAX_RADIUS,
                    ShapeWandClient.radius * 2 + " px across", x, y, w);
            y += 16;
            String[] ops = {"Remove", "Add", "Paint"};
            bx = x;
            for (int i = 0; i < ops.length; i++) {
                int op = i == 0 ? ShapeEdits.CARVE : i == 1 ? ShapeEdits.FILL : ShapeEdits.PAINT;
                int bw = textWidth(ops[i]) + 14;
                button(c, mx, my, ops[i], bx, y, bw, 16, ShapeWandClient.brushOp == op ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                        true, H_BRUSH_OP, op);
                bx += bw + 3;
            }
            String tip2 = ShapeWandClient.square ? "Cube" : "Ball";
            button(c, mx, my, tip2, x + w - textWidth(tip2) - 14, y, textWidth(tip2) + 14, 16, FlatUi.ButtonStyle.GHOST, true, H_SQUARE, 0);
            y += 21;
        }
        if (deep) {
            slider(c, mx, my, S_DEPTH, beam ? "Height" : "Depth", 34, ShapeWandClient.depth, 1, ShapeEdits.MAX_DEPTH,
                    ShapeWandClient.depth + " px" + (ShapeWandClient.depth % 16 == 0 ? " (" + ShapeWandClient.depth / 16 + " block"
                            + (ShapeWandClient.depth == 16 ? ")" : "s)") : ""), x, y, w);
            y += 16;
        }
        c.drawText(textRenderer, "Texture", x, y + 2, FlatUi.TEXT_DIM, false);
        c.drawText(textRenderer, trim(ShapeWandClient.texture().getName().getString(), 110), x + 44, y + 2, FlatUi.TEXT, false);
        String note = mode == ShapeWandClient.MODE_FACE ? "Pull out keeps the face's own" : "sneak + right-click a block to change";
        c.drawText(textRenderer, trim(note, w - 44 - 114), x + 44 + 114, y + 2, FlatUi.TEXT_FAINT, false);

        int by = y0 + h - 22;
        bx = x;
        boolean pull = !beam && (!box || ShapeWandClient.usesDepth());
        if (brush) {
            c.drawText(textRenderer, "Close and right-click blocks", bx, by + 4, FlatUi.TEXT_FAINT, false);
            bx += textWidth("Close and right-click blocks") + 8;
        } else if (mode != ShapeWandClient.MODE_PAINT) {
            String fill = pull ? "Pull out" : "Fill";
            String carve = pull ? "Push in" : "Carve";
            button(c, mx, my, fill, bx, by, textWidth(fill) + 16, 16, FlatUi.ButtonStyle.PRIMARY, ready, H_ACT, ShapeEdits.FILL);
            bx += textWidth(fill) + 20;
            button(c, mx, my, carve, bx, by, textWidth(carve) + 16, 16, FlatUi.ButtonStyle.DANGER, ready, H_ACT, ShapeEdits.CARVE);
            bx += textWidth(carve) + 20;
        }
        if (!brush) {
            button(c, mx, my, "Paint", bx, by, 44, 16, mode == ShapeWandClient.MODE_PAINT ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                    ready, H_ACT, ShapeEdits.PAINT);
            bx += 52;
        }
        button(c, mx, my, "Undo", bx, by, 40, 16, FlatUi.ButtonStyle.FLAT, true, H_UNDO, 0);
        button(c, mx, my, "Close", x0 + W - 8 - 40, by, 40, 16, FlatUi.ButtonStyle.GHOST, true, H_CLOSE, 0);
        button(c, mx, my, "Deselect", x0 + W - 8 - 40 - 2 - 52, by, 52, 16, FlatUi.ButtonStyle.GHOST, true, H_CLEAR, 0);
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_MODE -> ShapeWandClient.mode = arg;
            case H_KIND -> ShapeWandClient.kind = arg;
            case H_SIDE -> ShapeWandClient.slope = ShapeWandClient.slope & ShapeEdits.SLOPE_CEILING | arg;
            case H_TOP -> ShapeWandClient.slope ^= ShapeEdits.SLOPE_CEILING;
            case H_RUN -> ShapeWandClient.round = arg;
            case H_BRUSH_OP -> ShapeWandClient.brushOp = arg;
            case H_SQUARE -> ShapeWandClient.square = !ShapeWandClient.square;
            case H_ACT -> {
                ShapeWandClient.send(arg);
                close();
            }
            case H_UNDO -> ShapeWandClient.undo();
            case H_CLEAR -> {
                ShapeWandClient.clear();
                close();
            }
            case H_CLOSE -> close();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_DEPTH) {
            ShapeWandClient.depth = value;
        } else if (key == S_WIDTH) {
            ShapeWandClient.width = value;
        } else if (key == S_RADIUS) {
            ShapeWandClient.radius = value;
        }
    }
}
