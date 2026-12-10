package com.stationannouncer.client.shape;

import com.stationannouncer.block.shape.ShapeCopy;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.text.Text;

/**
 * The Copy Tool's menu: the mode, then what that mode needs — Copy; turn / mirror for a paste;
 * for a curve how the copy is bent (smooth or whole blocks), how it fills the length, turn,
 * mirror and where it sits beside and above the line. Sits low so the world stays in view.
 */
@Environment(EnvType.CLIENT)
public class CopyToolScreen extends FlatPaScreen {
    private static final int W = 340;

    private static final int H_MODE = 1;
    private static final int H_COPY = 2;
    private static final int H_DESELECT = 3;
    private static final int H_TURN = 4;
    private static final int H_MIRROR = 5;
    private static final int H_AIR = 6;
    private static final int H_SMOOTH = 7;
    private static final int H_FIT = 8;
    private static final int H_BUILD = 9;
    private static final int H_LAST = 10;
    private static final int H_CLEAR = 11;
    private static final int H_UNDO = 12;
    private static final int H_CLOSE = 13;
    private static final int S_SIDE = 1;
    private static final int S_HEIGHT = 2;

    private static final String[] FITS = {"Repeat", "Fit whole copies", "Stretch one"};
    private static final String[] TURNS = {"Not turned", "Turned 90°", "Turned 180°", "Turned 270°"};

    public CopyToolScreen() {
        super(Text.literal("Copy Tool"));
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    private static String pixels(int px) {
        return px + " px" + (px != 0 && px % 16 == 0 ? " (" + px / 16 + (Math.abs(px) == 16 ? " block)" : " blocks)") : "");
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        int mode = CopyToolClient.mode;
        boolean paste = mode == CopyToolClient.MODE_PASTE;
        boolean curve = mode == CopyToolClient.MODE_CURVE;
        int h = 7 + 12 + 21 + 14 + (paste ? 21 : 0) + (curve ? 21 + 21 + 16 + 16 : 0) + 24;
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
        for (int i = 0; i < CopyToolClient.MODES.length; i++) {
            int bw = textWidth(CopyToolClient.MODES[i]) + 14;
            button(c, mx, my, CopyToolClient.MODES[i], bx, y, bw, 16, mode == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true,
                    H_MODE, i);
            bx += bw + 3;
        }
        String held = CopyToolClient.copied == null ? "nothing copied" : "holding " + CopyToolClient.copied[0] + " × "
                + CopyToolClient.copied[1] + " × " + CopyToolClient.copied[2];
        c.drawText(textRenderer, held, x + w - textWidth(held), y + 4, FlatUi.TEXT_FAINT, false);
        y += 21;
        c.drawText(textRenderer, trim(CopyToolClient.describe(), w), x, y, FlatUi.TEXT_DIM, false);
        y += 14;

        if (paste) {
            bx = x;
            bx += flat(c, mx, my, TURNS[CopyToolClient.turn & 3], bx, y, false, H_TURN, 0);
            bx += flat(c, mx, my, "Mirrored", bx, y, CopyToolClient.mirror, H_MIRROR, 0);
            flat(c, mx, my, "Clears what is in the way", bx, y, CopyToolClient.air, H_AIR, 0);
            y += 21;
        }
        if (curve) {
            bx = x;
            bx += flat(c, mx, my, "Smooth", bx, y, CopyToolClient.smooth, H_SMOOTH, 1);
            bx += flat(c, mx, my, "Whole blocks", bx, y, !CopyToolClient.smooth, H_SMOOTH, 0);
            c.drawText(textRenderer, trim(CopyToolClient.smooth ? "bent pixel by pixel (makes shapes)" : "every block stays a block", x + w - bx - 4),
                    bx + 4, y + 4, FlatUi.TEXT_FAINT, false);
            y += 21;
            bx = x;
            for (int i = 0; i < FITS.length; i++) {
                bx += flat(c, mx, my, FITS[i], bx, y, CopyToolClient.fit == i, H_FIT, i);
            }
            bx += 6;
            bx += flat(c, mx, my, TURNS[CopyToolClient.curveTurn & 3], bx, y, false, H_TURN, 1);
            flat(c, mx, my, "Mirrored", bx, y, CopyToolClient.curveMirror, H_MIRROR, 1);
            y += 21;
            slider(c, mx, my, S_SIDE, "Beside", 40, CopyToolClient.side, -64, 64, pixels(CopyToolClient.side), x, y, w);
            y += 16;
            slider(c, mx, my, S_HEIGHT, "Raised", 40, CopyToolClient.height, -64, 64, pixels(CopyToolClient.height), x, y, w);
        }

        int by = y0 + h - 22;
        bx = x;
        if (mode == CopyToolClient.MODE_COPY) {
            button(c, mx, my, "Copy", bx, by, 44, 16, FlatUi.ButtonStyle.PRIMARY, CopyToolClient.selected(), H_COPY, 0);
            bx += 48;
            button(c, mx, my, "Deselect", bx, by, 54, 16, FlatUi.ButtonStyle.GHOST, CopyToolClient.selected(), H_DESELECT, 0);
        } else if (curve) {
            button(c, mx, my, "Build", bx, by, 44, 16, FlatUi.ButtonStyle.PRIMARY, CopyToolClient.canBuild(), H_BUILD, 0);
            bx += 48;
            button(c, mx, my, "Remove last point", bx, by, 96, 16, FlatUi.ButtonStyle.FLAT, !CopyToolClient.points.isEmpty(), H_LAST, 0);
            bx += 100;
            button(c, mx, my, "Clear points", bx, by, 70, 16, FlatUi.ButtonStyle.GHOST, !CopyToolClient.points.isEmpty(), H_CLEAR, 0);
        }
        button(c, mx, my, "Close", x0 + W - 8 - 40, by, 40, 16, FlatUi.ButtonStyle.GHOST, true, H_CLOSE, 0);
        button(c, mx, my, "Undo", x0 + W - 8 - 40 - 2 - 40, by, 40, 16, FlatUi.ButtonStyle.FLAT, true, H_UNDO, 0);
    }

    /** A text-sized button, lit when {@code on}; returns the width it took. */
    private int flat(DrawContext c, int mx, int my, String label, int x, int y, boolean on, int id, int arg) {
        int bw = textWidth(label) + 12;
        button(c, mx, my, label, x, y, bw, 16, on ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, id, arg);
        return bw + 3;
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_MODE -> CopyToolClient.mode = arg;
            case H_COPY -> {
                CopyToolClient.copy();
                CopyToolClient.mode = CopyToolClient.MODE_PASTE;
                close();
            }
            case H_DESELECT -> CopyToolClient.deselect();
            case H_TURN -> {
                if (arg == 0) {
                    CopyToolClient.turn = (CopyToolClient.turn + 1) & 3;
                } else {
                    CopyToolClient.curveTurn = (CopyToolClient.curveTurn + 1) & 3;
                }
            }
            case H_MIRROR -> {
                if (arg == 0) {
                    CopyToolClient.mirror = !CopyToolClient.mirror;
                } else {
                    CopyToolClient.curveMirror = !CopyToolClient.curveMirror;
                }
            }
            case H_AIR -> CopyToolClient.air = !CopyToolClient.air;
            case H_SMOOTH -> CopyToolClient.smooth = arg == 1;
            case H_FIT -> CopyToolClient.fit = arg;
            case H_BUILD -> {
                CopyToolClient.build();
                close();
            }
            case H_LAST -> CopyToolClient.removeLast();
            case H_CLEAR -> CopyToolClient.clearPoints();
            case H_UNDO -> CopyToolClient.undo();
            case H_CLOSE -> close();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_SIDE) {
            CopyToolClient.side = value;
        } else if (key == S_HEIGHT) {
            CopyToolClient.height = value;
        }
    }
}
