package com.stationannouncer.client.mtr;

import com.stationannouncer.client.material.MaterialPickerScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.material.MaterialPalette;
import com.stationannouncer.mtr.CurvedCut;
import com.stationannouncer.mtr.CurvedEdgeItem;
import com.stationannouncer.mtr.CurvedEdgeNetworking;
import com.stationannouncer.mtr.CurvedPlatformEdgeBlock;
import com.stationannouncer.mtr.CurvedPlatforms;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.BlockState;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.List;

/**
 * The curved platform edge's picker (right-click the air with the item) and
 * editor (the MTR brush on a placed one): the cut's two end depths, whether
 * auto-placement keeps bending or goes straight, the tactile strip, and the
 * base — concrete that matches the floor (joint lines) or any full block.
 * A top-down preview shows the block between two neighbours carrying the same
 * line on. Esc and Done save; Cancel discards.
 */
@Environment(EnvType.CLIENT)
public class CurvedEdgeScreen extends Screen {
    private static final int HIT_A_DOWN = 1, HIT_A_UP = 2, HIT_B_DOWN = 3, HIT_B_UP = 4, HIT_BOTH_DOWN = 5,
            HIT_BOTH_UP = 6, HIT_MIRROR = 7, HIT_FLAT = 8, HIT_AUTO = 9, HIT_STRIP = 10, HIT_CONCRETE = 11,
            HIT_MATERIAL = 12, HIT_DONE = 13, HIT_CANCEL = 14, HIT_TURN_L = 15, HIT_TURN_R = 16;

    private final @Nullable Hand hand;
    private final @Nullable BlockPos pos;
    /** Stored cut values 0..20 (depth −16..24 px). */
    private int a;
    private int b;
    private boolean straight;
    private boolean strip;
    /** "" = concrete. */
    private String material;
    private Direction facing;
    private final List<int[]> hits = new ArrayList<>();

    private CurvedEdgeScreen(@Nullable Hand hand, @Nullable BlockPos pos, int shape, boolean straight, boolean strip,
                             String material, Direction facing) {
        super(Text.translatable("gui.station_announcer.curved_edge.title"));
        this.hand = hand;
        this.pos = pos;
        this.a = CurvedCut.aOf(shape);
        this.b = CurvedCut.bOf(shape);
        this.straight = straight;
        this.strip = strip;
        this.material = material;
        this.facing = facing;
    }

    public static CurvedEdgeScreen forHand(Hand hand, ItemStack stack) {
        return new CurvedEdgeScreen(hand, null, CurvedEdgeItem.shape(stack), CurvedEdgeItem.straight(stack),
                CurvedEdgeItem.strip(stack), CurvedEdgeItem.material(stack), Direction.NORTH);
    }

    public static @Nullable CurvedEdgeScreen forBlock(BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof CurvedPlatformEdgeBlock)) {
            return null;
        }
        return new CurvedEdgeScreen(null, pos.toImmutable(), CurvedCut.index(state), false,
                CurvedPlatformEdgeBlock.hasStrip(state), CurvedPlatformEdgeBlock.materialOf(state, true),
                state.get(CurvedPlatformEdgeBlock.TRACK_SIDE));
    }

    @Override
    public boolean shouldPause() {
        return false;
    }

    // ---------------------------------------------------------------- render

    @Override
    public void render(DrawContext c, int mx, int my, float delta) {
        hits.clear();
        c.fill(0, 0, width, height, 0xB0000000);
        int w = Math.min(width - 12, 330);
        int h = Math.min(height - 12, 214);
        int x = (width - w) / 2;
        int y = (height - h) / 2;
        FlatUi.rect(c, x, y, w, h, FlatUi.GROUND);
        FlatUi.outline(c, x, y, w, h, FlatUi.BORDER_STRONG);
        String title = Text.translatable(pos != null ? "gui.station_announcer.curved_edge.title_block"
                : "gui.station_announcer.curved_edge.title").getString();
        c.drawText(textRenderer, title, x + 8, y + 7, FlatUi.TEXT, false);

        // ---- preview (left)
        int pw = Math.min(132, w / 2 - 14);
        int px = x + 8;
        int py = y + 22;
        FlatUi.pane(c, px, py, pw, pw);
        drawPreview(c, px + 4, py + 4, pw - 8);
        String depths = Text.translatable("gui.station_announcer.curved_edge.depths",
                Math.round(CurvedPlatformEdgeBlock.depthPx(a)), Math.round(CurvedPlatformEdgeBlock.depthPx(b))).getString();
        c.drawText(textRenderer, textRenderer.trimToWidth(depths, pw), px, py + pw + 4, FlatUi.TEXT_DIM, false);
        if (pos != null) {
            int ty = py + pw + 16;
            FlatUi.label(c, textRenderer, Text.translatable("gui.station_announcer.curved_edge.turn").getString(), px, ty + 4);
            int tx = px + pw - 40;
            button(c, "<", tx, ty, 18, mx, my, HIT_TURN_L);
            button(c, ">", tx + 22, ty, 18, mx, my, HIT_TURN_R);
        }

        // ---- controls (right)
        int rx = px + pw + 10;
        int rw = x + w - 8 - rx;
        int ry = py;
        FlatUi.heading(c, textRenderer, Text.translatable("gui.station_announcer.curved_edge.shape").getString(), rx, ry);
        ry += 11;
        ry = stepper(c, Text.translatable("gui.station_announcer.curved_edge.left").getString(), rx, ry, rw, mx, my, HIT_A_DOWN, HIT_A_UP);
        ry = stepper(c, Text.translatable("gui.station_announcer.curved_edge.right").getString(), rx, ry, rw, mx, my, HIT_B_DOWN, HIT_B_UP);
        ry = stepper(c, Text.translatable("gui.station_announcer.curved_edge.both").getString(), rx, ry, rw, mx, my, HIT_BOTH_DOWN, HIT_BOTH_UP);
        int half = (rw - 4) / 2;
        button(c, Text.translatable("gui.station_announcer.curved_edge.flat").getString(), rx, ry, half, mx, my, HIT_FLAT);
        button(c, Text.translatable("gui.station_announcer.curved_edge.mirror").getString(), rx + half + 4, ry, rw - half - 4, mx, my, HIT_MIRROR);
        ry += 20;

        if (hand != null) {
            FlatUi.heading(c, textRenderer, Text.translatable("gui.station_announcer.curved_edge.auto").getString(), rx, ry);
            ry += 10;
            String[] modes = {Text.translatable("gui.station_announcer.curved_edge.bend").getString(),
                    Text.translatable("gui.station_announcer.curved_edge.straight").getString()};
            int hovered = FlatUi.segmented(c, textRenderer, modes, straight ? 1 : 0, rx, ry, rw, 14, mx, my);
            hits.add(new int[]{rx, ry, rw, 14, HIT_AUTO, hovered});
            ry += 18;
        }

        FlatUi.heading(c, textRenderer, Text.translatable("gui.station_announcer.curved_edge.base").getString(), rx, ry);
        ry += 10;
        String concrete = Text.translatable("gui.station_announcer.curved_edge.concrete").getString();
        String matLabel = material.isEmpty()
                ? Text.translatable("gui.station_announcer.curved_edge.pick_material").getString()
                : MaterialPalette.displayName(material).getString();
        segmentButton(c, concrete, rx, ry, half, mx, my, HIT_CONCRETE, material.isEmpty());
        segmentButton(c, textRenderer.trimToWidth(matLabel, rw - half - 8), rx + half + 4, ry, rw - half - 4, mx, my,
                HIT_MATERIAL, !material.isEmpty());
        ry += 18;
        String[] stripModes = {Text.translatable("gui.station_announcer.curved_edge.strip_on").getString(),
                Text.translatable("gui.station_announcer.curved_edge.strip_off").getString()};
        int sh = FlatUi.segmented(c, textRenderer, stripModes, strip ? 0 : 1, rx, ry, rw, 14, mx, my);
        hits.add(new int[]{rx, ry, rw, 14, HIT_STRIP, sh});
        ry += 18;

        // ---- footer
        int fy = y + h - 24;
        String hint = Text.translatable(pos != null ? "gui.station_announcer.curved_edge.hint_block"
                : "gui.station_announcer.curved_edge.hint_item").getString();
        List<net.minecraft.text.OrderedText> lines = textRenderer.wrapLines(Text.literal(hint), w - 130);
        for (int i = 0; i < Math.min(2, lines.size()); i++) {
            c.drawText(textRenderer, lines.get(i), x + 8, fy + i * 9, FlatUi.TEXT_FAINT, false);
        }
        int bx = x + w - 8 - 54;
        if (FlatUi.button(c, textRenderer, Text.translatable("gui.done").getString(), bx, fy, 54, 18, mx, my,
                FlatUi.ButtonStyle.PRIMARY)) {
            // hover only
        }
        hits.add(new int[]{bx, fy, 54, 18, HIT_DONE, 0});
        FlatUi.button(c, textRenderer, Text.translatable("gui.cancel").getString(), bx - 58, fy, 54, 18, mx, my,
                FlatUi.ButtonStyle.FLAT);
        hits.add(new int[]{bx - 58, fy, 54, 18, HIT_CANCEL, 0});
    }

    private void button(DrawContext c, String label, int x, int y, int w, int mx, int my, int id) {
        FlatUi.button(c, textRenderer, label, x, y, w, 16, mx, my, FlatUi.ButtonStyle.FLAT);
        hits.add(new int[]{x, y, w, 16, id, 0});
    }

    private void segmentButton(DrawContext c, String label, int x, int y, int w, int mx, int my, int id, boolean on) {
        FlatUi.button(c, textRenderer, label, x, y, w, 14, mx, my, on ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT);
        hits.add(new int[]{x, y, w, 14, id, 0});
    }

    /** "label   [−] [+]" row; returns the next y. */
    private int stepper(DrawContext c, String label, int x, int y, int w, int mx, int my, int down, int up) {
        FlatUi.label(c, textRenderer, label, x, y + 4);
        int bx = x + w - 36;
        button(c, "−", bx, y, 16, mx, my, down);
        button(c, "+", bx + 20, y, 16, mx, my, up);
        return y + 19;
    }

    /**
     * Top-down sketch, track at the top: three cells side by side — this block in
     * the middle, its neighbours carrying the same line on, dimmer — gap above the
     * cut, platform below, the strip along the cut.
     */
    private void drawPreview(DrawContext c, int x, int y, int size) {
        int cell = size / 3;
        int top = y + cell; // middle row
        FlatUi.rect(c, x, y, cell * 3, cell * 3, 0xFF2A2A30);
        // rails, schematically, in the row above
        FlatUi.rect(c, x, y + cell / 3, cell * 3, 1, 0xFF6E6E78);
        FlatUi.rect(c, x, y + cell * 2 / 3, cell * 3, 1, 0xFF6E6E78);
        float da = CurvedPlatformEdgeBlock.depthPx(a), db = CurvedPlatformEdgeBlock.depthPx(b);
        float slope = db - da;
        int body = 0xFF9A9894;
        if (!material.isEmpty()) {
            net.minecraft.block.BlockState m = MaterialPalette.parse(material);
            if (m != null) {
                body = 0xFF000000 | m.getMapColor(net.minecraft.world.EmptyBlockView.INSTANCE,
                        net.minecraft.util.math.BlockPos.ORIGIN).color;
            }
        }
        int stripColor = 0xFFE8C21E;
        for (int k = -1; k <= 1; k++) {
            float ca = da + slope * k;
            boolean main = k == 0;
            int cx = x + cell * (k + 1);
            for (int col = 0; col < cell; col++) {
                float mxPx = (col + 0.5f) * 16f / cell;
                float d = ca + slope * mxPx / 16f; // px from the track face of the middle row
                // the line may sit in the row above (negative) or below (> 16)
                float edgeY = top + d * cell / 16f;
                int ey = Math.round(edgeY);
                int bottom = y + cell * 3;
                int bodyTop = Math.max(y, Math.min(bottom, ey));
                FlatUi.rect(c, cx + col, bodyTop, 1, bottom - bodyTop, dim(body, main));
                if (strip) {
                    int sTop = bodyTop;
                    int sBot = Math.max(y, Math.min(bottom, Math.round(edgeY + CurvedPlatformEdgeBlock.STRIP * cell / 16f)));
                    if (sBot > sTop) {
                        FlatUi.rect(c, cx + col, sTop, 1, sBot - sTop, dim(stripColor, main));
                    }
                }
            }
        }
        // the middle cell's outline (this block)
        FlatUi.outline(c, x + cell, top, cell, cell, FlatUi.ACCENT);
        // cell grid
        for (int i = 1; i < 3; i++) {
            FlatUi.rect(c, x + cell * i, y, 1, cell * 3, 0x30FFFFFF);
            FlatUi.rect(c, x, y + cell * i, cell * 3, 1, 0x30FFFFFF);
        }
        c.drawText(textRenderer, Text.translatable("gui.station_announcer.curved_edge.track").getString(),
                x + 2, y + 2, FlatUi.TEXT_FAINT, false);
    }

    private static int dim(int argb, boolean main) {
        if (main) {
            return argb;
        }
        int r = (argb >> 16 & 0xFF) * 55 / 100, g = (argb >> 8 & 0xFF) * 55 / 100, bl = (argb & 0xFF) * 55 / 100;
        return 0xFF000000 | r << 16 | g << 8 | bl;
    }

    // ---------------------------------------------------------------- input

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        for (int i = hits.size() - 1; i >= 0; i--) {
            int[] hit = hits.get(i);
            if (!FlatUi.inside(mx, my, hit[0], hit[1], hit[2], hit[3])) {
                continue;
            }
            switch (hit[4]) {
                case HIT_A_DOWN -> setCut(a - 1, b);
                case HIT_A_UP -> setCut(a + 1, b);
                case HIT_B_DOWN -> setCut(a, b - 1);
                case HIT_B_UP -> setCut(a, b + 1);
                case HIT_BOTH_DOWN -> setCut(a - 1, b - 1);
                case HIT_BOTH_UP -> setCut(a + 1, b + 1);
                case HIT_MIRROR -> setCut(b, a);
                case HIT_FLAT -> setCut(8, 8);
                case HIT_AUTO -> {
                    if (hit[5] >= 0) {
                        straight = hit[5] == 1;
                    }
                }
                case HIT_STRIP -> {
                    if (hit[5] >= 0) {
                        strip = hit[5] == 0;
                    }
                }
                case HIT_CONCRETE -> material = "";
                case HIT_MATERIAL -> {
                    if (client != null) {
                        client.setScreen(MaterialPickerScreen.forCallback(CurvedPlatforms.CURVED_PLATFORM_EDGE.asItem(),
                                material, chosen -> material = chosen, this));
                    }
                }
                case HIT_TURN_L -> facing = facing.rotateYCounterclockwise();
                case HIT_TURN_R -> facing = facing.rotateYClockwise();
                case HIT_DONE -> {
                    save();
                    close();
                }
                case HIT_CANCEL -> close();
                default -> {
                }
            }
            return true;
        }
        return super.mouseClicked(mx, my, button);
    }

    /** A cut step; an impossible combination (too steep, nothing left) snaps to the nearest one. */
    private void setCut(int na, int nb) {
        int index = CurvedCut.indexFor(na, nb);
        a = CurvedCut.aOf(index);
        b = CurvedCut.bOf(index);
    }

    @Override
    public boolean keyPressed(int key, int scancode, int modifiers) {
        if (key == GLFW.GLFW_KEY_ESCAPE || key == GLFW.GLFW_KEY_ENTER) {
            save();
            close();
            return true;
        }
        return super.keyPressed(key, scancode, modifiers);
    }

    private void save() {
        int shape = CurvedCut.indexFor(a, b);
        PacketByteBuf buf = PacketByteBufs.create();
        if (pos != null) {
            buf.writeBlockPos(pos);
            buf.writeByte(facing.getHorizontal());
            buf.writeVarInt(shape);
            buf.writeBoolean(strip);
            buf.writeString(material, MaterialPalette.MAX_MATERIAL_LENGTH);
            ClientPlayNetworking.send(CurvedEdgeNetworking.BLOCK_C2S, buf);
        } else if (hand != null && client != null && client.player != null) {
            buf.writeByte(hand == Hand.OFF_HAND ? 1 : 0);
            buf.writeVarInt(shape);
            buf.writeBoolean(straight);
            buf.writeBoolean(strip);
            buf.writeString(material, MaterialPalette.MAX_MATERIAL_LENGTH);
            ClientPlayNetworking.send(CurvedEdgeNetworking.ITEM_C2S, buf);
            ItemStack stack = client.player.getStackInHand(hand);
            if (stack.getItem() instanceof CurvedEdgeItem) {
                CurvedEdgeItem.write(stack, shape, straight, strip, material); // instant feedback
            }
        }
    }
}
