package com.stationannouncer.client.mtr;

import com.stationannouncer.client.gui.FlatFormScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.mtr.CreatorSettings;
import com.stationannouncer.mtr.ItemElStructureCreator;
import com.stationannouncer.mtr.ItemPillarCreator;
import com.stationannouncer.mtr.MtrPillars;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;

import java.util.List;

/**
 * Settings for the rail-following creators (right-click in the air): width
 * and bent spacing for both, column style and cross-girder toggle for the
 * El Structure Creator. The right half is a live 3D preview of one span,
 * rebuilt whenever a control changes; drag it to turn it. Done sends the
 * values to the server, which writes them into the held item's NBT.
 */
@Environment(EnvType.CLIENT)
public class CreatorSettingsScreen extends FlatFormScreen {
    private static final int H_COLUMNS = 1;
    private static final int H_GIRDER = 2;
    private static final int S_WIDTH = 1;
    private static final int S_SPACING = 2;

    private final Hand hand;
    private final boolean structure;
    private final BlockState material;
    private int deckWidth;
    private int spacing;
    private boolean lattice;
    private boolean girder;

    private List<CreatorPreview.Cell> scene = List.of();
    private float yaw = 35;
    private boolean dragging;
    private int previewX;
    private int previewY;
    private int previewSize;
    private long lastFrame;

    public CreatorSettingsScreen(Hand hand, ItemStack stack) {
        super(Text.translatable("gui.station_announcer.creator.title"), 340);
        this.hand = hand;
        this.structure = stack.getItem() instanceof ItemElStructureCreator;
        int defaultWidth = ItemElStructureCreator.DEFAULT_WIDTH;
        int defaultSpacing = ItemElStructureCreator.DEFAULT_SPACING;
        BlockState saved = Blocks.STONE_BRICKS.getDefaultState();
        if (stack.getItem() instanceof ItemPillarCreator pillar) {
            defaultWidth = pillar.width;
            defaultSpacing = pillar.spacing;
            BlockState picked = pillar.savedMaterial(stack);
            if (picked != null && !picked.isAir()) {
                saved = picked;
            }
        }
        this.material = saved;
        this.deckWidth = CreatorSettings.width(stack, defaultWidth);
        this.spacing = CreatorSettings.spacing(stack, defaultSpacing);
        this.lattice = CreatorSettings.lattice(stack);
        this.girder = CreatorSettings.girder(stack);
        rebuild();
    }

    private void rebuild() {
        scene = structure
                ? CreatorPreview.structure(deckWidth, spacing, lattice, girder)
                : CreatorPreview.pillars(deckWidth, spacing, material);
    }

    @Override
    protected int body(DrawContext c, int mx, int my, int x, int y, int w) {
        // Controls on the left, one span of the result on the right (as big as a short window allows).
        int size = Math.max(60, Math.min(190, Math.min(w / 2, height - 8 - 45 - 14)));
        int left = w - size - 8;
        int top = y;
        sliderRow(c, mx, my, S_WIDTH, Text.translatable("gui.station_announcer.creator.width", deckWidth), 48,
                (deckWidth - 1) / 2, 0, (CreatorSettings.MAX_WIDTH - 1) / 2, x, y, left);
        y += ROW;
        sliderRow(c, mx, my, S_SPACING, Text.translatable("gui.station_announcer.creator.spacing", spacing), 48,
                spacing, CreatorSettings.MIN_SPACING, CreatorSettings.MAX_SPACING, x, y, left);
        y += ROW;
        if (structure) {
            cycle(c, mx, my, Text.translatable("gui.station_announcer.creator.columns").getString(),
                    Text.translatable(lattice ? "gui.station_announcer.creator.lattice"
                            : "gui.station_announcer.creator.box").getString(), x, y, left, true, H_COLUMNS, 0);
            y += ROW;
            toggle(c, mx, my, Text.translatable("gui.station_announcer.creator.girder").getString(), girder,
                    x, y, left, H_GIRDER, 0);
            y += ROW;
        }

        int px = x + w - size;
        FlatUi.rect(c, px, top, size, size, 0xFF1C1C22);
        FlatUi.outline(c, px, top, size, size, FlatUi.BORDER_STRONG);
        if (!measuring()) {
            previewX = px;
            previewY = top;
            previewSize = size;
            long now = System.currentTimeMillis();
            if (!dragging && lastFrame != 0) {
                yaw += Math.min(100, now - lastFrame) * 0.008f; // 0.4° a tick
            }
            lastFrame = now;
            CreatorPreview.render(c, px + 4, top + 4, size - 8, size - 8, scene, yaw);
        }
        c.drawText(textRenderer, Text.translatable("gui.station_announcer.creator.preview_hint"), px, top + size + 3,
                FlatUi.TEXT_FAINT, false);
        return Math.max(y, top + size + 13);
    }

    @Override
    protected void onPress(int id, int arg) {
        if (id == H_COLUMNS) {
            lattice = !lattice;
        } else if (id == H_GIRDER) {
            girder = !girder;
        }
        rebuild();
    }

    @Override
    protected void onSlider(int key, int value) {
        if (key == S_WIDTH) {
            deckWidth = 2 * value + 1;
        } else if (key == S_SPACING) {
            spacing = value;
        }
        rebuild();
    }

    @Override
    protected String state() {
        return deckWidth + " " + spacing + " " + lattice + " " + girder;
    }

    @Override
    protected boolean save() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(hand == Hand.OFF_HAND);
        buf.writeInt(deckWidth);
        buf.writeInt(spacing);
        buf.writeBoolean(lattice);
        buf.writeBoolean(girder);
        ClientPlayNetworking.send(MtrPillars.UPDATE_CREATOR_C2S, buf);
        return true;
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == 0 && FlatUi.inside(mouseX, mouseY, previewX, previewY, previewSize, previewSize)
                && inBody(mouseX, mouseY)) {
            dragging = true;
            return true;
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        if (dragging) {
            yaw += (float) deltaX * 1.5f;
            return true;
        }
        return super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        dragging = false;
        return super.mouseReleased(mouseX, mouseY, button);
    }
}
