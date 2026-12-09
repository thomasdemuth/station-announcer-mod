package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.EscGuard;
import com.stationannouncer.client.gui.FlatPaScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.PointMachineBlockEntity;
import com.stationannouncer.mtr.Points;
import com.stationannouncer.mtraddon.signal.PointsEngine;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

/**
 * Point machine settings (MTR brush): how long this switch takes to throw,
 * which track's trains go first when two want it, and a lever to set it now.
 * The panel sits low so the switch stays in view.
 */
@Environment(EnvType.CLIENT)
public class PointMachineScreen extends FlatPaScreen implements EscGuard.Guarded {
    private static final int W = 310;
    private static final int H = 150;

    private static final int H_PRIORITY = 1;
    private static final int H_ASK = 2;
    private static final int H_SAVE = 3;
    private static final int H_CANCEL = 4;
    private static final int S_THROW = 1;

    private final PointMachineBlockEntity machine;
    private int throwSeconds;
    private int priority;
    private int ask = -1;
    private final int savedThrow;
    private final int savedPriority;

    public PointMachineScreen(PointMachineBlockEntity machine) {
        super(Text.literal("Point machine"));
        this.machine = machine;
        this.throwSeconds = machine.getThrowSeconds();
        this.priority = machine.getPriority();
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
    protected void draw(DrawContext c, int mx, int my) {
        int x0 = (width - W) / 2;
        int y0 = height - H - 10;
        FlatUi.rect(c, x0, y0, W, H, 0xF0151518);
        FlatUi.outline(c, x0, y0, W, H, FlatUi.BORDER_STRONG);
        int x = x0 + 8;
        int w = W - 16;
        int y = y0 + 7;
        c.drawText(textRenderer, title, x, y, FlatUi.TEXT, false);
        c.drawText(textRenderer, machine.getPos().toShortString(), x + textWidth(title.getString()) + 6, y, FlatUi.TEXT_FAINT, false);
        y += 12;

        int result = machine.getResult();
        boolean bound = PointsEngine.bound(result);
        int count = Math.max(2, PointsEngine.branches(result));
        String status;
        if (!bound) {
            status = "No switch found: put it within 8 blocks of where the tracks split";
        } else {
            int position = PointsEngine.position(result);
            int target = PointsEngine.target(result);
            status = (count == 3 ? "3-way switch · " : "Switch · ")
                    + (target != position ? "moving to " + PointMachineBlockEntity.positionName(target, count)
                    : "set " + PointMachineBlockEntity.positionName(position, count))
                    + (PointsEngine.locked(result) ? " · locked by a train" : "");
        }
        FlatUi.rect(c, x, y + 1, 6, 6, bound ? FlatUi.OK : 0xFFE0B341);
        c.drawText(textRenderer, trim(status, w - 10), x + 10, y, bound ? FlatUi.TEXT_DIM : 0xFFE0B341, false);
        y += 15;

        slider(c, mx, my, S_THROW, "Throw time", 74, throwSeconds + 1, 0, PointsEngine.MAX_THROW_SECONDS + 1,
                throwSeconds < 0 ? "Server default" : throwSeconds == 0 ? "Instant" : throwSeconds + " s", x, y, w);
        y += 18;

        c.drawText(textRenderer, "Goes first", x, y + 4, FlatUi.TEXT_DIM, false);
        int bx = x + 74;
        for (int i = -1; i < count; i++) {
            String label = i < 0 ? "Nearest train" : capital(PointMachineBlockEntity.positionName(i, count)) + " track";
            int bw = textWidth(label) + 10;
            button(c, mx, my, label, bx, y, bw, 16, priority == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                    true, H_PRIORITY, i + 1);
            bx += bw + 3;
        }
        y += 20;
        c.drawText(textRenderer, trim(priority < 0
                ? "When two trains want the switch, the nearer one gets it"
                : "Trains using the " + PointMachineBlockEntity.positionName(priority, count)
                + " track get the switch first; others wait for them", w), x, y, FlatUi.TEXT_FAINT, false);
        y += 13;

        c.drawText(textRenderer, "Set now", x, y + 4, FlatUi.TEXT_DIM, false);
        bx = x + 74;
        for (int i = 0; i < count; i++) {
            String label = capital(PointMachineBlockEntity.positionName(i, count));
            int bw = textWidth(label) + 10;
            button(c, mx, my, label, bx, y, bw, 16, ask == i ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT,
                    bound, H_ASK, i);
            bx += bw + 3;
        }
        c.drawText(textRenderer, trim("or right-click the machine / redstone", w - (bx - x) - 4), bx + 4, y + 4, FlatUi.TEXT_FAINT, false);

        int by = y0 + H - 22;
        button(c, mx, my, "Save", x0 + W - 8 - 48, by, 48, 16, FlatUi.ButtonStyle.PRIMARY, true, H_SAVE, 0);
        button(c, mx, my, "Cancel", x0 + W - 8 - 48 - 4 - 48, by, 48, 16, FlatUi.ButtonStyle.GHOST, true, H_CANCEL, 0);
    }

    private static String capital(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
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
        buf.writeBlockPos(machine.getPos());
        buf.writeVarInt(throwSeconds + 1);
        buf.writeVarInt(ask + 1);
        buf.writeVarInt(priority + 1);
        ClientPlayNetworking.send(Points.UPDATE_POINTS_C2S, buf);
        close();
    }
}
