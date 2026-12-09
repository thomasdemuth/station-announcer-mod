package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatFormScreen;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * A {@link FlatFormScreen} with the shared {@link PlatformPicker} in its body:
 * the list takes clicks and the wheel while the pointer is over it, the form
 * scrolls otherwise.
 */
@Environment(EnvType.CLIENT)
public abstract class PickerFormScreen extends FlatFormScreen {
    protected static final int PANEL = 296;
    /** The picker's width: the panel's inner width. */
    protected static final int PICKER_WIDTH = PANEL - 16;

    protected PlatformPicker picker;

    protected PickerFormScreen(Text title) {
        super(title, PANEL);
    }

    /**
     * Draws the list at {@code y}; {@code reserve} is roughly the height of
     * everything else on the screen, so the list gives up rows in a short window.
     * Returns the y below it.
     */
    protected int pickerRows(DrawContext c, int mx, int my, int x, int y, int reserve) {
        picker.fitTo(height - reserve);
        picker.setPosition(x, y);
        picker.render(c, textRenderer, mx, my);
        return y + picker.getHeight() + 3;
    }

    /** The ticked platforms as a sorted, stable string for {@link #state()}. */
    protected String picked() {
        List<Long> ids = new ArrayList<>(picker.getSelected());
        ids.sort(null);
        return ids.toString();
    }

    /** Writes count + ids, capped, as every PIDS packet does. */
    protected void writePlatforms(PacketByteBuf buf, int max) {
        Set<Long> selected = picker.getSelected();
        int count = Math.min(selected.size(), max);
        buf.writeVarInt(count);
        int written = 0;
        for (long id : selected) {
            if (written++ >= count) {
                break;
            }
            buf.writeLong(id);
        }
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (inBody(mx, my) && picker.mouseClicked(mx, my)) {
            focus(null);
            return true;
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (inBody(mx, my) && picker.mouseScrolled(mx, my, vertical)) {
            return true;
        }
        return super.mouseScrolled(mx, my, horizontal, vertical);
    }
}
