package com.stationannouncer.client.gui;

import com.stationannouncer.client.ClientConfig;
import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import org.lwjgl.glfw.GLFW;

/**
 * One Esc rule for every editor: when Esc would close an editor that has
 * unsaved changes, ask Save / Discard / Keep editing (or do what the player
 * chose with "don't ask again", {@link ClientConfig#escapeAction}).
 *
 * <p>An editor implements {@link Guarded} and calls {@link #requestClose} where
 * its Esc used to close. The prompt is drawn OVER the editor through Fabric's
 * per-screen events, so the editor's own state is never re-initialised.</p>
 */
@Environment(EnvType.CLIENT)
public final class EscGuard {
    /** An editor that can lose work on Esc. */
    public interface Guarded {
        /** True when closing now would throw edits away. */
        boolean hasUnsavedChanges();

        /** Saves and closes (may stay open when the save is refused). */
        void saveAndClose();

        /** Closes without saving. */
        void discardAndClose();
    }

    private static final int W = 236;
    private static final int H = 78;

    /** The screen currently showing the prompt, or null. */
    private static Screen asking;
    private static boolean dontAsk;

    private EscGuard() {
    }

    public static void install() {
        ScreenEvents.AFTER_INIT.register((client, screen, w, h) -> {
            if (!(screen instanceof Guarded)) {
                return;
            }
            ScreenEvents.afterRender(screen).register((s, c, mx, my, delta) -> {
                if (asking == s) {
                    render(c, client.textRenderer, s, mx, my);
                }
            });
            ScreenMouseEvents.allowMouseClick(screen).register((s, mx, my, button) -> {
                if (asking != s) {
                    return true;
                }
                click(s, mx, my);
                return false;
            });
            ScreenMouseEvents.allowMouseScroll(screen).register((s, mx, my, h1, v) -> asking != s);
            ScreenKeyboardEvents.allowKeyPress(screen).register((s, key, scan, mods) -> {
                if (asking != s) {
                    return true;
                }
                if (key == GLFW.GLFW_KEY_ESCAPE) {
                    asking = null; // Esc on the prompt = keep editing
                } else if (key == GLFW.GLFW_KEY_ENTER || key == GLFW.GLFW_KEY_KP_ENTER) {
                    choose(s, "save");
                }
                return false;
            });
            ScreenEvents.remove(screen).register(s -> {
                if (asking == s) {
                    asking = null;
                }
            });
        });
    }

    /**
     * Call where Esc would close the editor. Closes at once when nothing
     * changed; otherwise follows the player's Esc setting.
     */
    public static void requestClose(Screen screen) {
        Guarded guarded = (Guarded) screen;
        if (!guarded.hasUnsavedChanges()) {
            guarded.discardAndClose();
            return;
        }
        switch (ClientConfig.get().escapeAction) {
            case "save" -> guarded.saveAndClose();
            case "discard" -> guarded.discardAndClose();
            default -> {
                asking = screen;
                dontAsk = false;
            }
        }
    }

    /** True while the prompt is up on this screen (editors can skip their own hover effects). */
    public static boolean isAsking(Screen screen) {
        return asking == screen;
    }

    // ------------------------------------------------------------- drawing

    private static int left(Screen s) {
        return (s.width - W) / 2;
    }

    private static int top(Screen s) {
        return (s.height - H) / 2;
    }

    private static void render(DrawContext c, TextRenderer font, Screen s, int mx, int my) {
        c.getMatrices().push();
        c.getMatrices().translate(0, 0, 500);
        FlatUi.rect(c, 0, 0, s.width, s.height, 0x99000000);
        int x = left(s);
        int y = top(s);
        FlatUi.rect(c, x, y, W, H, FlatUi.PANE);
        FlatUi.outline(c, x, y, W, H, FlatUi.BORDER_STRONG);
        c.drawText(font, "Unsaved changes", x + 10, y + 9, FlatUi.TEXT, false);
        c.drawText(font, "Save them before closing?", x + 10, y + 21, FlatUi.TEXT_DIM, false);
        int by = y + 36;
        FlatUi.button(c, font, "Save", x + 10, by, 66, 18, mx, my, FlatUi.ButtonStyle.PRIMARY);
        FlatUi.button(c, font, "Discard", x + 82, by, 66, 18, mx, my, FlatUi.ButtonStyle.DANGER);
        FlatUi.button(c, font, "Keep editing", x + 154, by, 72, 18, mx, my, FlatUi.ButtonStyle.FLAT);
        int cy = y + 61;
        FlatUi.rect(c, x + 10, cy, 9, 9, FlatUi.INPUT);
        FlatUi.outline(c, x + 10, cy, 9, 9, dontAsk ? FlatUi.ACCENT : FlatUi.BORDER_STRONG);
        if (dontAsk) {
            FlatUi.rect(c, x + 12, cy + 2, 5, 5, FlatUi.ACCENT);
        }
        c.drawText(font, "Don't ask again (Settings → Esc in editors)", x + 24, cy + 1, FlatUi.TEXT_DIM, false);
        c.getMatrices().pop();
    }

    private static void click(Screen s, double mx, double my) {
        int x = left(s);
        int y = top(s);
        int by = y + 36;
        if (FlatUi.inside(mx, my, x + 10, by, 66, 18)) {
            choose(s, "save");
        } else if (FlatUi.inside(mx, my, x + 82, by, 66, 18)) {
            choose(s, "discard");
        } else if (FlatUi.inside(mx, my, x + 154, by, 72, 18)) {
            asking = null;
        } else if (FlatUi.inside(mx, my, x + 8, y + 58, W - 16, 14)) {
            dontAsk = !dontAsk;
        } else if (!FlatUi.inside(mx, my, x, y, W, H)) {
            asking = null; // click outside = keep editing
        }
    }

    private static void choose(Screen s, String action) {
        asking = null;
        if (dontAsk) {
            ClientConfig.get().escapeAction = action;
            ClientConfig.persist();
        }
        Guarded guarded = (Guarded) s;
        if ("save".equals(action)) {
            guarded.saveAndClose();
        } else {
            guarded.discardAndClose();
        }
    }
}
