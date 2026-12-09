package com.stationannouncer.mtraddon.schedule;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.mixin.PacketRequestResponseInvoker;
import com.stationannouncer.mtraddon.AddonServerConfig;
import com.stationannouncer.mtraddon.LineStyles;
import com.stationannouncer.mtraddon.interline.InterlineService;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import org.mtr.core.data.Depot;
import org.mtr.core.operation.UpdateDataRequest;
import org.mtr.core.serializer.JsonReader;
import org.mtr.core.simulation.Simulator;
import org.mtr.core.tool.Utilities;
import org.mtr.libraries.it.unimi.dsi.fastutil.longs.LongArrayList;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.packet.PacketUpdateData;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * The service plans of a world (SCHEDULING_PLAN.md §1) and their translation into MTR.
 *
 * <p>A plan is not a second timetable: <b>Apply</b> switches each of the plan's depots to
 * MTR's own real-time departure list and writes the generated times through MTR's update
 * packet, so MTR's depot screen shows and edits exactly what runs. The depot's mode and
 * list from before the first Apply are kept and <b>Revert</b> puts them back. A list that
 * no longer equals what the plan wrote was edited in MTR; the plan reports that instead of
 * overwriting it silently.</p>
 *
 * <p>Every Apply is replayed first ({@link ServicePlan#evaluate}); a plan that would drop
 * trips or queue trains is refused unless forced.</p>
 *
 * <p>Stored in {@code <save>/station-announcer-addon/service_plans.json}. All state is
 * touched on the server thread; MTR data only on the simulator thread.</p>
 */
public final class ServicePlans {
    /** Screen → server: request id, action (get|check|save|apply|force|revert|remove), line, plan spec ("" = none). */
    public static final Identifier REQUEST_C2S = StationAnnouncer.id("service_plan");
    /** Server → screen: request id, the line's snapshot as JSON (see {@link #snapshot}). */
    public static final Identifier REPLY_S2C = StationAnnouncer.id("service_plan_reply");
    /** Server → every client, on join and after each change: count, then (line, applied) per plan. */
    public static final Identifier PLANS_S2C = StationAnnouncer.id("service_plans");
    public static final int MAX_SPEC = 8_000;
    public static final int MAX_REPLY = 60_000;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<String, Stored> PLANS = new LinkedHashMap<>();
    private static Path path;
    private static MinecraftServer running;

    private ServicePlans() {
    }

    /** What a depot ran before the plan first touched it, and what the plan last wrote. */
    private static final class Saved {
        boolean wasRealTime;
        long[] previous = new long[0];
        long[] written = new long[0];
    }

    private static final class Stored {
        String dimension;
        ServicePlan.Plan plan;
        boolean applied;
        final Map<Long, Saved> depots = new LinkedHashMap<>();
    }

    /** One line of a status report. */
    public record Status(String line, String dimension, boolean applied, List<String> notes) {
    }

    // ------------------------------------------------------------------ lifecycle

    public static void register() {
        ServerLifecycleEvents.SERVER_STARTED.register(ServicePlans::load);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            PLANS.clear();
            path = null;
            running = null;
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> sender.sendPacket(PLANS_S2C, planList()));
        ServerPlayNetworking.registerGlobalReceiver(REQUEST_C2S, (server, player, handler, buf, sender) -> {
            int requestId = buf.readVarInt();
            String action = buf.readString(16);
            String line = buf.readString(128);
            String spec = buf.readString(MAX_SPEC);
            server.execute(() -> request(server, player, requestId, action, line, spec));
        });
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("serviceplan")
                        .requires(source -> source.hasPermissionLevel(2))
                        .then(CommandManager.literal("list").executes(context -> list(Ctx.of(context.getSource()))))
                        .then(CommandManager.literal("put")
                                .then(CommandManager.argument("json", StringArgumentType.greedyString())
                                        .executes(context -> put(Ctx.of(context.getSource()), StringArgumentType.getString(context, "json")))))
                        .then(action("check", false))
                        .then(action("apply", false))
                        .then(action("force", true))
                        .then(action("revert", false))
                        .then(action("remove", false))
                        .then(action("status", false))));
    }

    private static com.mojang.brigadier.builder.LiteralArgumentBuilder<ServerCommandSource> action(String name, boolean force) {
        return CommandManager.literal(name)
                .then(CommandManager.argument("line", StringArgumentType.greedyString())
                        .executes(context -> run(Ctx.of(context.getSource()), name, StringArgumentType.getString(context, "line"), force)));
    }

    private static String key(String dimension, String line) {
        return dimension + "|" + line.trim().toLowerCase(java.util.Locale.ROOT);
    }

    // ------------------------------------------------------------------ commands

    private static int list(Ctx source) {
        List<String> lines = new ArrayList<>();
        PLANS.values().forEach(stored -> lines.add(describe(stored)));
        reply(source, lines.isEmpty() ? List.of("No service plans.") : lines, false);
        return 1;
    }

    private static String describe(Stored stored) {
        StringBuilder text = new StringBuilder(stored.plan.line()).append(stored.applied ? " (applied)" : " (not applied)");
        for (ServicePlan.Period period : stored.plan.periods()) {
            text.append(" · ").append(clock(period.startMillis())).append("–").append(clock(period.endMillis()))
                    .append(" every ").append(period.headwayMillis() / 1000).append(" s: ").append(String.join(" ", period.pattern()));
        }
        return text.toString();
    }

    /**
     * {@code /serviceplan put {"line":"Line 2","timing":"Slauson/4","headway":120,"pattern":"Full Full Short",
     * "variants":{"Full":"Line 2 - 187","Short":"Line 2 - Slouson"}}} — depots and the timing
     * platform by name or id; {@code "pattern":"auto"} spreads the variants by fleet size;
     * {@code "periods":[{"start":"07:00","end":"09:00","headway":120,"pattern":"…"}]} instead
     * of one all-day headway. Stores the plan (not applied) and reports the replay.
     */
    private static int put(Ctx source, String text) {
        JsonObject spec;
        try {
            spec = JsonParser.parseString(text).getAsJsonObject();
        } catch (Exception e) {
            reply(source, List.of("Not valid JSON: " + e.getMessage()), true);
            return 0;
        }
        withRailway(source, (simulator, dump) -> {
            ServicePlan.Plan plan;
            try {
                plan = resolve(spec, dump);
            } catch (RuntimeException e) {
                reply(source, List.of(e instanceof IllegalArgumentException ? e.getMessage() : "That plan is incomplete: " + e), true);
                return;
            }
            ServicePlan.Check check = ServicePlan.evaluate(plan, dump.depots, dump.holds, dump.maxHoldMillis);
            List<String> lines = report(plan, check, dump);
            source.getServer().execute(() -> {
                Stored stored = PLANS.computeIfAbsent(key(simulator.dimension, plan.line()), k -> new Stored());
                stored.dimension = simulator.dimension;
                stored.plan = plan;
                save();
                lines.add(0, "Stored plan \"" + plan.line() + "\"" + (stored.applied ? " (the applied lists are unchanged until Apply)" : " (not applied)") + ".");
                reply(source, lines, false);
            });
        });
        return 1;
    }

    private static ServicePlan.Plan resolve(JsonObject spec, ScheduleDump dump) {
        String line = spec.get("line").getAsString().trim();
        long timing = platform(dump, spec.get("timing").getAsString());
        List<ServicePlan.Variant> variants = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        List<Integer> fleet = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : spec.getAsJsonObject("variants").entrySet()) {
            String name = entry.getValue().getAsString();
            ScheduleSim.Depot depot = name.matches("-?\\d+") ? dump.depots.get(Long.parseLong(name)) : dump.depot(name);
            if (depot == null) {
                throw new IllegalArgumentException("No depot named \"" + name + "\".");
            }
            variants.add(new ServicePlan.Variant(entry.getKey(), depot.id(), ServicePlan.AUTO_OFFSET));
            keys.add(entry.getKey());
            int trains = 0;
            for (ScheduleSim.Siding siding : depot.sidings()) {
                trains += Math.max(0, siding.trains());
            }
            fleet.add(Math.max(1, trains));
        }
        List<String> auto = ServicePlan.spread(keys.toArray(new String[0]), fleet.stream().mapToInt(Integer::intValue).toArray());
        List<ServicePlan.Period> periods = new ArrayList<>();
        if (spec.has("periods")) {
            for (JsonElement element : spec.getAsJsonArray("periods")) {
                JsonObject json = element.getAsJsonObject();
                periods.add(new ServicePlan.Period(clock(json.get("start").getAsString()), clock(json.get("end").getAsString()),
                        json.get("headway").getAsLong() * 1000, pattern(json.get("pattern").getAsString(), auto)));
            }
        } else {
            periods.add(new ServicePlan.Period(0, ServicePlan.REAL_DAY, spec.get("headway").getAsLong() * 1000,
                    pattern(spec.get("pattern").getAsString(), auto)));
        }
        return new ServicePlan.Plan(line, timing, variants, periods);
    }

    private static List<String> pattern(String text, List<String> auto) {
        return text.trim().equalsIgnoreCase("auto") ? auto : ServicePlan.pattern(text);
    }

    private static long platform(ScheduleDump dump, String text) {
        if (text.matches("-?\\d+")) {
            return Long.parseLong(text);
        }
        int slash = text.lastIndexOf('/');
        long id = slash < 0 ? 0 : dump.platform(text.substring(0, slash).trim(), text.substring(slash + 1).trim());
        if (id == 0) {
            throw new IllegalArgumentException("No platform \"" + text + "\" (write it as Station/Platform).");
        }
        return id;
    }

    private static int run(Ctx source, String action, String line, boolean force) {
        Simulator simulator = InterlineService.simulatorFor(source.getWorld());
        Stored stored = simulator == null ? null : PLANS.get(key(simulator.dimension, line));
        if (stored == null) {
            reply(source, List.of("No service plan \"" + line + "\" in this dimension."), true);
            return 0;
        }
        switch (action) {
            case "check" -> withRailway(source, (sim, dump) ->
                    reply(source, report(stored.plan, ServicePlan.evaluate(stored.plan, dump.depots, dump.holds, dump.maxHoldMillis), dump), false));
            case "apply", "force" -> apply(source, stored, force);
            case "revert" -> revert(source, stored, false);
            case "remove" -> revert(source, stored, true);
            default -> status(source, stored);
        }
        return 1;
    }

    // ------------------------------------------------------------------ screens

    /**
     * Server thread. The same actions as the commands; whatever happened, the answer is
     * the line's snapshot with the action's report lines in it. Reading needs nothing;
     * every change needs MTR edit rights ({@code AddonServerConfig.canEdit}).
     */
    private static void request(MinecraftServer server, ServerPlayerEntity player, int requestId, String action, String line, String spec) {
        ServerWorld world = player.getServerWorld();
        Ctx ctx = new Ctx(server, world, null, (lines, error) -> sendSnapshot(server, player, world, requestId, line, lines, error));
        boolean reads = action.equals("get") || action.equals("check") && spec.isEmpty();
        // (Check with a draft stores the draft, so it needs edit rights too.)
        if (!reads && !AddonServerConfig.canEdit(player)) {
            reply(ctx, List.of("You need permission to edit the railway to change service plans."), true);
            return;
        }
        switch (action) {
            case "get" -> reply(ctx, List.of(), false);
            case "save" -> put(ctx, spec);
            case "check", "apply", "force", "revert", "remove" -> {
                if (spec.isEmpty() || action.equals("revert") || action.equals("remove")) {
                    run(ctx, action, line, action.equals("force"));
                } else {
                    // The screen's draft first, then the action on what was stored.
                    put(new Ctx(server, world, null, (lines, error) -> {
                        if (error) {
                            reply(ctx, lines, true);
                        } else if (action.equals("check")) {
                            reply(ctx, lines, false);
                        } else {
                            run(ctx, action, line, action.equals("force"));
                        }
                    }), spec);
                }
            }
            default -> reply(ctx, List.of("Unknown action."), true);
        }
    }

    private static void sendSnapshot(MinecraftServer server, ServerPlayerEntity player, ServerWorld world, int requestId,
                                     String line, List<String> lines, boolean error) {
        Simulator simulator = InterlineService.simulatorFor(world);
        if (simulator == null || player.isDisconnected()) {
            return;
        }
        Stored stored = PLANS.get(key(simulator.dimension, line));
        JsonObject planJson = stored == null ? null : stored.plan.toJson();
        boolean applied = stored != null && stored.applied;
        Map<Long, long[]> written = new HashMap<>();
        if (stored != null) {
            stored.depots.forEach((depotId, saved) -> written.put(depotId, saved.written));
        }
        Map<Long, String> managed = new HashMap<>();
        for (Stored other : PLANS.values()) {
            if (other.applied && other.dimension.equals(simulator.dimension)) {
                other.depots.keySet().forEach(depotId -> managed.put(depotId, other.plan.line()));
            }
        }
        simulator.run(() -> {
            JsonObject json;
            try {
                json = snapshot(simulator, line, planJson, applied, written, managed);
            } catch (Throwable t) {
                StationAnnouncer.LOGGER.warn("Service plan snapshot failed", t);
                json = new JsonObject();
                json.addProperty("line", line);
            }
            JsonArray report = new JsonArray();
            lines.forEach(report::add);
            json.add("report", report);
            json.addProperty("error", error);
            String text = json.toString();
            server.execute(() -> {
                if (player.isDisconnected()) {
                    return;
                }
                PacketByteBuf buf = PacketByteBufs.create();
                buf.writeVarInt(requestId);
                buf.writeString(text.length() > MAX_REPLY ? "{}" : text, MAX_REPLY);
                ServerPlayNetworking.send(player, REPLY_S2C, buf);
            });
        });
    }

    /**
     * Simulator thread. Everything the Service tab shows for one line:
     * {@code plan} (or absent), {@code applied}, {@code depots} — the line's depots (any
     * route of theirs is on the line) with fleet, round trip, timetable source, the plan
     * managing them and whether MTR's list still equals what the plan wrote — and
     * {@code timing}: platforms those depots call at, most shared first.
     */
    private static JsonObject snapshot(Simulator simulator, String line, JsonObject planJson, boolean applied,
                                       Map<Long, long[]> written, Map<Long, String> managed) {
        JsonObject root = new JsonObject();
        root.addProperty("line", line);
        root.addProperty("applied", applied);
        if (planJson != null) {
            root.add("plan", planJson);
        }
        JsonObject dump = ScheduleExport.build(simulator);
        JsonObject routes = dump.getAsJsonObject("routes");
        JsonObject platforms = dump.getAsJsonObject("platforms");
        JsonArray depots = new JsonArray();
        Map<Long, Integer> calls = new LinkedHashMap<>(); // platform id → depots calling there
        for (JsonElement element : dump.getAsJsonArray("depots")) {
            JsonObject d = element.getAsJsonObject();
            long id = d.get("id").getAsLong();
            boolean onLine = written.containsKey(id);
            JsonArray names = new JsonArray();
            for (JsonElement routeId : d.getAsJsonArray("routeIds")) {
                JsonObject route = routes.getAsJsonObject(routeId.getAsString());
                if (route != null) {
                    String name = route.get("name").getAsString();
                    names.add(name);
                    onLine |= LineStyles.lineKey(name).equalsIgnoreCase(line);
                }
            }
            if (!onLine) {
                continue;
            }
            int trains = 0;
            int sidings = 0;
            boolean unlimited = false;
            boolean manual = true;
            long roundTrip = 0;
            java.util.Set<Long> seen = new java.util.LinkedHashSet<>();
            JsonArray stopOrder = new JsonArray();
            for (JsonElement se : d.getAsJsonArray("sidings")) {
                JsonObject siding = se.getAsJsonObject();
                int count = siding.get("trains").getAsInt();
                if (count < 0) {
                    continue;
                }
                manual = false;
                sidings++;
                unlimited |= count == 0;
                trains += count;
                roundTrip = Math.max(roundTrip, siding.get("journeyMillis").getAsLong());
                for (JsonElement stop : siding.getAsJsonArray("stops")) {
                    seen.add(stop.getAsJsonArray().get(0).getAsLong());
                }
                if (stopOrder.isEmpty()) {
                    // One train's calls in order: what the tab draws the line from.
                    for (JsonElement stop : siding.getAsJsonArray("stops")) {
                        String platformId = stop.getAsJsonArray().get(0).getAsString();
                        JsonObject platform = platforms.getAsJsonObject(platformId);
                        JsonArray call = new JsonArray();
                        call.add(platformId);
                        call.add(platform == null ? "?" : platform.get("station").getAsString());
                        call.add(platform == null ? "?" : platform.get("name").getAsString());
                        stopOrder.add(call);
                    }
                }
            }
            seen.forEach(platformId -> calls.merge(platformId, 1, Integer::sum));
            JsonObject out = new JsonObject();
            out.addProperty("id", Long.toString(id));
            out.addProperty("name", d.get("name").getAsString());
            out.add("routes", names);
            out.addProperty("sidings", sidings);
            out.addProperty("trains", unlimited ? 0 : trains);
            out.addProperty("manual", manual);
            out.addProperty("roundTripSeconds", roundTrip / 1000);
            out.addProperty("realTime", d.get("realTime").getAsBoolean());
            out.addProperty("departures", d.getAsJsonArray("realTimeDepartures").size());
            out.addProperty("managedBy", managed.getOrDefault(id, ""));
            out.add("stops", stopOrder);
            long[] wrote = written.get(id);
            if (wrote != null && applied) {
                JsonArray list = d.getAsJsonArray("realTimeDepartures");
                boolean same = d.get("realTime").getAsBoolean() && list.size() == wrote.length;
                for (int i = 0; same && i < wrote.length; i++) {
                    same = list.get(i).getAsLong() == wrote[i];
                }
                out.addProperty("edited", !same);
            }
            depots.add(out);
        }
        root.add("depots", depots);
        List<Map.Entry<Long, Integer>> order = new ArrayList<>(calls.entrySet());
        order.sort((a, b) -> Integer.compare(b.getValue(), a.getValue())); // stable: route order within a tie
        JsonArray timing = new JsonArray();
        for (Map.Entry<Long, Integer> entry : order) {
            JsonObject platform = platforms.getAsJsonObject(Long.toString(entry.getKey()));
            if (platform == null || timing.size() >= 60) {
                continue;
            }
            JsonObject out = new JsonObject();
            out.addProperty("id", Long.toString(entry.getKey()));
            out.addProperty("label", platform.get("station").getAsString() + " · " + platform.get("name").getAsString());
            out.addProperty("depots", entry.getValue());
            timing.add(out);
        }
        root.add("timing", timing);
        if (planJson != null) {
            // The stored plan replayed on the railway as it is now: spacing per platform, what runs, what breaks.
            ServicePlan.Plan plan = ServicePlan.Plan.fromJson(planJson);
            ScheduleDump railway = new ScheduleDump(dump);
            ServicePlan.Check check = ServicePlan.evaluate(plan, railway.depots, railway.holds, railway.maxHoldMillis);
            // Hold rules that keep this plan's trains: platform id → [times, average s, longest s].
            JsonObject holds = new JsonObject();
            check.holds().forEach((platformId, sum) -> {
                JsonArray triple = new JsonArray();
                triple.add(sum[0]);
                triple.add(sum[1] / Math.max(1, sum[0]) / 1000);
                triple.add(sum[2] / 1000);
                holds.add(Long.toString(platformId), triple);
            });
            root.add("holds", holds);
            JsonObject gaps = new JsonObject();
            check.gaps().forEach((platformId, range) -> {
                JsonArray pair = new JsonArray();
                pair.add(range[0] / 1000);
                pair.add(range[1] / 1000);
                gaps.add(Long.toString(platformId), pair);
            });
            root.add("gaps", gaps);
            JsonArray problems = new JsonArray();
            check.problems().forEach(problems::add);
            root.add("problems", problems);
            if (!plan.periods().isEmpty()) {
                root.addProperty("runningHeadway", ServicePlan.runningHeadway(plan.periods().get(0)) / 1000);
            }
        }
        return root;
    }

    // ------------------------------------------------------------------ apply / revert

    private static void apply(Ctx source, Stored stored, boolean force) {
        ServerWorld world = source.getWorld();
        MinecraftServer server = source.getServer();
        withRailway(source, (simulator, dump) -> {
            ServicePlan.Check check = ServicePlan.evaluate(stored.plan, dump.depots, dump.holds, dump.maxHoldMillis);
            List<String> lines = report(stored.plan, check, dump);
            if (check.lists().isEmpty() || !check.clean() && !force) {
                lines.add("Not applied. " + (check.lists().isEmpty() ? "" : "\"/serviceplan force " + stored.plan.line() + "\" writes it anyway."));
                reply(source, lines, true);
                return;
            }
            // Simulator thread: what each depot runs now, before anything is written.
            Map<Long, Saved> now = new HashMap<>();
            for (long depotId : check.lists().keySet()) {
                Depot depot = simulator.depotIdMap.get(depotId);
                if (depot != null) {
                    Saved saved = new Saved();
                    saved.wasRealTime = depot.getUseRealTime();
                    saved.previous = depot.getRealTimeDepartures().toLongArray();
                    now.put(depotId, saved);
                }
            }
            server.execute(() -> {
                Map<Long, Mode> modes = new LinkedHashMap<>();
                check.lists().forEach((depotId, list) -> {
                    Saved saved = stored.depots.get(depotId);
                    if (saved == null) {
                        saved = now.get(depotId); // first Apply: this is what Revert restores
                        if (saved == null) {
                            return;
                        }
                        stored.depots.put(depotId, saved);
                    }
                    saved.written = list;
                    modes.put(depotId, new Mode(true, list));
                });
                // A depot the plan no longer uses goes back to what it ran before.
                stored.depots.entrySet().removeIf(entry -> {
                    if (modes.containsKey(entry.getKey())) {
                        return false;
                    }
                    modes.put(entry.getKey(), new Mode(entry.getValue().wasRealTime, entry.getValue().previous));
                    return true;
                });
                stored.applied = true;
                save();
                write(server, simulator, world, modes);
                lines.add("Applied: " + modes.size() + " depots now run MTR real-time lists written by this plan.");
                reply(source, lines, false);
            });
        });
    }

    private static void revert(Ctx source, Stored stored, boolean remove) {
        Simulator simulator = InterlineService.simulatorFor(source.getWorld());
        Map<Long, Mode> modes = new LinkedHashMap<>();
        stored.depots.forEach((depotId, saved) -> modes.put(depotId, new Mode(saved.wasRealTime, saved.previous)));
        boolean wasApplied = stored.applied;
        stored.depots.clear();
        stored.applied = false;
        if (remove) {
            PLANS.values().remove(stored);
        }
        save();
        if (wasApplied && simulator != null) {
            write(source.getServer(), simulator, source.getWorld(), modes);
        }
        String what = (remove ? "Removed" : "Reverted") + " \"" + stored.plan.line() + "\""
                + (wasApplied ? ": " + modes.size() + " depots are back on what they ran before." : " (it was not applied).");
        reply(source, List.of(what), false);
    }

    private static void status(Ctx source, Stored stored) {
        Simulator simulator = InterlineService.simulatorFor(source.getWorld());
        if (simulator == null) {
            reply(source, List.of("MTR has no railway simulation for this dimension."), true);
            return;
        }
        Map<Long, long[]> written = new HashMap<>();
        stored.depots.forEach((depotId, saved) -> written.put(depotId, saved.written));
        String head = describe(stored);
        simulator.run(() -> {
            List<String> lines = new ArrayList<>();
            lines.add(head);
            written.forEach((depotId, list) -> {
                Depot depot = simulator.depotIdMap.get(depotId.longValue());
                if (depot == null) {
                    lines.add("  depot " + depotId + ": deleted");
                } else if (!depot.getUseRealTime()) {
                    lines.add("  " + depot.getName() + ": switched back to frequency sliders in MTR");
                } else if (!Arrays.equals(depot.getRealTimeDepartures().toLongArray(), list)) {
                    lines.add("  " + depot.getName() + ": list edited in MTR (" + depot.getRealTimeDepartures().size() + " departures, the plan wrote " + list.length + ")");
                } else {
                    lines.add("  " + depot.getName() + ": " + list.length + " departures a day, as the plan wrote them");
                }
            });
            reply(source, lines, false);
        });
    }

    /** A depot's timetable source: MTR's real-time list, or its sliders (the list is kept either way). */
    private record Mode(boolean realTime, long[] departures) {
    }

    /**
     * Through MTR's own update path, as its depot screen does (see
     * {@code InterlineService.pushFrequencies}): each depot is serialised on the simulator
     * thread, re-read into a detached copy, given its mode and list, and sent as
     * {@code PacketUpdateData} — the simulator takes it and every client is told.
     */
    private static void write(MinecraftServer server, Simulator simulator, ServerWorld world, Map<Long, Mode> modes) {
        if (modes.isEmpty()) {
            return;
        }
        simulator.run(() -> {
            Map<Long, org.mtr.libraries.com.google.gson.JsonObject> serialized = new HashMap<>();
            for (long depotId : modes.keySet()) {
                Depot depot = simulator.depotIdMap.get(depotId);
                if (depot != null) {
                    serialized.put(depotId, Utilities.getJsonObjectFromData(depot));
                }
            }
            server.execute(() -> {
                try {
                    MinecraftClientData scratch = new MinecraftClientData();
                    UpdateDataRequest update = new UpdateDataRequest(scratch);
                    serialized.forEach((depotId, json) -> {
                        Depot copy = new Depot(new JsonReader(json), scratch);
                        Mode mode = modes.get(depotId);
                        copy.setUseRealTime(mode.realTime());
                        LongArrayList list = copy.getRealTimeDepartures();
                        list.clear();
                        for (long departure : mode.departures()) {
                            list.add(departure);
                        }
                        update.addDepot(copy);
                    });
                    PacketUpdateData packet = new PacketUpdateData(update);
                    ((PacketRequestResponseInvoker) (Object) packet).stationAnnouncer$runServerOutbound(
                            new org.mtr.mapping.holder.ServerWorld(world), null);
                    StationAnnouncer.LOGGER.info("[schedule] wrote the timetable of {} depots", serialized.size());
                } catch (Throwable t) {
                    StationAnnouncer.LOGGER.warn("Could not write depot timetables", t);
                }
            });
        });
    }

    // ------------------------------------------------------------------ helpers

    private interface Railway {
        void accept(Simulator simulator, ScheduleDump dump);
    }

    /** Simulator thread: the railway as it is now, in the replay's form. */
    private static void withRailway(Ctx source, Railway action) {
        Simulator simulator = InterlineService.simulatorFor(source.getWorld());
        if (simulator == null) {
            reply(source, List.of("MTR has no railway simulation for this dimension."), true);
            return;
        }
        simulator.run(() -> {
            try {
                action.accept(simulator, new ScheduleDump(ScheduleExport.build(simulator)));
            } catch (Throwable t) {
                StationAnnouncer.LOGGER.warn("Service plan action failed", t);
                reply(source, List.of("Failed: " + t), true);
            }
        });
    }

    private static List<String> report(ServicePlan.Plan plan, ServicePlan.Check check, ScheduleDump dump) {
        List<String> lines = new ArrayList<>();
        for (ServicePlan.Variant variant : check.variants()) {
            long[] list = check.lists().get(variant.depotId());
            lines.add("  " + variant.key() + " = " + dump.depotNames.get(variant.depotId()) + ": " + (list == null ? 0 : list.length)
                    + " departures a day, " + variant.offsetMillis() / 1000 + " s to the timing point");
        }
        for (ServicePlan.Period period : plan.periods()) {
            double running = ServicePlan.runningHeadway(period);
            if (Math.abs(running - period.headwayMillis()) >= 50) {
                lines.add(String.format("  %d s asked, runs every %.1f s so the pattern repeats exactly over a real day",
                        period.headwayMillis() / 1000, running / 1000));
            }
        }
        if (check.trips() > 0) {
            lines.add("  replay: " + check.trips() + " trips, " + check.minGap() / 1000 + "–" + check.maxGap() / 1000 + " s apart at "
                    + dump.platformLabel(plan.timingPlatformId()));
        }
        check.holds().forEach((platformId, sum) -> lines.add("  hold rule at " + dump.platformLabel(platformId) + ": keeps "
                + sum[0] + " trains, " + sum[1] / Math.max(1, sum[0]) / 1000 + " s on average, " + sum[2] / 1000 + " s at most"));
        for (String problem : check.problems()) {
            lines.add("  ! " + problem);
        }
        if (check.clean()) {
            lines.add("  no dropped trips, no queueing");
        }
        return lines;
    }

    /**
     * Who asked: a command (lines go to its feedback) or a screen (lines go back in one
     * packet). Every action ends in exactly one {@link #reply}.
     */
    private record Ctx(MinecraftServer server, ServerWorld world, ServerCommandSource command, BiConsumer<List<String>, Boolean> done) {
        static Ctx of(ServerCommandSource source) {
            return new Ctx(source.getServer(), source.getWorld(), source, null);
        }

        MinecraftServer getServer() {
            return server;
        }

        ServerWorld getWorld() {
            return world;
        }
    }

    /** Any thread: the action's whole answer, delivered on the server thread. */
    private static void reply(Ctx source, List<String> lines, boolean error) {
        List<String> copy = List.copyOf(lines);
        copy.forEach(line -> StationAnnouncer.LOGGER.info("[schedule] {}", line));
        source.server().execute(() -> {
            if (source.command() != null) {
                for (String line : copy) {
                    if (error) {
                        source.command().sendError(Text.literal(line));
                    } else {
                        source.command().sendFeedback(() -> Text.literal(line), false);
                    }
                }
            }
            if (source.done() != null) {
                source.done().accept(copy, error);
            }
        });
    }

    private static String clock(long millis) {
        long minutes = Math.floorMod(millis, ServicePlan.REAL_DAY) / 60_000;
        return millis >= ServicePlan.REAL_DAY ? "24:00" : String.format("%02d:%02d", minutes / 60, minutes % 60);
    }

    private static long clock(String text) {
        String[] parts = text.trim().split(":");
        return (Long.parseLong(parts[0]) * 60 + (parts.length > 1 ? Long.parseLong(parts[1]) : 0)) * 60_000;
    }

    // ------------------------------------------------------------------ storage

    private static PacketByteBuf planList() {
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeVarInt(PLANS.size());
        for (Stored stored : PLANS.values()) {
            buf.writeString(stored.plan.line(), 128);
            buf.writeBoolean(stored.applied);
        }
        return buf;
    }

    private static void load(MinecraftServer server) {
        running = server;
        path = server.getSavePath(WorldSavePath.ROOT).resolve("station-announcer-addon").resolve("service_plans.json").normalize();
        PLANS.clear();
        try {
            if (!Files.exists(path)) {
                return;
            }
            for (JsonElement element : JsonParser.parseString(Files.readString(path)).getAsJsonObject().getAsJsonArray("plans")) {
                JsonObject json = element.getAsJsonObject();
                Stored stored = new Stored();
                stored.dimension = json.get("dimension").getAsString();
                stored.plan = ServicePlan.Plan.fromJson(json.getAsJsonObject("plan"));
                stored.applied = json.get("applied").getAsBoolean();
                for (Map.Entry<String, JsonElement> entry : json.getAsJsonObject("depots").entrySet()) {
                    JsonObject d = entry.getValue().getAsJsonObject();
                    Saved saved = new Saved();
                    saved.wasRealTime = d.get("wasRealTime").getAsBoolean();
                    saved.previous = longs(d.getAsJsonArray("previous"));
                    saved.written = longs(d.getAsJsonArray("written"));
                    stored.depots.put(Long.parseLong(entry.getKey()), saved);
                }
                PLANS.put(key(stored.dimension, stored.plan.line()), stored);
            }
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not read {}, no service plans", path, e);
        }
    }

    private static void save() {
        Path file = path;
        if (file == null) {
            return;
        }
        JsonArray plans = new JsonArray();
        for (Stored stored : PLANS.values()) {
            JsonObject json = new JsonObject();
            json.addProperty("dimension", stored.dimension);
            json.add("plan", stored.plan.toJson());
            json.addProperty("applied", stored.applied);
            JsonObject depots = new JsonObject();
            stored.depots.forEach((depotId, saved) -> {
                JsonObject d = new JsonObject();
                d.addProperty("wasRealTime", saved.wasRealTime);
                d.add("previous", longs(saved.previous));
                d.add("written", longs(saved.written));
                depots.add(Long.toString(depotId), d);
            });
            json.add("depots", depots);
            plans.add(json);
        }
        if (running != null) {
            running.getPlayerManager().getPlayerList().forEach(player -> ServerPlayNetworking.send(player, PLANS_S2C, planList()));
        }
        JsonObject root = new JsonObject();
        root.add("plans", plans);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(root));
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not write {}", file, e);
        }
    }

    private static JsonArray longs(long[] values) {
        JsonArray out = new JsonArray();
        for (long value : values) {
            out.add(value);
        }
        return out;
    }

    private static long[] longs(JsonArray values) {
        long[] out = new long[values.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = values.get(i).getAsLong();
        }
        return out;
    }

    /** Server thread: every plan with what it manages, for the screens. */
    public static List<Status> statuses() {
        List<Status> out = new ArrayList<>();
        for (Stored stored : PLANS.values()) {
            out.add(new Status(stored.plan.line(), stored.dimension, stored.applied, List.of(describe(stored))));
        }
        return out;
    }

    /** Server thread: the plan that manages a depot, or null. */
    public static String planOf(String dimension, long depotId) {
        for (Stored stored : PLANS.values()) {
            if (stored.applied && stored.dimension.equals(dimension) && stored.depots.containsKey(depotId)) {
                return stored.plan.line();
            }
        }
        return null;
    }
}
