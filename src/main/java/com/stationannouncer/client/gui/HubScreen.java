package com.stationannouncer.client.gui;

import com.stationannouncer.ModTabs;
import com.stationannouncer.client.mtr.TrainRulesScreen;
import com.stationannouncer.client.mtraddon.ClientDispatchInfo;
import com.stationannouncer.client.mtraddon.DisruptionsScreen;
import com.stationannouncer.client.mtraddon.DrivingHudScreen;
import com.stationannouncer.client.mtraddon.DuplicateLineScreen;
import com.stationannouncer.client.mtraddon.FlatUi;
import com.stationannouncer.client.mtraddon.InterlineScreen;
import com.stationannouncer.client.mtraddon.LineFolderScreen;
import com.stationannouncer.client.mtraddon.OfflineMapSaver;
import com.stationannouncer.client.mtraddon.cab.CabSettingsScreen;
import com.stationannouncer.client.mtraddon.nav.NavSettingsScreen;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.option.KeybindsScreen;
import net.minecraft.client.resource.language.I18n;
import net.minecraft.item.ItemConvertible;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.Util;
import net.minecraft.util.math.MathHelper;
import org.jetbrains.annotations.Nullable;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.screen.DashboardScreen;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;

/**
 * The mod's one menu: every settings page, server page, tool and web page from a single place. Opened by the
 * "Open menu" key, {@code /sa} (or {@code /stationannouncer}) and the gear on the MTR dashboard rail.
 *
 * <p>Four sections down the left — My settings (this player only), World (the whole server), Tools (every creator
 * tool with its clicks; in creative a click puts it in your hand) and Web (dispatch, Map+). The pages themselves are
 * the existing screens, opened with this one as their parent so Done / Esc comes back here. The line and disruption
 * editors work on MTR's dashboard data, so they are live only when this was opened from the dashboard.</p>
 */
@Environment(EnvType.CLIENT)
public class HubScreen extends FlatPaScreen {
    private static final int H_SECTION = 1;
    private static final int H_CARD = 2;
    private static final int H_CLOSE = 3;

    private static final int NAV_W = 92;
    private static final int CARD_H = 26;
    private static final int GAP = 4;
    private static final String[] SECTIONS = {"My settings", "World", "Tools", "Web"};
    private static final String[] SECTION_HELP = {
            "Only for you, on this computer.",
            "For everyone on this server. Changing them needs operator rights.",
            "Every creator tool and what its clicks do. In creative, click one to take it.",
            "Pages this server shows in your browser."};

    /** One clickable entry. {@code icon} is null for pages. */
    private record Card(String label, String description, @Nullable ItemStack icon, boolean enabled, Runnable action) {
    }

    /** The section last looked at, kept while the game runs. */
    private static int lastSection;

    @Nullable
    private final Screen parent;
    private final List<List<Card>> cards = new ArrayList<>();
    private final int[] scroll = new int[SECTIONS.length];
    private int section = lastSection;
    private int contentHeight;
    private int viewHeight;

    public HubScreen(@Nullable Screen parent) {
        super(Text.literal("Station Announcer"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        cards.clear();
        cards.add(mine());
        cards.add(world());
        cards.add(tools());
        cards.add(web());
    }

    // ------------------------------------------------------------- content

    private Card page(String label, String description, boolean enabled, java.util.function.Supplier<Screen> screen) {
        return new Card(label, description, null, enabled, () -> MinecraftClient.getInstance().setScreen(screen.get()));
    }

    private List<Card> mine() {
        List<Card> list = new ArrayList<>();
        list.add(page("Sound and screens", "Speech, chimes, what Esc does in editors, and which MTR screens the mod replaces.",
                true, () -> new StationAnnouncerConfigScreen(this)));
        list.add(page("Navigation", "Journey directions on screen, the waypoint marker and their sounds.",
                true, () -> new NavSettingsScreen(this)));
        list.add(page("Cab and crew", "Cab display, seat and lean, vigilance, passengers, for when you drive or conduct.",
                true, () -> new CabSettingsScreen(this)));
        list.add(page("Driving panel", "The classic driving panel: its rows, corner and how far ahead it looks.",
                true, () -> new DrivingHudScreen(this)));
        list.add(page("Keys", "Minecraft's key list. This mod's keys are under \"Station Announcer\".",
                true, () -> new KeybindsScreen(this, MinecraftClient.getInstance().options)));
        return list;
    }

    private List<Card> world() {
        boolean dashboard = parent instanceof DashboardScreen;
        boolean permission = dashboard && MinecraftClientData.hasPermission();
        String needs = " Open it from MTR's dashboard.";
        List<Card> list = new ArrayList<>();
        list.add(page("Train rules", "Presets and realism for curve and switch speeds, red signals and timers.",
                true, () -> new TrainRulesScreen(this)));
        list.add(page("World settings", "Turn whole features on or off: signals, crew, service tools, web pages, who can edit.",
                true, () -> new WorldSettingsScreen(this)));
        list.add(page("Disruptions", "Service changes with posters and PA notices." + (permission ? "" : needs),
                permission, () -> new DisruptionsScreen(this)));
        list.add(page("Lines and folders", "Group routes into folders; line style, overview and diagram." + (permission ? "" : needs),
                permission, () -> new LineFolderScreen(0, this)));
        list.add(page("Interlining", "Even out trains where lines share track." + (permission ? "" : needs),
                permission, () -> new InterlineScreen(this)));
        list.add(page("Duplicate line", "Copy a line's routes, for example for the other direction." + (permission ? "" : needs),
                permission, () -> new DuplicateLineScreen(this)));
        return list;
    }

    private List<Card> tools() {
        List<Card> list = new ArrayList<>();
        for (ItemConvertible entry : ModTabs.entries(ModTabs.Tab.TOOLS)) {
            ItemStack stack = new ItemStack(entry);
            String id = Registries.ITEM.getId(stack.getItem()).getPath();
            String key = "hint.station_announcer." + id;
            String hint = I18n.hasTranslation(key) ? I18n.translate(key).replace('\n', ' ')
                    : "In the Tools tab of the creative inventory.";
            list.add(new Card(stack.getName().getString(), hint, stack, true, () -> take(stack)));
        }
        return list;
    }

    private List<Card> web() {
        boolean available = ClientDispatchInfo.isAvailable();
        String off = " This server's web pages are off or have not been announced yet.";
        List<Card> list = new ArrayList<>();
        list.add(new Card("Dispatch", "Live trains, delays and holds." + (available ? "" : off), null, available,
                () -> Util.getOperatingSystem().open(URI.create(ClientDispatchInfo.url()))));
        list.add(new Card("Map+", "The system map and journey planner." + (available ? "" : off), null, available,
                () -> Util.getOperatingSystem().open(URI.create(ClientDispatchInfo.url() + "map.html?player="
                        + MinecraftClient.getInstance().getSession().getUsername()))));
        list.add(new Card("Offline map copies", "The folder where copies of Map+ are kept for when the server is down.",
                null, true, () -> {
            java.nio.file.Path folder = OfflineMapSaver.folder();
            try {
                java.nio.file.Files.createDirectories(folder);
            } catch (java.io.IOException ignored) {
                // the OS opener will say it is missing
            }
            Util.getOperatingSystem().open(folder.toFile());
        }));
        return list;
    }

    /** Creative only: puts the tool in a free hotbar slot (else the held one) and selects it. */
    private void take(ItemStack stack) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc.player == null || mc.interactionManager == null) {
            return;
        }
        if (!mc.player.getAbilities().creativeMode) {
            toast("Creative mode only. It is in the Tools tab.", true);
            return;
        }
        var inventory = mc.player.getInventory();
        int slot = inventory.selectedSlot;
        if (!inventory.getStack(slot).isEmpty()) {
            for (int i = 0; i < 9; i++) {
                if (inventory.getStack(i).isEmpty()) {
                    slot = i;
                    break;
                }
            }
        }
        ItemStack copy = stack.copy();
        inventory.setStack(slot, copy);
        inventory.selectedSlot = slot;
        mc.interactionManager.clickCreativeStack(copy, 36 + slot);
        toast(stack.getName().getString() + " is in your hand", false);
    }

    // ---------------------------------------------------------------- frame

    @Override
    protected void draw(DrawContext c, int mx, int my) {
        if (client != null && client.world == null) {
            FlatUi.rect(c, 0, 0, width, height, FlatUi.GROUND);
        }
        int w = Math.min(410, width - 8);
        int h = Math.min(228, height - 8);
        int x0 = (width - w) / 2;
        int y0 = (height - h) / 2;
        FlatUi.rect(c, x0, y0, w, h, 0xF4151518);
        FlatUi.outline(c, x0, y0, w, h, FlatUi.BORDER_STRONG);
        c.drawText(textRenderer, title, x0 + 8, y0 + 7, FlatUi.TEXT, false);
        button(c, mx, my, "Close", x0 + w - 8 - 44, y0 + 4, 44, 14, FlatUi.ButtonStyle.GHOST, true, H_CLOSE, 0);

        // sections, down the left
        int top = y0 + 22;
        int footer = 24;
        FlatUi.rect(c, x0 + 1, top, NAV_W, h - 22 - 1, FlatUi.PANE);
        for (int i = 0; i < SECTIONS.length; i++) {
            int by = top + 4 + i * 20;
            boolean hovered = FlatUi.inside(mx, my, x0 + 4, by, NAV_W - 7, 18);
            if (i == section) {
                FlatUi.rect(c, x0 + 4, by, NAV_W - 7, 18, FlatUi.SELECTED);
                FlatUi.rect(c, x0 + 4, by, 2, 18, FlatUi.ACCENT);
            } else if (hovered) {
                FlatUi.rect(c, x0 + 4, by, NAV_W - 7, 18, FlatUi.HOVER);
            }
            c.drawText(textRenderer, SECTIONS[i], x0 + 11, by + 5, i == section || hovered ? FlatUi.TEXT : FlatUi.TEXT_DIM, false);
            hit(x0 + 4, by, NAV_W - 7, 18, H_SECTION, i);
        }

        // cards, two columns, scrolled
        int bx = x0 + NAV_W + 9;
        int bw = w - NAV_W - 17;
        int by = top + 4;
        viewHeight = h - 22 - footer - 6;
        List<Card> list = cards.get(section);
        int col = (bw - GAP) / 2;
        int rows = (list.size() + 1) / 2;
        contentHeight = rows * (CARD_H + GAP) - GAP;
        scroll[section] = MathHelper.clamp(scroll[section], 0, Math.max(0, contentHeight - viewHeight));
        String hoverText = null;
        beginClip(c, bx, by, bw, viewHeight);
        for (int i = 0; i < list.size(); i++) {
            Card card = list.get(i);
            int cx = bx + (i % 2) * (col + GAP);
            int cy = by + (i / 2) * (CARD_H + GAP) - scroll[section];
            if (cy + CARD_H < by || cy > by + viewHeight) {
                continue;
            }
            boolean hovered = my >= by && my < by + viewHeight && FlatUi.inside(mx, my, cx, cy, col, CARD_H);
            FlatUi.rect(c, cx, cy, col, CARD_H, hovered && card.enabled ? FlatUi.PANE_RAISED : FlatUi.PANE);
            FlatUi.outline(c, cx, cy, col, CARD_H, hovered && card.enabled ? FlatUi.ACCENT_DIM : FlatUi.BORDER);
            int tx = cx + 6;
            if (card.icon != null) {
                c.drawItem(card.icon, cx + 4, cy + 5);
                tx = cx + 24;
            }
            int tw = cx + col - 5 - tx;
            c.drawText(textRenderer, trim(card.label, tw), tx, cy + 4, card.enabled ? FlatUi.TEXT : FlatUi.TEXT_FAINT, false);
            c.drawText(textRenderer, trim(card.description, tw), tx, cy + 15, FlatUi.TEXT_FAINT, false);
            if (hovered) {
                hoverText = card.description;
            }
            if (card.enabled) {
                hit(cx, cy, col, CARD_H, H_CARD, i);
            }
        }
        endClip(c);
        if (contentHeight > viewHeight) {
            int track = viewHeight;
            int thumb = Math.max(12, track * viewHeight / contentHeight);
            int ty = by + (track - thumb) * scroll[section] / (contentHeight - viewHeight);
            FlatUi.rect(c, x0 + w - 5, ty, 2, thumb, FlatUi.BORDER_STRONG);
        }

        // what the hovered entry is, in full (else what this section is)
        int fy = y0 + h - footer;
        FlatUi.rect(c, bx, fy - 2, bw, 1, FlatUi.BORDER);
        List<OrderedText> lines = textRenderer.wrapLines(Text.literal(hoverText != null ? hoverText : SECTION_HELP[section]), bw);
        for (int i = 0; i < lines.size() && i < 2; i++) {
            c.drawText(textRenderer, lines.get(i), bx, fy + 2 + i * 10, hoverText != null ? FlatUi.TEXT_DIM : FlatUi.TEXT_FAINT, false);
        }
    }

    @Override
    protected void onHit(int id, int arg, double mx, double my) {
        switch (id) {
            case H_SECTION -> {
                section = arg;
                lastSection = arg;
            }
            case H_CARD -> {
                List<Card> list = cards.get(section);
                if (arg >= 0 && arg < list.size()) {
                    list.get(arg).action.run();
                }
            }
            case H_CLOSE -> close();
            default -> {
            }
        }
    }

    @Override
    protected void onSlider(int key, int value) {
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double horizontal, double vertical) {
        if (contentHeight > viewHeight) {
            scroll[section] = MathHelper.clamp(scroll[section] - (int) Math.round(vertical * 15), 0, contentHeight - viewHeight);
        }
        return true;
    }

    @Override
    public void close() {
        if (client != null) {
            client.setScreen(parent);
        }
    }
}
