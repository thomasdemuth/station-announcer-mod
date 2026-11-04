package com.stationannouncer.client.mtraddon.cab;

import com.stationannouncer.client.mtraddon.FlatUi;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;
import java.util.List;

/**
 * Answering a passenger ({@link CabQuestions}): the question and 2–3 answers. Click one, or press
 * 1–3 here (inside a screen the number keys do not switch the hotbar, so the MTR key stays in the
 * hand). Esc = later (the question stays on the HUD until it runs out).
 */
@Environment(EnvType.CLIENT)
public final class CabQuestionScreen extends Screen {
    private final CabQuestions.Question question;
    private int buttonsX;
    private int buttonsY;
    private int buttonW;

    CabQuestionScreen(CabQuestions.Question question) {
        super(Text.translatable("gui.station_announcer.cab.question.title"));
        this.question = question;
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    @Override
    public void tick() {
        if (CabQuestions.current() != question) {
            close(); // answered elsewhere, ran out, or the train left
        }
    }

    @Override
    public void render(DrawContext c, int mouseX, int mouseY, float delta) {
        c.fill(0, 0, width, height, 0x66000000);
        int w = Math.min(260, width - 16);
        List<OrderedText> lines = textRenderer.wrapLines(Text.literal(question.text), w - 16);
        int h = 30 + lines.size() * 10 + question.answers.length * 20 + 16;
        int x = (width - w) / 2;
        int y = Math.max(8, (height - h) / 2);
        FlatUi.pane(c, x, y, w, h);
        FlatUi.heading(c, textRenderer, Text.translatable("gui.station_announcer.cab.question.title").getString(), x + 8, y + 8);
        if (!question.type.equals(CabQuestions.HOLD)) {
            String left = question.secondsLeft(System.currentTimeMillis()) + "s";
            c.drawText(textRenderer, left, x + w - 8 - textRenderer.getWidth(left), y + 8, 0xFFFFC04D, false);
        }
        int ly = y + 22;
        for (OrderedText line : lines) {
            c.drawText(textRenderer, line, x + 8, ly, FlatUi.TEXT, false);
            ly += 10;
        }
        buttonsX = x + 8;
        buttonsY = ly + 6;
        buttonW = w - 16;
        for (int i = 0; i < question.answers.length; i++) {
            FlatUi.button(c, textRenderer, (i + 1) + "   " + question.answers[i], buttonsX, buttonsY + i * 20, buttonW, 16,
                    mouseX, mouseY, i == 0 ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT);
        }
        String hint = Text.translatable("gui.station_announcer.cab.question.later").getString();
        c.drawText(textRenderer, hint, x + 8, y + h - 12, FlatUi.TEXT_FAINT, false);
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (button == 0) {
            for (int i = 0; i < question.answers.length; i++) {
                if (FlatUi.inside(mx, my, buttonsX, buttonsY + i * 20, buttonW, 16)) {
                    pick(i);
                    return true;
                }
            }
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        int index = switch (keyCode) {
            case GLFW.GLFW_KEY_1, GLFW.GLFW_KEY_KP_1 -> 0;
            case GLFW.GLFW_KEY_2, GLFW.GLFW_KEY_KP_2 -> 1;
            case GLFW.GLFW_KEY_3, GLFW.GLFW_KEY_KP_3 -> 2;
            default -> -1;
        };
        if (index >= 0 && index < question.answers.length) {
            pick(index);
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private void pick(int index) {
        CabQuestions.answer(question, index);
        close();
    }
}
