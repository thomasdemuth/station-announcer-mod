package com.stationannouncer.client.mtraddon;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.stationannouncer.mtraddon.schedule.ServicePlan;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Service tab of a line (SCHEDULING_PLAN.md §5), drawn as a picture of the line
 * rather than a form:
 * <ul>
 *   <li>one coloured bar per train type (depot) over the stations it serves, on a shared
 *       station strip; clicking a station puts the "even here" pin on it;</li>
 *   <li>under each station the spacing the plan gives there, as bars (green = even,
 *       amber = uneven), from the server's replay of the stored plan;</li>
 *   <li>the order as chips in the bars' colours, the headway as a stepper with a gauge
 *       of what the fleet can run.</li>
 * </ul>
 * Words are kept to names, numbers and problems; everything else is a hover tip.
 *
 * <p>It edits a draft; Preview and Apply send it, the server stores and replays it and
 * answers with a fresh snapshot ({@link ClientServicePlans}).</p>
 */
@Environment(EnvType.CLIENT)
public final class ServicePlanPanel {
    /** What the panel needs from the screen it is drawn in. */
    public interface Host {
        TextRenderer font();

        void hit(int x, int y, int w, int h, int code);

        boolean button(DrawContext c, int mx, int my, String label, int x, int y, int w, int h,
                       FlatUi.ButtonStyle style, boolean enabled, int code);

        void box(DrawContext c, FlatUi.TextBox box, int x, int y, int w, int h, int mx, int my);

        int para(DrawContext c, String text, int x, int y, int w, int color);
    }

    private static final int CHECK = 1;
    private static final int APPLY = 2;
    private static final int REVERT = 3;
    private static final int REMOVE = 4;
    private static final int AUTO = 6;
    private static final int FORCE = 7;
    private static final int LESS = 8;
    private static final int MORE = 9;
    private static final int ADD_CHIP = 10;
    private static final int DEPOT = 100;
    private static final int STATION = 300;
    private static final int CHIP = 600;
    private static final int AMBER = 0xFFE5A23A;
    private static final int[] COLORS = {0xFF7F77DD, 0xFF1D9E75, 0xFFD85A30, 0xFFD4537E, 0xFF378ADD, 0xFFBA7517};

    private final Host host;
    private final String line;
    private int seenVersion = -1;
    private boolean requested;
    private boolean dirty;
    /** A draft is on its way; an error answer must not replace it with the stored plan. */
    private boolean sent;

    /** Depot id → its name box; a depot is part of the plan while it is in {@link #included}. */
    private final Map<String, FlatUi.TextBox> keys = new LinkedHashMap<>();
    private final List<String> included = new ArrayList<>();
    /** The order as depot ids; empty = automatic (by fleet size). */
    private final List<String> order = new ArrayList<>();
    private int headwaySeconds;
    private String timingId = "";
    private JsonArray otherPeriods = new JsonArray();

    // The station strip of the snapshot on screen.
    private final List<String> stations = new ArrayList<>();
    private String tip;

    public ServicePlanPanel(Host host, String line) {
        this.host = host;
        this.line = line;
    }

    // ------------------------------------------------------------------ draft

    private void load(JsonObject snapshot) {
        JsonObject plan = snapshot.has("plan") ? snapshot.getAsJsonObject("plan") : null;
        included.clear();
        order.clear();
        otherPeriods = new JsonArray();
        Map<String, String> planned = new LinkedHashMap<>();
        if (plan != null) {
            for (JsonElement element : plan.getAsJsonArray("variants")) {
                JsonObject variant = element.getAsJsonObject();
                planned.put(variant.get("depot").getAsString(), variant.get("key").getAsString());
            }
            timingId = plan.get("timingPlatform").getAsString();
        }
        int letter = 0;
        for (JsonElement element : snapshot.getAsJsonArray("depots")) {
            JsonObject depot = element.getAsJsonObject();
            String id = depot.get("id").getAsString();
            FlatUi.TextBox box = keys.computeIfAbsent(id, k -> {
                FlatUi.TextBox created = new FlatUi.TextBox(host.font(), 8, false);
                created.onChange(value -> dirty = true);
                return created;
            });
            if (planned.containsKey(id)) {
                box.load(planned.get(id));
                included.add(id);
            } else {
                if (box.getText().isEmpty() || plan == null) {
                    box.load(String.valueOf((char) ('A' + letter % 26)));
                }
                if (plan == null && usable(depot)) {
                    included.add(id);
                }
            }
            letter++;
        }
        headwaySeconds = 0;
        if (plan != null) {
            JsonArray periods = plan.getAsJsonArray("periods");
            if (!periods.isEmpty()) {
                JsonObject first = periods.get(0).getAsJsonObject();
                headwaySeconds = (int) (first.get("headway").getAsLong() / 1000);
                for (String key : ServicePlan.pattern(first.get("pattern").getAsString())) {
                    planned.forEach((id, name) -> {
                        if (name.equals(key)) {
                            order.add(id);
                        }
                    });
                }
                for (int i = 1; i < periods.size(); i++) {
                    otherPeriods.add(periods.get(i));
                }
            }
        } else {
            JsonArray timing = snapshot.getAsJsonArray("timing");
            timingId = timing.isEmpty() ? "" : timing.get(0).getAsJsonObject().get("id").getAsString();
        }
        dirty = false;
    }

    private static boolean usable(JsonObject depot) {
        return !depot.get("manual").getAsBoolean() && depot.get("sidings").getAsInt() > 0;
    }

    private String key(String depotId) {
        String key = keys.get(depotId).getText().trim().replaceAll("[\\s,]+", "");
        return key.isEmpty() ? depotId : key;
    }

    /** The order on screen: the chosen one, or the automatic spread of the ticked depots by fleet. */
    private List<String> shownOrder(JsonObject snapshot) {
        List<String> chosen = new ArrayList<>();
        for (String id : order) {
            if (included.contains(id)) {
                chosen.add(id);
            }
        }
        if (!chosen.isEmpty() || included.isEmpty()) {
            return chosen;
        }
        int[] counts = new int[included.size()];
        for (JsonElement element : snapshot.getAsJsonArray("depots")) {
            JsonObject depot = element.getAsJsonObject();
            int index = included.indexOf(depot.get("id").getAsString());
            if (index >= 0) {
                counts[index] = Math.max(1, depot.get("trains").getAsInt());
            }
        }
        return ServicePlan.spread(included.toArray(new String[0]), counts);
    }

    private String spec(JsonObject snapshot) {
        JsonObject spec = new JsonObject();
        spec.addProperty("line", line);
        spec.addProperty("timing", timingId);
        JsonObject variants = new JsonObject();
        for (String id : included) {
            variants.addProperty(key(id), id);
        }
        spec.add("variants", variants);
        List<String> names = new ArrayList<>();
        for (String id : shownOrder(snapshot)) {
            names.add(key(id));
        }
        JsonArray periods = new JsonArray();
        JsonObject first = new JsonObject();
        first.addProperty("start", "00:00");
        first.addProperty("end", "24:00");
        first.addProperty("headway", headwaySeconds);
        first.addProperty("pattern", String.join(" ", names));
        periods.add(first);
        for (JsonElement element : otherPeriods) {
            JsonObject period = element.getAsJsonObject();
            JsonObject out = new JsonObject();
            out.addProperty("start", clock(period.get("start").getAsLong()));
            out.addProperty("end", clock(period.get("end").getAsLong()));
            out.addProperty("headway", period.get("headway").getAsLong() / 1000);
            out.addProperty("pattern", period.get("pattern").getAsString());
            periods.add(out);
        }
        spec.add("periods", periods);
        return spec.toString();
    }

    private static String clock(long millis) {
        long minutes = millis / 60_000;
        return String.format("%02d:%02d", minutes / 60, minutes % 60);
    }

    private static String minutes(long seconds) {
        return seconds / 60 + ":" + String.format("%02d", seconds % 60);
    }

    private int color(String depotId) {
        int index = 0;
        for (String id : keys.keySet()) {
            if (id.equals(depotId)) {
                break;
            }
            index++;
        }
        return COLORS[index % COLORS.length];
    }

    // ------------------------------------------------------------------ drawing

    /** Draws the panel at (x, y) in width w; returns the y below it. */
    public int draw(DrawContext c, int mx, int my, int x, int y, int w) {
        TextRenderer font = host.font();
        tip = null;
        if (!requested) {
            requested = true;
            ClientServicePlans.request("get", line, "");
        }
        JsonObject snapshot = ClientServicePlans.snapshot(line);
        if (snapshot == null || !snapshot.has("depots")) {
            return host.para(c, "Reading the " + line + " line's depots…", x, y, w, FlatUi.TEXT_FAINT);
        }
        if (seenVersion != ClientServicePlans.version()) {
            seenVersion = ClientServicePlans.version();
            boolean failed = snapshot.has("error") && snapshot.get("error").getAsBoolean();
            if (failed && sent) {
                dirty = true; // the draft was not stored: keep it on screen
            } else if (!dirty) {
                load(snapshot);
            }
            sent = false;
        }
        JsonArray depots = snapshot.getAsJsonArray("depots");
        if (depots.isEmpty()) {
            return host.para(c, "No depot runs a route of the " + line + " line yet.", x, y, w, FlatUi.TEXT_FAINT);
        }
        boolean hasPlan = snapshot.has("plan");
        boolean applied = snapshot.get("applied").getAsBoolean();
        boolean busy = ClientServicePlans.busy();
        boolean ready = headwaySeconds > 0 && !included.isEmpty() && !timingId.isEmpty();

        // ---- status pill + actions
        String state = applied ? (dirty ? "Changed" : "Applied") : hasPlan ? (dirty ? "Changed" : "Not applied") : "No plan";
        boolean bright = dirty || applied;
        int pill = dirty ? AMBER : applied ? FlatUi.OK : FlatUi.BORDER_STRONG;
        int pillW = font.getWidth(state) + 10;
        FlatUi.rect(c, x, y + 1, pillW, 13, pill);
        c.drawText(font, state, x + 5, y + 4, bright ? 0xFF10140F : FlatUi.TEXT, false);
        if (FlatUi.inside(mx, my, x, y + 1, pillW, 13)) {
            tip = dirty ? "Your changes here are not applied yet"
                    : applied ? "MTR runs this plan's departure lists"
                    : hasPlan ? "Saved; the depots still run their own MTR timetables" : "Each depot runs its own MTR timetable";
        }
        int bx = x + w;
        bx -= 44;
        host.button(c, mx, my, applied ? "Revert" : "Remove", bx, y, 44, 15, FlatUi.ButtonStyle.DANGER, hasPlan && !busy, applied ? REVERT : REMOVE);
        bx -= 40;
        host.button(c, mx, my, "Apply", bx, y, 38, 15, FlatUi.ButtonStyle.PRIMARY, ready && !busy, APPLY);
        bx -= 48;
        host.button(c, mx, my, busy ? "…" : "Preview", bx, y, 46, 15, FlatUi.ButtonStyle.FLAT, ready && !busy, CHECK);
        y += 22;

        // ---- the station strip: one bar per train type
        buildStations(depots);
        int ax0 = x + 58;
        int ax1 = x + w - 26;
        int n = Math.max(2, stations.size());
        double perSecond = 0;
        boolean unlimited = false;
        int fleet = 0;
        for (int i = 0; i < depots.size(); i++) {
            JsonObject depot = depots.get(i).getAsJsonObject();
            String id = depot.get("id").getAsString();
            boolean in = included.contains(id);
            boolean usable = usable(depot);
            int trains = depot.get("trains").getAsInt();
            long roundTrip = depot.get("roundTripSeconds").getAsLong();
            if (in) {
                if (trains == 0) {
                    unlimited = true;
                } else if (roundTrip > 0) {
                    perSecond += (double) trains / roundTrip;
                    fleet += trains;
                }
            }
            int tint = usable ? color(id) : FlatUi.BORDER;
            // tick box in the train's colour
            FlatUi.rect(c, x, y + 2, 9, 9, in ? tint : FlatUi.INPUT);
            FlatUi.outline(c, x, y + 2, 9, 9, usable ? tint : FlatUi.BORDER);
            if (usable) {
                host.hit(x - 2, y, 13, 13, DEPOT + i);
            }
            if (in) {
                host.box(c, keys.get(id), x + 12, y, 42, 13, mx, my);
            } else {
                c.drawText(font, usable ? "off" : "hand", x + 14, y + 3, FlatUi.TEXT_FAINT, false);
            }
            // the bar over the stations it serves
            int first = Integer.MAX_VALUE;
            int last = -1;
            for (JsonElement stop : depot.getAsJsonArray("stops")) {
                int index = stations.indexOf(stop.getAsJsonArray().get(1).getAsString());
                if (index >= 0) {
                    first = Math.min(first, index);
                    last = Math.max(last, index);
                }
            }
            if (last >= 0) {
                int b0 = ax0 + (ax1 - ax0) * first / (n - 1);
                int b1 = ax0 + (ax1 - ax0) * last / (n - 1);
                FlatUi.rect(c, b0 - 3, y + 3, Math.max(6, b1 - b0 + 6), 7, in ? tint : (tint & 0x00FFFFFF) | 0x40000000);
            }
            String count = !usable ? "" : trains == 0 ? "∞" : Integer.toString(trains);
            c.drawText(font, count, x + w - font.getWidth(count), y + 3, in ? FlatUi.TEXT_DIM : FlatUi.TEXT_FAINT, false);
            if (FlatUi.inside(mx, my, x + 56, y, w - 56, 13)) {
                tip = depot.get("name").getAsString() + (usable
                        ? "\n" + (trains == 0 ? "unlimited trains" : trains + (trains == 1 ? " train" : " trains"))
                        + " · round trip " + minutes(roundTrip) + (depot.has("edited") && depot.get("edited").getAsBoolean() ? "\nlist edited in MTR" : "")
                        : "\ndriven by hand, not timetabled");
            }
            y += 15;
        }
        y += 6;

        // ---- stations, the pin, the spacing bars
        int timingStation = -1;
        String timingLabel = "";
        Map<String, List<String>> platformsAt = new LinkedHashMap<>();
        Map<String, String> platformName = new LinkedHashMap<>();
        for (JsonElement element : depots) {
            JsonObject depot = element.getAsJsonObject();
            if (!included.contains(depot.get("id").getAsString())) {
                continue;
            }
            for (JsonElement stop : depot.getAsJsonArray("stops")) {
                JsonArray call = stop.getAsJsonArray();
                List<String> list = platformsAt.computeIfAbsent(call.get(1).getAsString(), k -> new ArrayList<>());
                if (!list.contains(call.get(0).getAsString())) {
                    list.add(call.get(0).getAsString());
                }
                platformName.put(call.get(0).getAsString(), call.get(2).getAsString());
                if (call.get(0).getAsString().equals(timingId)) {
                    timingStation = stations.indexOf(call.get(1).getAsString());
                    timingLabel = call.get(1).getAsString() + " · " + call.get(2).getAsString();
                }
            }
        }
        int axisY = y + 9;
        FlatUi.rect(c, ax0, axisY, ax1 - ax0, 1, FlatUi.BORDER_STRONG);
        JsonObject gaps = snapshot.has("gaps") && !dirty ? snapshot.getAsJsonObject("gaps") : null;
        JsonObject holds = snapshot.has("holds") && !dirty ? snapshot.getAsJsonObject("holds") : null;
        long running = snapshot.has("runningHeadway") ? Math.round(snapshot.get("runningHeadway").getAsDouble()) : headwaySeconds;
        int barsTop = axisY + 8;
        int barsH = 24;
        int cell = Math.max(4, (ax1 - ax0) / (n - 1));
        for (int i = 0; i < stations.size(); i++) {
            int sx = ax0 + (ax1 - ax0) * i / (n - 1);
            boolean pin = i == timingStation;
            boolean hovered = FlatUi.inside(mx, my, sx - cell / 2, y, cell, 18 + barsH + 8);
            FlatUi.rect(c, sx - 2, axisY - 2, 5, 5, pin ? FlatUi.ACCENT : hovered ? FlatUi.TEXT : FlatUi.TEXT_DIM);
            if (pin) {
                for (int k = 0; k < 4; k++) {
                    FlatUi.rect(c, sx - 3 + k, y + k, 7 - 2 * k, 1, FlatUi.ACCENT);
                }
            }
            List<String> here = platformsAt.getOrDefault(stations.get(i), List.of());
            StringBuilder text = new StringBuilder(stations.get(i));
            int slot = 0;
            for (String platformId : here) {
                if (holds != null && holds.has(platformId)) {
                    // a hold rule keeps trains here: a pause mark over the station
                    JsonArray hold = holds.getAsJsonArray(platformId);
                    FlatUi.rect(c, sx - 2, y + (pin ? -5 : 1), 2, 4, AMBER);
                    FlatUi.rect(c, sx + 1, y + (pin ? -5 : 1), 2, 4, AMBER);
                    text.append("\n").append(platformName.getOrDefault(platformId, "?")).append(": hold rule waits ")
                            .append(hold.get(1).getAsLong()).append(" s on average, up to ").append(hold.get(2).getAsLong()).append(" s");
                }
                JsonArray range = gaps == null || !gaps.has(platformId) ? null : gaps.getAsJsonArray(platformId);
                if (range == null) {
                    continue;
                }
                long low = range.get(0).getAsLong();
                long high = range.get(1).getAsLong();
                boolean even = high - low <= Math.max(10, running * 12 / 100);
                int h = (int) Math.max(3, Math.min(barsH, high * 10 / Math.max(1, running)));
                if (slot < 2) {
                    int barW = Math.max(2, Math.min(5, cell / 2 - 1));
                    FlatUi.rect(c, sx - barW + slot * (barW + 1), barsTop + barsH - h, barW, h, even ? FlatUi.OK : AMBER);
                }
                slot++;
                text.append("\n").append(platformName.getOrDefault(platformId, "?")).append(": ")
                        .append(low == high ? minutes(low) : minutes(low) + "–" + minutes(high));
            }
            if (hovered) {
                tip = text + (here.isEmpty() ? "" : "\nclick: even spacing here");
                if (!here.isEmpty()) {
                    host.hit(sx - cell / 2, y, cell, 18 + barsH + 8, STATION + i);
                }
            }
        }
        if (gaps != null) {
            // the plan's own headway as a reference line across the bars
            FlatUi.rect(c, ax0 - 3, barsTop + barsH - 10, ax1 - ax0 + 6, 1, 0x40FFFFFF);
        }
        c.drawText(font, "even at", x, y + 5, FlatUi.TEXT_FAINT, false);
        c.drawText(font, "gap", x, barsTop + barsH - 13, FlatUi.TEXT_FAINT, false);
        y = barsTop + barsH + 4;
        if (!stations.isEmpty()) {
            String firstName = trim(font, stations.get(0), (ax1 - ax0) / 3);
            String lastName = trim(font, stations.get(stations.size() - 1), (ax1 - ax0) / 3);
            c.drawText(font, firstName, ax0 - 3, y, FlatUi.TEXT_FAINT, false);
            c.drawText(font, lastName, ax1 + 3 - font.getWidth(lastName), y, FlatUi.TEXT_FAINT, false);
            if (!timingLabel.isEmpty()) {
                String shown = trim(font, timingLabel, (ax1 - ax0) / 3);
                c.drawText(font, shown, (ax0 + ax1 - font.getWidth(shown)) / 2, y, FlatUi.ACCENT, false);
            }
        }
        y += 15;

        // ---- order chips
        List<String> shown = shownOrder(snapshot);
        boolean auto = order.isEmpty();
        c.drawText(font, "Order", x, y + 3, FlatUi.TEXT_DIM, false);
        int cx = x + 34;
        int rowStart = cx;
        for (int i = 0; i < shown.size(); i++) {
            String label = key(shown.get(i));
            int cw = font.getWidth(label) + 8;
            if (cx + cw > x + w - 40 && cx > rowStart) {
                cx = rowStart;
                y += 14;
            }
            boolean hovered = FlatUi.inside(mx, my, cx, y, cw, 12);
            FlatUi.chip(c, font, label, cx, y, color(shown.get(i)), hovered);
            host.hit(cx, y, cw, 12, CHIP + i);
            if (hovered) {
                tip = "click: next train type\nshift-click: remove";
            }
            cx += cw + 2;
        }
        host.button(c, mx, my, "+", cx + 1, y - 1, 13, 14, FlatUi.ButtonStyle.FLAT, !included.isEmpty(), ADD_CHIP);
        host.button(c, mx, my, "Auto", x + w - 32, y - 1, 32, 14, auto ? FlatUi.ButtonStyle.PRIMARY : FlatUi.ButtonStyle.FLAT, true, AUTO);
        if (FlatUi.inside(mx, my, x + w - 32, y - 1, 32, 14)) {
            tip = "Spread the train types by fleet size";
        }
        y += 20;

        // ---- headway stepper + fleet gauge
        c.drawText(font, "Every", x, y + 4, FlatUi.TEXT_DIM, false);
        host.button(c, mx, my, "−", x + 34, y, 14, 15, FlatUi.ButtonStyle.FLAT, headwaySeconds > 10, LESS);
        String big = headwaySeconds > 0 ? minutes(headwaySeconds) : "–:––";
        c.drawText(font, big, x + 52 + (30 - font.getWidth(big)) / 2, y + 4, FlatUi.TEXT, false);
        host.button(c, mx, my, "+", x + 86, y, 14, 15, FlatUi.ButtonStyle.FLAT, true, MORE);
        if (FlatUi.inside(mx, my, x + 34, y, 66, 15)) {
            tip = "Real minutes:seconds between trains\n5 s steps, shift = 1 s"
                    + (!dirty && running != headwaySeconds && headwaySeconds > 0 ? "\nruns every " + minutes(running) + " so the order fits a real day" : "");
        }
        int gx = x + 108;
        int gw = x + w - gx;
        if (unlimited || perSecond <= 0) {
            c.drawText(font, "∞ trains", gx, y + 4, FlatUi.TEXT_FAINT, false);
        } else {
            long best = (long) Math.ceil(1 / perSecond);
            long span = Math.max(best, headwaySeconds) * 2;
            int limit = (int) (gw * best / span);
            FlatUi.rect(c, gx, y + 5, limit, 5, 0xFF8A3A3A);
            FlatUi.rect(c, gx + limit, y + 5, gw - limit, 5, 0xFF3F7A45);
            if (headwaySeconds > 0) {
                FlatUi.rect(c, gx + (int) Math.min(gw - 2, gw * (long) headwaySeconds / span), y + 2, 2, 11, FlatUi.TEXT);
            }
            if (FlatUi.inside(mx, my, gx, y, gw, 15)) {
                tip = fleet + " trains can run every " + minutes(best) + " at best"
                        + (headwaySeconds > 0 && headwaySeconds < best ? "\n" + minutes(headwaySeconds) + " needs more trains or a shorter trip" : "");
            }
        }
        y += 21;

        // ---- only what is wrong is written out
        boolean error = snapshot.has("error") && snapshot.get("error").getAsBoolean();
        boolean refused = false;
        if (!dirty && snapshot.has("problems")) {
            for (JsonElement element : snapshot.getAsJsonArray("problems")) {
                y = host.para(c, element.getAsString(), x, y, w, AMBER);
            }
        }
        if (snapshot.has("report")) {
            for (JsonElement element : snapshot.getAsJsonArray("report")) {
                String text = element.getAsString().trim();
                refused |= text.startsWith("Not applied");
                if (error && !text.startsWith("!") && !text.startsWith("Not applied")) {
                    y = host.para(c, text, x, y, w, FlatUi.DANGER);
                }
            }
        }
        if (refused && !dirty) {
            host.button(c, mx, my, "Apply anyway", x, y, 80, 15, FlatUi.ButtonStyle.DANGER, !busy, FORCE);
            y += 19;
        }
        if (!otherPeriods.isEmpty()) {
            y = host.para(c, "+" + otherPeriods.size() + " more period(s), kept as they are", x, y, w, FlatUi.TEXT_FAINT);
        }
        drawTip(c, font, mx, my, x, w);
        return y + 4;
    }

    /** The line's stations in travel order: the longest ticked train's calls first, others appended. */
    private void buildStations(JsonArray depots) {
        stations.clear();
        List<JsonObject> sorted = new ArrayList<>();
        depots.forEach(element -> sorted.add(element.getAsJsonObject()));
        sorted.sort((a, b) -> {
            boolean ain = included.contains(a.get("id").getAsString());
            boolean bin = included.contains(b.get("id").getAsString());
            return ain != bin ? (ain ? -1 : 1) : Integer.compare(distinct(b), distinct(a));
        });
        for (JsonObject depot : sorted) {
            for (JsonElement stop : depot.getAsJsonArray("stops")) {
                String name = stop.getAsJsonArray().get(1).getAsString();
                if (!stations.contains(name)) {
                    stations.add(name);
                }
            }
        }
    }

    private static int distinct(JsonObject depot) {
        List<String> names = new ArrayList<>();
        for (JsonElement stop : depot.getAsJsonArray("stops")) {
            String name = stop.getAsJsonArray().get(1).getAsString();
            if (!names.contains(name)) {
                names.add(name);
            }
        }
        return names.size();
    }

    private void drawTip(DrawContext c, TextRenderer font, int mx, int my, int x, int w) {
        if (tip == null) {
            return;
        }
        String[] lines = tip.split("\n");
        int tw = 0;
        for (String text : lines) {
            tw = Math.max(tw, font.getWidth(text));
        }
        int tx = Math.max(x, Math.min(mx + 8, x + w - tw - 8));
        int ty = my + 12;
        c.getMatrices().push();
        c.getMatrices().translate(0, 0, 300);
        FlatUi.rect(c, tx - 4, ty - 3, tw + 8, lines.length * 10 + 5, 0xF0101014);
        FlatUi.outline(c, tx - 4, ty - 3, tw + 8, lines.length * 10 + 5, FlatUi.BORDER_STRONG);
        for (int i = 0; i < lines.length; i++) {
            c.drawText(font, lines[i], tx, ty + i * 10, i == 0 ? FlatUi.TEXT : FlatUi.TEXT_DIM, false);
        }
        c.getMatrices().pop();
    }

    private static String trim(TextRenderer font, String text, int width) {
        if (font.getWidth(text) <= width) {
            return text;
        }
        return font.trimToWidth(text, Math.max(0, width - font.getWidth("…"))) + "…";
    }

    // ------------------------------------------------------------------ clicks

    public void click(int code) {
        JsonObject snapshot = ClientServicePlans.snapshot(line);
        if (snapshot == null) {
            return;
        }
        JsonArray depots = snapshot.getAsJsonArray("depots");
        if (code >= CHIP) {
            List<String> shown = new ArrayList<>(shownOrder(snapshot));
            int index = code - CHIP;
            if (index < shown.size() && !included.isEmpty()) {
                if (Screen.hasShiftDown()) {
                    shown.remove(index);
                } else {
                    shown.set(index, included.get((included.indexOf(shown.get(index)) + 1) % included.size()));
                }
                order.clear();
                order.addAll(shown);
                dirty = true;
            }
            return;
        }
        if (code >= STATION) {
            // The pin goes to this station; clicking again steps through its platforms.
            int index = code - STATION;
            if (index < stations.size()) {
                List<String> here = new ArrayList<>();
                for (JsonElement element : depots) {
                    JsonObject depot = element.getAsJsonObject();
                    if (!included.contains(depot.get("id").getAsString())) {
                        continue;
                    }
                    for (JsonElement stop : depot.getAsJsonArray("stops")) {
                        JsonArray call = stop.getAsJsonArray();
                        if (call.get(1).getAsString().equals(stations.get(index)) && !here.contains(call.get(0).getAsString())) {
                            here.add(call.get(0).getAsString());
                        }
                    }
                }
                if (!here.isEmpty()) {
                    timingId = here.get((here.indexOf(timingId) + 1) % here.size());
                    dirty = true;
                }
            }
            return;
        }
        if (code >= DEPOT) {
            if (code - DEPOT < depots.size()) {
                String id = depots.get(code - DEPOT).getAsJsonObject().get("id").getAsString();
                if (!included.remove(id)) {
                    included.add(id);
                }
                dirty = true;
            }
            return;
        }
        int step = Screen.hasShiftDown() ? 1 : 5;
        switch (code) {
            case LESS -> {
                headwaySeconds = Math.max(10, headwaySeconds - step);
                dirty = true;
            }
            case MORE -> {
                headwaySeconds = headwaySeconds == 0 ? 120 : Math.min(3600, headwaySeconds + step);
                dirty = true;
            }
            case ADD_CHIP -> {
                List<String> shown = new ArrayList<>(shownOrder(snapshot));
                if (!included.isEmpty()) {
                    shown.add(included.get(0));
                    order.clear();
                    order.addAll(shown);
                    dirty = true;
                }
            }
            case AUTO -> {
                order.clear();
                dirty = true;
            }
            case CHECK -> send("check", snapshot);
            case APPLY -> send("apply", snapshot);
            case FORCE -> send("force", snapshot);
            case REVERT -> {
                dirty = false;
                ClientServicePlans.request("revert", line, "");
            }
            case REMOVE -> {
                dirty = false;
                ClientServicePlans.request("remove", line, "");
            }
            default -> {
            }
        }
    }

    private void send(String action, JsonObject snapshot) {
        String spec = spec(snapshot);
        dirty = false; // the answer's plan is this draft
        sent = true;
        ClientServicePlans.request(action, line, spec);
    }
}
