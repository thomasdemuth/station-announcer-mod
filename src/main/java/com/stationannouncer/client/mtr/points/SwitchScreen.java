package com.stationannouncer.client.mtr.points;

import com.stationannouncer.client.gui.EscGuard;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtraddon.signal.PointsEngine;
import com.stationannouncer.mtraddon.signal.SignalEngine;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import org.mtr.core.data.Position;
import org.mtr.core.data.Rail;
import org.mtr.core.tool.Vector;

/**
 * One switch's settings, opened by brush-clicking its orb: throw time, which track's trains go first, and a lever.
 * Every way through the switch has a colour; the plan at the top and the track itself (drawn in that colour while
 * the screen is open) show which one a button means. The panel sits low so the switch stays in view.
 */
@Environment(EnvType.CLIENT)
public class SwitchScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 300;
    private static final int PLAN_H = 54;

    private static final int H_PRIORITY = 1;
    private static final int H_ASK = 2;
    private static final int H_SAVE = 3;
    private static final int H_CANCEL = 4;
    private static final int S_THROW = 1;

    private final Position node;
    private final Position end;
    private Points points;
    private int throwSeconds;
    private int priority;
    private int ask = -1;
    private final int savedThrow;
    private final int savedPriority;

    public SwitchScreen(Points points) {
        super(Text.literal("Switch"));
        this.points = points;
        this.node = points.position;
        this.end = points.getExitEnd(0);
        this.throwSeconds = points.setThrow;
        this.priority = points.setPriority < points.exits.size() ? points.setPriority : -1;
        this.savedThrow = throwSeconds;
        this.savedPriority = priority;
    }

    @Override
    public boolean hasUnsavedChanges() {
        return throwSeconds != savedThrow || priority != savedPriority || ask >= 0;
    }

    @Override
    public void saveAndClose() {
        save();
    }

    @Override
    public void discardAndClose() {
        close();
    }

    @Override
    public void removed() {
        SwitchOrbs.previewPoints = null;
        SwitchOrbs.previewBranch = -1;
        super.removed();
    }

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        Points live = PointsState.find(node, end);
        if (live != null) {
            points = live;
        }
        int count = points.exits.size();
        String[] names = SwitchOrbs.branchNames(points);
        // The switch can lose a route while the screen is open (rail removed): forget choices it no longer has.
        if (priority >= count) {
            priority = -1;
        }
        if (ask >= count) {
            ask = -1;
        }
        int w = W - 16;

        String status = (count == 3 ? "3-way switch · " : "Switch · ")
                + (points.target != points.current ? "moving to " + names[Math.min(points.target, count - 1)].toLowerCase()
                : "set " + names[Math.min(points.current, count - 1)].toLowerCase())
                + (points.block ? ". A point machine block next to it controls it: its settings win." : "");
        String help = priority < 0
                ? "When two trains want the switch, the nearer one gets it."
                : "Trains taking the " + names[priority].toLowerCase() + " track get the switch first; others wait for them.";
        int h = 7 + 12 + lines(status, w) * 10 + 4 + PLAN_H + 6 + 18 + 20 + lines(help, w) * 10 + 4 + 20 + 26;
        int x0 = (width - W) / 2;
        int y0 = Math.max(4, height - h - 10);
        FlatUi.rect(c, x0, y0, W, h, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, h, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        c.drawText(textRenderer, node.getX() + ", " + node.getY() + ", " + node.getZ(),
                x + textWidth(title.getString()) + 6, y, FlatUi.TEXT_FAINT, false);
        y += 12;
        y = wrap(c, status, x, y, w, FlatUi.TEXT_DIM) + 4;

        // Which way a button means: hovered first, else the priority track, else where the switch is set.
        int hoveredBranch = -1;
        int planY = y;
        y += PLAN_H + 6;

        slider(c, mx, my, S_THROW, "Throw time", 74, throwSeconds + 1, 0, PointsEngine.MAX_THROW_SECONDS + 1,
                throwSeconds < 0 ? "Server default" : throwSeconds == 0 ? "Instant" : throwSeconds + " s", x, y, w);
        y += 18;

        c.drawText(textRenderer, "Goes first", x, y + 4, FlatUi.TEXT_DIM, false);
        int bx = x + 62;
        String nearest = "Nearest train";
        int nw = textWidth(nearest) + 10;
        button(c, mx, my, nearest, bx, y, nw, 16, priority < 0 ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                true, H_PRIORITY, 0);
        bx += nw + 3;
        for (int i = 0; i < count; i++) {
            int bw = textWidth(names[i]) + 18;
            if (button(c, mx, my, names[i], bx + 8, y, bw - 8, 16,
                    priority == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_PRIORITY, i + 1)) {
                hoveredBranch = i;
            }
            FlatUi.rect(c, bx, y + 4, 6, 8, SwitchOrbs.BRANCH_COLOURS[i % SwitchOrbs.BRANCH_COLOURS.length]);
            bx += bw + 3;
        }
        y += 20;
        y = wrap(c, help, x, y, w, FlatUi.TEXT_FAINT) + 4;

        c.drawText(textRenderer, "Set now", x, y + 4, FlatUi.TEXT_DIM, false);
        bx = x + 62;
        for (int i = 0; i < count; i++) {
            int bw = textWidth(names[i]) + 18;
            if (button(c, mx, my, names[i], bx + 8, y, bw - 8, 16,
                    ask == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, H_ASK, i)) {
                hoveredBranch = i;
            }
            FlatUi.rect(c, bx, y + 4, 6, 8, SwitchOrbs.BRANCH_COLOURS[i % SwitchOrbs.BRANCH_COLOURS.length]);
            bx += bw + 3;
        }

        int shown = hoveredBranch >= 0 ? hoveredBranch : ask >= 0 ? ask : priority >= 0 ? priority
                : Math.min(points.target, count - 1);
        SwitchOrbs.previewPoints = points;
        SwitchOrbs.previewBranch = shown;
        plan(c, x, planY, w, PLAN_H, names, shown);

        int by = y0 + h - 22;
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, true, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 48 - 4 - 48, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
        c.drawText(textRenderer, trim("Shown on the track too", w - 110), x, by + 4,
                FlatUi.TEXT_FAINT, false);
    }

    /** Plan of the switch seen from above, toe on the left: every way in its colour, the one in question bold. */
    private void plan(DrawContext c, int x, int y, int w, int h, String[] names, int shown) {
        FlatUi.rect(c, x, y, w, h, 0xFF0E0E11);
        FlatUi.outline(c, x, y, w, h, FlatUi.BORDER);
        int count = points.exits.size();
        double fx = points.angle.cos;
        double fz = points.angle.sin;
        double length = 0;
        double spread = 1;
        double[][][] lines = new double[count][][];
        for (int i = 0; i < count; i++) {
            Rail rail = points.exits.get(i);
            double l = Math.min(30, rail.railMath.getLength());
            int samples = Math.max(2, (int) Math.ceil(l));
            Vector origin = SignalEngine.point(rail, points.position, 0);
            lines[i] = new double[samples + 1][];
            for (int k = 0; k <= samples; k++) {
                Vector p = SignalEngine.point(rail, points.position, l * k / samples);
                double dx = p.x - origin.x;
                double dz = p.z - origin.z;
                double along = dx * fx + dz * fz;
                double lateral = dx * -fz + dz * fx;
                lines[i][k] = new double[]{along, lateral};
                length = Math.max(length, along);
                spread = Math.max(spread, Math.abs(lateral));
            }
        }
        int pad = 8;
        double sx = (w - 2 * pad - 70) / Math.max(1, length);
        double sy = Math.min(sx, (h / 2.0 - pad) / spread);
        int cx = x + pad;
        int cy = y + h / 2;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < count; i++) {
                boolean bold = i == shown;
                if ((pass == 1) != bold) {
                    continue;
                }
                int colour = SwitchOrbs.BRANCH_COLOURS[i % SwitchOrbs.BRANCH_COLOURS.length];
                int drawn = bold ? colour : (colour & 0x00FFFFFF) | 0x70000000;
                int size = bold ? 3 : 2;
                double[] last = null;
                for (double[] point : lines[i]) {
                    if (last != null) {
                        int steps = (int) Math.max(1, Math.hypot((point[0] - last[0]) * sx, (point[1] - last[1]) * sy));
                        for (int s = 0; s <= steps; s++) {
                            double t = s / (double) steps;
                            int px = cx + (int) Math.round((last[0] + (point[0] - last[0]) * t) * sx);
                            int py = cy + (int) Math.round((last[1] + (point[1] - last[1]) * t) * sy);
                            FlatUi.rect(c, px, py - size / 2, size, size, drawn);
                        }
                    }
                    last = point;
                }
                double[] tip = lines[i][lines[i].length - 1];
                int lx = cx + (int) Math.round(tip[0] * sx) + 5;
                int ly = cy + (int) Math.round(tip[1] * sy) - 4;
                ly = Math.max(y + 2, Math.min(y + h - 10, ly));
                c.drawText(textRenderer, names[i], lx, ly, bold ? colour : FlatUi.TEXT_FAINT, false);
            }
        }
        // The toe, where the blades are
        FlatUi.rect(c, cx - 2, cy - 2, 4, 4, FlatUi.TEXT);
    }

    private int lines(String text, int w) {
        return Math.max(1, textRenderer.wrapLines(Text.literal(text), w).size());
    }

    private int wrap(DrawContext c, String text, int x, int y, int w, int color) {
        for (OrderedText line : textRenderer.wrapLines(Text.literal(text), w)) {
            c.drawText(textRenderer, line, x, y, color, false);
            y += 10;
        }
        return y;
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_PRIORITY -> priority = arg - 1;
            case H_ASK -> ask = ask == arg ? -1 : arg;
            case H_SAVE -> save();
            case H_CANCEL -> close();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_THROW) {
            throwSeconds = value - 1;
        }
    }

    @Override
    protected boolean onEnter() {
        save();
        return true;
    }

    private void save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeLong(node.getX());
        buf.writeLong(node.getY());
        buf.writeLong(node.getZ());
        buf.writeLong(end.getX());
        buf.writeLong(end.getY());
        buf.writeLong(end.getZ());
        buf.writeVarInt(throwSeconds + 1);
        buf.writeVarInt(priority + 1);
        buf.writeVarInt(ask + 1);
        ClientPlayNetworking.send(com.stationannouncer.mtr.Points.SWITCH_SETTINGS_C2S, buf);
        close();
    }
}
