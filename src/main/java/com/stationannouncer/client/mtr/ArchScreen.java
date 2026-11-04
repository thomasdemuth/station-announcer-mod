package com.stationannouncer.client.mtr;

import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.client.mtraddon.FlatUi.ButtonStyle;
import com.stationannouncer.mtr.ArchBridge;
import com.stationannouncer.mtr.ArchBuilder;
import com.stationannouncer.mtr.ArchSpec;
import com.stationannouncer.mtr.BridgeSpec;
import com.stationannouncer.mtr.EarthworksBuilder;
import com.stationannouncer.mtr.SweepGeometry;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.RailBlock;
import net.minecraft.block.enums.RailShape;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.EmptyBlockView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The Arch Bridge Creator's panel, docked on the right over the live world.
 *
 * <p>With a track PICKED (two rail nodes clicked) the arch is drawn on the
 * real valley as a ghost ({@link ArchGhostRenderer}) and Build places exactly
 * that. Without a pick, the left side shows the arch over a test valley on a
 * curved, rising double track. Closing always keeps the settings in the tool.</p>
 */
@Environment(EnvType.CLIENT)
public class ArchScreen extends Screen {
    private static final int ROW = 17;
    private static final int LIST_ROW = 13;
    private static final int TEST_RAIL = 40;
    private static final double TEST_LENGTH = 72, TEST_RADIUS = 140, TEST_SPACING = 4.5;

    private static final int HIT_PRESET = 1, HIT_PRESET_ROW = 2, HIT_TYPE = 3, HIT_RIB = 4, HIT_MINUS = 5, HIT_PLUS = 6,
            HIT_TOGGLE = 7, HIT_BRACING = 8, HIT_DECK = 9, HIT_TRACKS = 10, HIT_SLOT = 11, HIT_CLEAR = 12, HIT_BUILD = 13,
            HIT_CANCEL = 14, HIT_LOOK = 15, HIT_UNDO = 16, HIT_DONE = 17, HIT_PREVIEW = 18;
    private static final int N_RISE = 0, N_DEPTH = 1, N_WIDTH = 2, N_GAP = 3, N_PANEL = 4, N_CLEAR = 5,
            N_TRIM_A = 6, N_TRIM_B = 7;
    private static final int T_VERTICALS = 0, T_HANGERS = 1, T_FOOTINGS = 2;

    private static final String[] TYPES = {"Half-thru", "Through", "Deck"};
    private static final String[] RIBS = {"Braced", "Solid", "Single"};
    private static final String[] BRACING = {"None", "Struts", "Struts+X"};
    private static final String[] DECKS = {"None", "Girders", "Full"};
    private static final String[] TRACKS = {"Auto", "Clicked only"};
    private static final String[] OFF_ON = {"Off", "On"};

    private final Hand hand;
    private final ArchSpec spec;
    private final List<int[]> hits = new ArrayList<>();
    private boolean presetsOpen;
    private int scroll;
    private int contentHeight;
    private String status = "";
    private boolean sent;

    private float yaw = 30;
    private boolean dragging;
    private boolean autoTurn = true;
    private List<CreatorPreview.Cell> scene = List.of();
    private List<String> sceneInfo = List.of();
    private String sceneKey = "";

    private int panelX, panelY, panelW, panelH, bodyTop, bodyBottom;

    public ArchScreen(Hand hand, ItemStack stack) {
        super(Text.translatable("item.station_announcer.arch_bridge_creator"));
        this.hand = hand;
        // the tool is the source of truth: a sneak-click pick (or /archbridge set) while the
        // panel was closed must not be overwritten by the panel's last copy
        this.spec = ArchSpec.read(stack);
        ArchPreview.setSpec(spec);
    }

    private boolean hasPick() {
        return ArchPreview.track() != null;
    }

    private void hit(int x, int y, int w, int h, int id, int arg) {
        hits.add(new int[]{x, y, w, h, id, arg});
    }

    private void bodyHit(int x, int y, int w, int h, int id, int arg) {
        int top = Math.max(y, bodyTop), bottom = Math.min(y + h, bodyBottom);
        if (bottom > top) {
            hit(x, top, w, bottom - top, id, arg);
        }
    }

    // ================================================================= render

    @Override
    public void render(DrawContext c, int mx, int my, float delta) {
        hits.clear();
        panelW = Math.max(170, Math.min(210, width * 44 / 100));
        panelX = width - panelW - 4;
        panelY = 4;
        panelH = height - 8;
        ArchPreview.setSpec(spec);
        if (hasPick()) {
            ArchPreview.update();
            String hint = "Ghost = what Build places · Esc: look around";
            int hw = textRenderer.getWidth(hint) + 8;
            FlatUi.rect(c, 4, height - 18, hw, 14, 0xAA000000);
            c.drawText(textRenderer, hint, 8, height - 15, FlatUi.TEXT_DIM, false);
        } else {
            drawTestPreview(c, delta);
        }
        drawPanel(c, mx, my);
    }

    private void drawPanel(DrawContext c, int mx, int my) {
        FlatUi.pane(c, panelX, panelY, panelW, panelH);
        int x = panelX + 6, w = panelW - 12;
        c.drawText(textRenderer, getTitle(), x, panelY + 6, FlatUi.TEXT, false);
        String pick;
        if (hasPick()) {
            double across = ArchPreview.trackMax() - ArchPreview.trackMin();
            pick = String.format(Locale.ROOT, "Picked %.0f blocks", ArchPreview.track().length())
                    + (across > 0.5 ? String.format(Locale.ROOT, " · tracks %.1f apart", across) : " · 1 track");
        } else {
            pick = "Click two rail nodes = the feet";
        }
        c.drawText(textRenderer, textRenderer.trimToWidth(pick, w), x, panelY + 17, hasPick() ? FlatUi.OK : FlatUi.TEXT_FAINT, false);
        bodyTop = panelY + 29;
        bodyBottom = panelY + panelH - 26;
        FlatUi.rect(c, panelX + 1, bodyTop - 1, panelW - 2, 1, FlatUi.BORDER);

        c.enableScissor(panelX + 1, bodyTop, panelX + panelW - 1, bodyBottom);
        int y = bodyTop + 4 - scroll;
        int hmx = my >= bodyTop && my < bodyBottom ? mx : -1;
        int hmy = hmx < 0 ? -1 : my;

        // ---------------------------------------------------------- presets
        boolean hov = FlatUi.inside(hmx, hmy, x, y, w, 16);
        FlatUi.rect(c, x, y, w, 16, hov ? 0xFF34343C : FlatUi.INPUT);
        FlatUi.outline(c, x, y, w, 16, presetsOpen ? FlatUi.ACCENT : FlatUi.BORDER_STRONG);
        c.drawText(textRenderer, "Presets…", x + 4, y + 4, FlatUi.TEXT_DIM, false);
        c.drawText(textRenderer, presetsOpen ? "▴" : "▾", x + w - 10, y + 4, FlatUi.TEXT_DIM, false);
        bodyHit(x, y, w, 16, HIT_PRESET, 0);
        y += 18;
        if (presetsOpen) {
            for (int i = 0; i < ArchSpec.PRESETS.size(); i++) {
                boolean rowHov = FlatUi.inside(hmx, hmy, x, y, w, LIST_ROW);
                if (rowHov) {
                    FlatUi.rect(c, x, y, w, LIST_ROW, FlatUi.HOVER);
                }
                c.drawText(textRenderer, textRenderer.trimToWidth(ArchSpec.PRESETS.get(i).name(), w - 6), x + 3, y + 3, FlatUi.TEXT, false);
                bodyHit(x, y, w, LIST_ROW, HIT_PRESET_ROW, i);
                y += LIST_ROW;
            }
            y += 4;
        }

        // ------------------------------------------------------------ shape
        y += 4;
        FlatUi.heading(c, textRenderer, "Shape", x, y);
        y += 11;
        FlatUi.segmented(c, textRenderer, TYPES, spec.type.ordinal(), x, y, w, 15, hmx, hmy);
        bodyHit(x, y, w, 15, HIT_TYPE, 0);
        y += ROW;
        y = number(c, hmx, hmy, x, y, w, spec.type == ArchSpec.Type.DECK ? "Gap under deck" : "Crown above rail", spec.rise, N_RISE);
        FlatUi.label(c, textRenderer, "Rib", x, y + 4);
        FlatUi.segmented(c, textRenderer, RIBS, spec.rib.ordinal(), x + 30, y, w - 30, 15, hmx, hmy);
        bodyHit(x + 30, y, w - 30, 15, HIT_RIB, 0);
        y += ROW;
        if (spec.rib != ArchSpec.Rib.SINGLE) {
            y = number(c, hmx, hmy, x, y, w, "Rib depth", spec.depth, N_DEPTH);
        }
        if (spec.rib == ArchSpec.Rib.BRACED) {
            y = toggle(c, hmx, hmy, x, y, w, "Verticals", spec.verticals, T_VERTICALS);
        }
        y = number(c, hmx, hmy, x, y, w, "Rib thickness", spec.width, N_WIDTH);
        y = number(c, hmx, hmy, x, y, w, "Gap beside tracks", spec.sideGap, N_GAP);
        y = number(c, hmx, hmy, x, y, w, "Panel length", spec.panel, N_PANEL);

        // ---------------------------------------------------------- members
        y += 4;
        FlatUi.heading(c, textRenderer, "Members", x, y);
        y += 11;
        if (spec.type != ArchSpec.Type.DECK) {
            y = toggle(c, hmx, hmy, x, y, w, "Hangers", spec.hangers, T_HANGERS);
            FlatUi.label(c, textRenderer, "Over tracks", x, y + 4);
            FlatUi.segmented(c, textRenderer, BRACING, spec.bracing.ordinal(), x + 62, y, w - 62, 15, hmx, hmy);
            bodyHit(x + 62, y, w - 62, 15, HIT_BRACING, 0);
            y += ROW;
            y = number(c, hmx, hmy, x, y, w, "Train clearance", spec.clearance, N_CLEAR);
        }
        FlatUi.label(c, textRenderer, "Deck", x, y + 4);
        FlatUi.segmented(c, textRenderer, DECKS, spec.deck.ordinal(), x + 62, y, w - 62, 15, hmx, hmy);
        bodyHit(x + 62, y, w - 62, 15, HIT_DECK, 0);
        y += ROW;
        if (spec.type != ArchSpec.Type.THROUGH) {
            y = toggle(c, hmx, hmy, x, y, w, "Footings", spec.footings, T_FOOTINGS);
        }

        // ------------------------------------------------------------- span
        y += 4;
        FlatUi.heading(c, textRenderer, "Span", x, y);
        y += 11;
        y = number(c, hmx, hmy, x, y, w, "Trim first node", spec.trimStart, N_TRIM_A);
        y = number(c, hmx, hmy, x, y, w, "Trim second node", spec.trimEnd, N_TRIM_B);
        FlatUi.label(c, textRenderer, "Tracks", x, y + 4);
        FlatUi.segmented(c, textRenderer, TRACKS, spec.trackMode.ordinal(), x + 40, y, w - 40, 15, hmx, hmy);
        bodyHit(x + 40, y, w - 40, 15, HIT_TRACKS, 0);
        y += ROW;
        c.drawText(textRenderer, "(tracks: used on the next pick)", x, y, FlatUi.TEXT_FAINT, false);
        y += 12;

        // -------------------------------------------------------- materials
        y += 4;
        FlatUi.heading(c, textRenderer, "Blocks", x, y);
        y += 11;
        for (String line : wrap("Pick a part, then sneak-click any block with the tool.", w)) {
            c.drawText(textRenderer, line, x, y, FlatUi.TEXT_FAINT, false);
            y += 10;
        }
        y += 2;
        for (ArchSpec.Slot slot : ArchSpec.Slot.values()) {
            boolean target = spec.pickTarget == slot;
            boolean rowHov = FlatUi.inside(hmx, hmy, x, y, w, 16);
            FlatUi.rect(c, x, y, w, 16, target ? FlatUi.SELECTED : rowHov ? FlatUi.HOVER : 0);
            if (target) {
                FlatUi.outline(c, x, y, w, 16, FlatUi.ACCENT);
            }
            String m = spec.material(slot);
            BlockState st = BridgeSpec.parseMaterial(m);
            if (st != null) {
                c.drawItem(new ItemStack(st.getBlock().asItem()), x + 1, y);
            }
            c.drawText(textRenderer, slot.label, x + 20, y + 4, FlatUi.TEXT_DIM, false);
            String name = st == null ? (m.isBlank() ? "off" : "unknown") : st.getBlock().getName().getString();
            int nx = x + 20 + 58;
            c.drawText(textRenderer, textRenderer.trimToWidth(name, w - (nx - x) - 14), nx, y + 4,
                    st == null ? FlatUi.TEXT_FAINT : FlatUi.TEXT, false);
            bodyHit(x, y, w - 13, 16, HIT_SLOT, slot.ordinal());
            if (slot != ArchSpec.Slot.RIB && !m.isBlank()) {
                FlatUi.iconButton(c, textRenderer, "×", x + w - 13, y + 1, 13, hmx, hmy, FlatUi.TEXT_FAINT);
                bodyHit(x + w - 13, y + 1, 13, 13, HIT_CLEAR, slot.ordinal());
            }
            y += 17;
        }

        // ---------------------------------------------------------- summary
        y += 4;
        List<String> info = hasPick() ? ArchPreview.summary() : sceneInfo;
        for (String s : info) {
            for (String line : wrap(s, w)) {
                c.drawText(textRenderer, line, x, y, s.startsWith("⚠") ? 0xFFE5B84D : FlatUi.TEXT_DIM, false);
                y += 10;
            }
        }
        y += 4;
        contentHeight = y + scroll - bodyTop;
        c.disableScissor();
        int viewH = bodyBottom - bodyTop;
        scroll = Math.max(0, Math.min(scroll, Math.max(0, contentHeight - viewH)));
        FlatUi.scrollThumb(c, panelX + panelW - 2, bodyTop, viewH, contentHeight, scroll);

        // ----------------------------------------------------------- footer
        FlatUi.rect(c, panelX + 1, bodyBottom, panelW - 2, 1, FlatUi.BORDER);
        int by = panelY + panelH - 22;
        if (hasPick()) {
            int bw = (w - 8) / 3;
            boolean canBuild = !ArchPreview.ghost().isEmpty();
            FlatUi.button(c, textRenderer, "Look", x, by, bw, FlatUi.BUTTON_HEIGHT, mx, my, ButtonStyle.GHOST);
            hit(x, by, bw, FlatUi.BUTTON_HEIGHT, HIT_LOOK, 0);
            FlatUi.button(c, textRenderer, "Cancel", x + bw + 4, by, bw, FlatUi.BUTTON_HEIGHT, mx, my, ButtonStyle.FLAT);
            hit(x + bw + 4, by, bw, FlatUi.BUTTON_HEIGHT, HIT_CANCEL, 0);
            FlatUi.button(c, textRenderer, "Build", x + 2 * (bw + 4), by, w - 2 * (bw + 4), FlatUi.BUTTON_HEIGHT, mx, my,
                    ButtonStyle.PRIMARY, canBuild);
            if (canBuild) {
                hit(x + 2 * (bw + 4), by, w - 2 * (bw + 4), FlatUi.BUTTON_HEIGHT, HIT_BUILD, 0);
            }
        } else {
            int bw = (w - 4) / 2;
            FlatUi.button(c, textRenderer, "Undo last arch", x, by, bw, FlatUi.BUTTON_HEIGHT, mx, my, ButtonStyle.GHOST);
            hit(x, by, bw, FlatUi.BUTTON_HEIGHT, HIT_UNDO, 0);
            FlatUi.button(c, textRenderer, "Done", x + bw + 4, by, w - bw - 4, FlatUi.BUTTON_HEIGHT, mx, my, ButtonStyle.PRIMARY);
            hit(x + bw + 4, by, w - bw - 4, FlatUi.BUTTON_HEIGHT, HIT_DONE, 0);
        }
        if (!status.isEmpty()) {
            int sw = textRenderer.getWidth(status) + 8;
            FlatUi.rect(c, panelX - sw - 4, panelY + panelH - 18, sw, 14, 0xCC000000);
            c.drawText(textRenderer, status, panelX - sw, panelY + panelH - 15, FlatUi.TEXT, false);
        }
    }

    private int number(DrawContext c, int mx, int my, int x, int y, int w, String label, int value, int which) {
        FlatUi.label(c, textRenderer, label, x, y + 4);
        int bx = x + w - 62;
        FlatUi.button(c, textRenderer, "−", bx, y, 15, 15, mx, my, ButtonStyle.FLAT);
        bodyHit(bx, y, 15, 15, HIT_MINUS, which);
        String v = String.valueOf(value);
        c.drawText(textRenderer, v, bx + 15 + (32 - textRenderer.getWidth(v)) / 2, y + 4, FlatUi.TEXT, false);
        FlatUi.button(c, textRenderer, "+", bx + 47, y, 15, 15, mx, my, ButtonStyle.FLAT);
        bodyHit(bx + 47, y, 15, 15, HIT_PLUS, which);
        return y + ROW;
    }

    private int toggle(DrawContext c, int mx, int my, int x, int y, int w, String label, boolean on, int which) {
        FlatUi.label(c, textRenderer, label, x, y + 4);
        int sw = 54;
        FlatUi.segmented(c, textRenderer, OFF_ON, on ? 1 : 0, x + w - sw, y, sw, 15, mx, my);
        bodyHit(x + w - sw, y, sw, 15, HIT_TOGGLE, which);
        return y + ROW;
    }

    private List<String> wrap(String text, int w) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return out;
        }
        StringBuilder line = new StringBuilder();
        for (String word : text.split(" ")) {
            String next = line.isEmpty() ? word : line + " " + word;
            if (textRenderer.getWidth(next) > w && !line.isEmpty()) {
                out.add(line.toString());
                line = new StringBuilder(word);
            } else {
                line = new StringBuilder(next);
            }
        }
        if (!line.isEmpty()) {
            out.add(line.toString());
        }
        return out;
    }

    // ============================================================ test valley

    private void drawTestPreview(DrawContext c, float delta) {
        int ax = 4, ay = 4, aw = panelX - 8, ah = height - 8;
        FlatUi.rect(c, ax, ay, aw, ah * 3 / 5, 0xFF9CC4EA);
        FlatUi.rect(c, ax, ay + ah * 3 / 5, aw, ah - ah * 3 / 5, 0xFF7FA9D6);
        FlatUi.outline(c, ax, ay, aw, ah, FlatUi.BORDER);
        int px = ax + 1, py = ay + 4, pw = aw - 2, ph = ah - 20;
        hit(px, py, pw, ph, HIT_PREVIEW, 0);
        rebuildScene();
        if (autoTurn && !dragging) {
            yaw += delta * 0.4f;
        }
        CreatorPreview.render(c, px, py, pw, ph, scene, yaw);
        String hint = "Test valley: curved, rising double track · drag to turn";
        c.drawText(textRenderer, textRenderer.trimToWidth(hint, aw - 12), ax + 6, ay + ah - 12, FlatUi.TEXT_FAINT, false);
    }

    /** A curve that rises 4 blocks over its length (the test track). */
    private static final SweepGeometry.PathFn TEST_PATH = new SweepGeometry.PathFn() {
        @Override
        public double length() {
            return TEST_LENGTH;
        }

        @Override
        public double[] at(double d) {
            double t = Math.max(0, Math.min(TEST_LENGTH, d));
            double a = t / TEST_RADIUS;
            return new double[]{0.5 + TEST_RADIUS * Math.sin(a), TEST_RAIL + 4 * t / TEST_LENGTH,
                    0.5 + TEST_RADIUS * (1 - Math.cos(a))};
        }
    };

    /** An uneven valley with a river under the test track (left bank lower than the right). */
    private record TestValley() implements EarthworksBuilder.View {
        static int ground(int x) {
            double t = (x - 2) / (TEST_LENGTH - 4);
            if (t <= 0 || t >= 1) {
                return TEST_RAIL - 2 + (int) (4 * Math.max(0, Math.min(1, t)));
            }
            double depth = 26 * Math.pow(Math.sin(Math.PI * t), 0.8);
            return (int) Math.round(TEST_RAIL - 2 + 6 * t - depth);
        }

        @Override
        public BlockState get(BlockPos pos) {
            int g = ground(pos.getX());
            if (pos.getY() <= g) {
                return pos.getY() == g ? Blocks.GRASS_BLOCK.getDefaultState() : Blocks.STONE.getDefaultState();
            }
            return pos.getY() <= TEST_RAIL - 22 ? Blocks.WATER.getDefaultState() : Blocks.AIR.getDefaultState();
        }

        @Override
        public int bottomY() {
            return 0;
        }

        @Override
        public int topY() {
            return 160;
        }

        @Override
        public int surface(int x, int z) {
            return Math.max(ground(x), TEST_RAIL - 22);
        }
    }

    private void rebuildScene() {
        String key = spec.toNbt().toString();
        if (key.equals(sceneKey)) {
            return;
        }
        sceneKey = key;
        ArchBuilder.Result r;
        try {
            // trims belong to a real pick: the test track always uses its whole length
            ArchSpec test = spec.copy();
            test.trimStart = 0;
            test.trimEnd = 0;
            r = ArchBuilder.plan(new TestValley(), TEST_PATH, 0, TEST_SPACING, test);
        } catch (RuntimeException e) {
            scene = List.of();
            sceneInfo = List.of("Preview failed");
            return;
        }
        Map<BlockPos, BlockState> cells = new HashMap<>(r.changes());
        // the two tracks
        for (double off : new double[]{0, TEST_SPACING}) {
            for (double d = 0; d <= TEST_LENGTH; d += 0.5) {
                double[] p = TEST_PATH.at(d);
                double[] q = TEST_PATH.at(Math.min(TEST_LENGTH, d + 0.5));
                double tx = q[0] - p[0], tz = q[2] - p[2], len = Math.max(1e-6, Math.hypot(tx, tz));
                BlockPos pos = BlockPos.ofFloored(p[0] - tz / len * off, p[1], p[2] + tx / len * off);
                cells.putIfAbsent(pos, Blocks.RAIL.getDefaultState().with(RailBlock.SHAPE,
                        Math.abs(tx) >= Math.abs(tz) ? RailShape.EAST_WEST : RailShape.NORTH_SOUTH));
            }
        }
        // a strip of valley floor and river under the bridge
        TestValley valley = new TestValley();
        for (int x = -4; x <= (int) TEST_LENGTH + 4; x++) {
            for (int z = -14; z <= 34; z += 1) {
                double[] p = TEST_PATH.at(Math.max(0, Math.min(TEST_LENGTH, x)));
                if (Math.abs(z - p[2] - TEST_SPACING / 2) > 13) {
                    continue;
                }
                int top = valley.surface(x, z);
                BlockPos pos = new BlockPos(x, top, z);
                cells.putIfAbsent(pos, valley.get(pos));
            }
        }
        List<CreatorPreview.Cell> list = new ArrayList<>();
        for (Map.Entry<BlockPos, BlockState> e : cells.entrySet()) {
            if (!buried(cells, e.getKey())) {
                list.add(new CreatorPreview.Cell(e.getKey(), e.getValue()));
                if (list.size() >= 20000) {
                    break;
                }
            }
        }
        scene = list;
        if (net.fabricmc.loader.api.FabricLoader.getInstance().isDevelopmentEnvironment()) {
            Map<String, Integer> kinds = new java.util.TreeMap<>();
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            for (CreatorPreview.Cell cell : list) {
                kinds.merge(cell.state().getBlock().toString(), 1, Integer::sum);
                minY = Math.min(minY, cell.pos().getY());
                maxY = Math.max(maxY, cell.pos().getY());
            }
            com.stationannouncer.StationAnnouncer.LOGGER.info("[arch preview] {} planned, {} drawn, y {}..{}, {} {}",
                    r.changes().size(), list.size(), minY, maxY, kinds, r.warnings());
        }
        List<String> info = new ArrayList<>();
        ArchPreview.describe(r, info);
        sceneInfo = info;
    }

    private static boolean buried(Map<BlockPos, BlockState> cells, BlockPos p) {
        for (Direction d : Direction.values()) {
            BlockState n = cells.get(p.offset(d));
            if (n == null || !n.isOpaqueFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN)) {
                return false;
            }
        }
        return true;
    }

    // ================================================================== input

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        for (int i = hits.size() - 1; i >= 0; i--) {
            int[] h = hits.get(i);
            if (FlatUi.inside(mx, my, h[0], h[1], h[2], h[3])) {
                click(h, mx);
                return true;
            }
        }
        return super.mouseClicked(mx, my, button);
    }

    private void click(int[] h, double mx) {
        int id = h[4], arg = h[5];
        int step = (hasShiftDown() ? 5 : 1) * (id == HIT_MINUS ? -1 : 1);
        switch (id) {
            case HIT_PRESET -> presetsOpen = !presetsOpen;
            case HIT_PRESET_ROW -> {
                ArchSpec p = spec.withPreset(ArchSpec.PRESETS.get(arg).spec());
                copyInto(p);
                presetsOpen = false;
                status = "Preset: " + ArchSpec.PRESETS.get(arg).name();
            }
            case HIT_TYPE -> spec.type = ArchSpec.Type.values()[segment(h, mx, TYPES.length)];
            case HIT_RIB -> spec.rib = ArchSpec.Rib.values()[segment(h, mx, RIBS.length)];
            case HIT_BRACING -> spec.bracing = ArchSpec.Bracing.values()[segment(h, mx, BRACING.length)];
            case HIT_DECK -> spec.deck = ArchSpec.Deck.values()[segment(h, mx, DECKS.length)];
            case HIT_TRACKS -> spec.trackMode = ArchSpec.TrackMode.values()[segment(h, mx, TRACKS.length)];
            case HIT_TOGGLE -> {
                boolean on = segment(h, mx, 2) == 1;
                switch (arg) {
                    case T_VERTICALS -> spec.verticals = on;
                    case T_HANGERS -> spec.hangers = on;
                    default -> spec.footings = on;
                }
            }
            case HIT_MINUS, HIT_PLUS -> {
                switch (arg) {
                    case N_RISE -> spec.rise += step;
                    case N_DEPTH -> spec.depth += step;
                    case N_WIDTH -> spec.width += step;
                    case N_GAP -> spec.sideGap += step;
                    case N_PANEL -> spec.panel += step;
                    case N_CLEAR -> spec.clearance += step;
                    case N_TRIM_A -> spec.trimStart += step;
                    default -> spec.trimEnd += step;
                }
                spec.clamp();
            }
            case HIT_SLOT -> spec.pickTarget = ArchSpec.Slot.values()[arg];
            case HIT_CLEAR -> spec.setMaterial(ArchSpec.Slot.values()[arg], "");
            case HIT_BUILD -> {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeBoolean(hand == Hand.OFF_HAND);
                spec.clamp();
                buf.writeNbt(spec.toNbt());
                ClientPlayNetworking.send(ArchBridge.BUILD_C2S, buf);
                ArchPreview.clear();
                sent = true;
                close();
            }
            case HIT_CANCEL -> {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeByte(ArchBridge.ACTION_CANCEL);
                ClientPlayNetworking.send(ArchBridge.ACTION_C2S, buf);
                ArchPreview.clear();
                status = "Track dropped";
            }
            case HIT_UNDO -> {
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeByte(ArchBridge.ACTION_UNDO);
                ClientPlayNetworking.send(ArchBridge.ACTION_C2S, buf);
                status = "Undoing your last arch…";
            }
            case HIT_LOOK, HIT_DONE -> close();
            case HIT_PREVIEW -> {
                dragging = true;
                autoTurn = false;
            }
            default -> {
            }
        }
    }

    private void copyInto(ArchSpec p) {
        net.minecraft.nbt.NbtCompound nbt = p.toNbt();
        ArchSpec fresh = ArchSpec.fromNbt(nbt);
        spec.type = fresh.type;
        spec.rib = fresh.rib;
        spec.rise = fresh.rise;
        spec.depth = fresh.depth;
        spec.width = fresh.width;
        spec.sideGap = fresh.sideGap;
        spec.panel = fresh.panel;
        spec.clearance = fresh.clearance;
        spec.verticals = fresh.verticals;
        spec.bracing = fresh.bracing;
        spec.deck = fresh.deck;
        spec.hangers = fresh.hangers;
        spec.footings = fresh.footings;
        for (ArchSpec.Slot s : ArchSpec.Slot.values()) {
            spec.setMaterial(s, fresh.material(s));
        }
    }

    private static int segment(int[] h, double mx, int n) {
        return Math.max(0, Math.min(n - 1, (int) ((mx - h[0]) * n / h[2])));
    }

    /** Dev hook: settings by name (the same keys as {@code /archbridge set}). */
    public void devSet(String key, String value) {
        com.stationannouncer.mtr.ArchBridge.devSet(spec, key, value);
    }

    public void devBuild() {
        click(new int[]{0, 0, 1, 1, HIT_BUILD, 0}, 0);
    }

    private void save() {
        if (sent) {
            return;
        }
        sent = true;
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeBoolean(hand == Hand.OFF_HAND);
        spec.clamp();
        buf.writeNbt(spec.toNbt());
        ClientPlayNetworking.send(ArchBridge.UPDATE_C2S, buf);
    }

    @Override
    public void close() {
        save();
        super.close();
    }

    @Override
    public void removed() {
        save();
        super.removed();
    }

    @Override
    public boolean mouseDragged(double mx, double my, int button, double dx, double dy) {
        if (dragging) {
            yaw += (float) dx * 1.5f;
            return true;
        }
        return super.mouseDragged(mx, my, button, dx, dy);
    }

    @Override
    public boolean mouseReleased(double mx, double my, int button) {
        dragging = false;
        return super.mouseReleased(mx, my, button);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (FlatUi.inside(mx, my, panelX, bodyTop, panelW, bodyBottom - bodyTop)) {
            scroll -= (int) (vertical * 14);
            return true;
        }
        return super.mouseScrolled(mx, my, horizontal, vertical);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == 256) {
            close();
            return true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    public boolean shouldPause() {
        return false;
    }
}
