package com.stationannouncer.client.mtraddon.cab;

import com.stationannouncer.client.mtraddon.AddonClientConfig;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

/**
 * "Where do you work this train?" — opens when a guard key boards a train (CONDUCTOR_PLAN.md,
 * Thomas: the player picks on boarding). Two big choices, middle car (NYCT) or rear cab; 1 / 2
 * pick from the keyboard (inside a screen the hotbar never switches, so the key stays in hand);
 * Esc keeps the highlighted (last) choice. "Always" stops asking ({@code cabGuardSpotAsk}).
 */
@Environment(EnvType.CLIENT)
public final class GuardSpotScreen extends Screen {
    private int chosen;
    private int[] middleBox = new int[4];
    private int[] rearBox = new int[4];
    private int[] alwaysBox = new int[4];

    public GuardSpotScreen(int current) {
        super(Text.translatable("gui.station_announcer.guard_spot.title"));
        this.chosen = current;
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void render(DrawContext c, int mouseX, int mouseY, float delta) {
        c.fill(0, 0, width, height, 0x66000000);
        int w = Math.min(260, width - 16);
        int h = 112;
        int x = (width - w) / 2;
        int y = (height - h) / 2;
        FlatUi.pane(c, x, y, w, h);
        FlatUi.heading(c, textRenderer, title.getString(), x + 8, y + 7);
        int bw = (w - 24) / 2;
        int by = y + 24;
        int bh = 52;
        option(c, x + 8, by, bw, bh, 0, "gui.station_announcer.guard_spot.middle",
                "gui.station_announcer.guard_spot.middle_hint", mouseX, mouseY);
        middleBox = new int[]{x + 8, by, bw, bh};
        option(c, x + 16 + bw, by, bw, bh, 1, "gui.station_announcer.guard_spot.rear",
                "gui.station_announcer.guard_spot.rear_hint", mouseX, mouseY);
        rearBox = new int[]{x + 16 + bw, by, bw, bh};
        boolean ask = AddonClientConfig.get().cabGuardSpotAsk;
        String always = Text.translatable(ask ? "gui.station_announcer.guard_spot.ask_on"
                : "gui.station_announcer.guard_spot.ask_off").getString();
        int aw = textRenderer.getWidth(always) + 12;
        FlatUi.button(c, textRenderer, always, x + 8, y + h - 24, aw, 16, mouseX, mouseY, FlatUi.ButtonStyle.GHOST);
        alwaysBox = new int[]{x + 8, y + h - 24, aw, 16};
        String hint = Text.translatable("gui.station_announcer.guard_spot.keys").getString();
        c.drawText(textRenderer, hint, x + w - 8 - textRenderer.getWidth(hint), y + h - 20, 0xFF8A8F98, false);
    }

    private void option(DrawContext c, int x, int y, int w, int h, int spot, String label, String hint, int mx, int my) {
        boolean selected = chosen == spot;
        FlatUi.button(c, textRenderer, "", x, y, w, h, mx, my,
                selected ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT);
        String name = (spot + 1) + "  " + Text.translatable(label).getString();
        c.drawText(textRenderer, name, x + 8, y + 8, 0xFFFFFFFF, false);
        int ty = y + 22;
        for (var line : textRenderer.wrapLines(Text.translatable(hint), w - 16)) {
            if (ty > y + h - 9) {
                break;
            }
            c.drawText(textRenderer, line, x + 8, ty, 0xFFC8CCD2, false);
            ty += 10;
        }
    }

    private static boolean in(int[] box, double mx, double my) {
        return FlatUi.inside(mx, my, box[0], box[1], box[2], box[3]);
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (in(middleBox, mx, my)) {
            pick(CabSeat.SPOT_MIDDLE);
            return true;
        }
        if (in(rearBox, mx, my)) {
            pick(CabSeat.SPOT_REAR);
            return true;
        }
        if (in(alwaysBox, mx, my)) {
            AddonClientConfig config = AddonClientConfig.get();
            config.cabGuardSpotAsk = !config.cabGuardSpotAsk;
            AddonClientConfig.persist();
            return true;
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == GLFW.GLFW_KEY_1 || keyCode == GLFW.GLFW_KEY_KP_1) {
            pick(CabSeat.SPOT_MIDDLE);
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_2 || keyCode == GLFW.GLFW_KEY_KP_2) {
            pick(CabSeat.SPOT_REAR);
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
            pick(chosen);
            return true;
        }
        if (keyCode == GLFW.GLFW_KEY_LEFT || keyCode == GLFW.GLFW_KEY_RIGHT) {
            chosen = 1 - chosen;
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public void close() {
        CabSeat.chooseGuardSpot(chosen); // Esc keeps the highlighted (last) choice
        super.close();
    }

    private void pick(int spot) {
        chosen = spot;
        close();
    }
}
