package com.stationannouncer.client.mtraddon;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.mtraddon.AddonNetworking;
import com.stationannouncer.mtraddon.LiftDoorSides;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import org.mtr.core.data.Lift;

/**
 * Feature 3's editor, opened by the "Door sides…" button on MTR's lift
 * customization screen: which of the cab's four sides (front = MTR's -Z in cab
 * space, back, left, right) have doors. Which sides actually open at a given
 * floor stays automatic — a side's doors only open when that floor's landing is
 * in front of them, so this simply declares where doors EXIST.
 *
 * <p>Saving all-off is prevented per spec: Done with nothing ticked falls back
 * to front-only. "Use MTR default" clears the config entirely (mask 0), giving
 * back stock behavior (front + back when double-sided). The server validates op
 * level like every other addon packet.</p>
 */
@Environment(EnvType.CLIENT)
public class LiftDoorSidesScreen extends FlatFormScreen {
    private static final int H_SIDE = 1;
    private static final int H_RESET = 2;

    private final Lift lift;
    private final Screen parent;
    private final boolean hadConfig;
    private boolean front;
    private boolean back;
    private boolean left;
    private boolean right;

    public LiftDoorSidesScreen(Lift lift, Screen parent) {
        super(Text.translatable("gui.station_announcer.lift_doors.title"), 260);
        this.lift = lift;
        this.parent = parent;

        LiftDoorSides current = ClientLiftDoors.get(lift.getId());
        this.hadConfig = current != null;
        if (current != null) {
            front = current.front();
            back = current.back();
            left = current.left();
            right = current.right();
        } else {
            // Stock MTR behavior for an unconfigured lift.
            front = true;
            back = lift.getIsDoubleSided();
            left = false;
            right = false;
        }
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        toggle(c, mx, my, Text.translatable("gui.station_announcer.lift_doors.front").getString(), front, x, y, w, H_SIDE, 0);
        y += ROW - 2;
        toggle(c, mx, my, Text.translatable("gui.station_announcer.lift_doors.back").getString(), back, x, y, w, H_SIDE, 1);
        y += ROW - 2;
        toggle(c, mx, my, Text.translatable("gui.station_announcer.lift_doors.left").getString(), left, x, y, w, H_SIDE, 2);
        y += ROW - 2;
        toggle(c, mx, my, Text.translatable("gui.station_announcer.lift_doors.right").getString(), right, x, y, w, H_SIDE, 3);
        y += ROW;
        y = note(c, Text.translatable("gui.station_announcer.lift_doors.hint"), x, y, w, FlatUi.TEXT_FAINT);
        y = note(c, Text.translatable("gui.station_announcer.lift_doors.hint2"), x, y, w, FlatUi.TEXT_FAINT);
        y += 3;
        button(c, mx, my, trim(Text.translatable("gui.station_announcer.lift_doors.reset").getString(), w - 8),
                x, y, w, 15, FlatUi.ButtonStyle.FLAT, hadConfig, H_RESET, 0);
        return y + ROW;
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_RESET) {
            send(0); // mask 0 clears the config → stock MTR behavior
            close();
        } else if (id == H_SIDE) {
            switch (arg) {
                case 0 -> front = !front;
                case 1 -> back = !back;
                case 2 -> left = !left;
                default -> right = !right;
            }
        }
    }

    @Override
    protected String state() {
        return "" + front + back + left + right;
    }

    @Override
    protected boolean save() {
        // Prevent all-off (an unenterable box): fall back to front, per spec.
        int mask = new LiftDoorSides(front, back, left, right).mask();
        if (mask == 0) {
            mask = LiftDoorSides.MASK_FRONT;
        }
        send(mask);
        return true;
    }

    private void send(int mask) {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeLong(lift.getId());
        buf.writeByte(mask);
        ClientPlayNetworking.send(AddonNetworking.UPDATE_LIFT_DOORS_C2S, buf);
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
