package com.stationannouncer.client.mtraddon.cab;

import com.stationannouncer.client.render.OverlayBuffers;
import com.stationannouncer.client.StationAnnouncerKeys;
import com.stationannouncer.client.mtraddon.AddonClientConfig;
import com.stationannouncer.client.mtraddon.ClientAccessibility;
import com.stationannouncer.client.mtraddon.DrivingHud;
import com.stationannouncer.client.mtraddon.crew.CrewView;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.render.VertexConsumerProvider;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.text.OrderedText;
import net.minecraft.text.Text;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.mtr.core.data.Position;
import org.mtr.core.data.SimplifiedRoute;
import org.mtr.core.data.SimplifiedRoutePlatform;
import org.mtr.core.data.Station;
import org.mtr.mod.client.MinecraftClientData;
import org.mtr.mod.data.VehicleExtension;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * PASSENGER QUESTIONS — the job-simulator bit of the conductor expansion (CONDUCTOR_PLAN.md §3.4;
 * Thomas: "passengers came and asked questions occasionally … to make it like job simulator",
 * switchable). Client-only and cosmetic, built on {@link CabPassengers}' crowd.
 *
 * <p><b>Who is asked.</b> The guard, or the driver when no guard is aboard (OPTO). At most one
 * question per stop, rolled when the doors open ({@code cabQuestions}: off / rare / normal / often;
 * rare and normal skip the stop right after a question). 2–5 s after the doors open a waiting
 * passenger near the crew spot walks to the platform edge beside the player ({@link PaxPerson#ASK_WALK}),
 * then asks ({@link PaxPerson#ASKING}): a speech bubble over their head, a card on the HUD with
 * "[U] Answer" and a countdown. The answer key opens {@link CabQuestionScreen} (answers clicked or
 * picked with 1–3 INSIDE the screen — bare hotbar keys in the world would take the MTR key out of the
 * main hand and drop the crew role).</p>
 *
 * <p><b>Questions</b> (answers from the train's real route, MTR's client data):</p>
 * <ul>
 *   <li>stop — "does this train stop at X?" (a stop ahead on this route, or a nearby station it
 *       does not serve);</li>
 *   <li>dest — "is this the train to X?" (its destination, or the opposite terminal);</li>
 *   <li>next — "what's the next stop?" (three station names);</li>
 *   <li>elevator — "is there an elevator here?" (asked only where the station is marked step-free);</li>
 *   <li>hold — a runner far down the platform shouts "hold the door!": Hold = they keep running
 *       (+2 if they make it; if the doors shut first they are left behind as usual), Sorry = they
 *       give up and wait for the next train (no penalty).</li>
 * </ul>
 * Scoring through {@link CabScore#customer}: right +2, wrong −2, ignored (18 s, or the train
 * leaves) −1, "check the map" 0. A "yes, this train" answer sends them aboard.
 */
@Environment(EnvType.CLIENT)
public final class CabQuestions {
    private static final long ASK_MILLIS = 18_000;
    /** A passenger who cannot reach the window this fast is sent back without a question. */
    private static final long WALK_TIMEOUT_MILLIS = 12_000;
    private static final double ASKER_RANGE = 16;
    /** Chance of a question per stop for rare / normal / often. */
    private static final float[] CHANCE = {0f, 0.15f, 0.33f, 0.6f};
    // Mirrors CabHud's top-left destination panel (DEST_W 148, MARGIN 4) and event line (15 high).
    private static final int HUD_MARGIN = 4;
    private static final int HUD_DEST_W = 148;
    private static final int CARD_Y = HUD_MARGIN + 15 + 3;
    private static final int AMBER = 0xFFFFC04D;
    private static final int PANEL = 0xB80E1014;

    static final String STOP = "stop";
    static final String DEST = "dest";
    static final String NEXT = "next";
    static final String ELEVATOR = "elevator";
    static final String HOLD = "hold";

    /** One question on screen. Answer index → points and what happens to the passenger. */
    static final class Question {
        final String type;
        final String text;
        final String[] answers;
        /** Index of the right answer; -1 = none (hold); answers past {@link #neutralFrom} score 0. */
        final int correct;
        final int neutralFrom;
        /** Short subject for the report line ("stops at Morgan"). */
        final String subject;
        final PaxPerson person;
        /** For yes/no questions: answer 0 sends them aboard. */
        final boolean firstMeansBoard;
        long createdAt;
        long shownAt;
        boolean shown;
        boolean answered;

        Question(String type, String text, String[] answers, int correct, int neutralFrom, String subject,
                 PaxPerson person, boolean firstMeansBoard) {
            this.type = type;
            this.text = text;
            this.answers = answers;
            this.correct = correct;
            this.neutralFrom = neutralFrom;
            this.subject = subject;
            this.person = person;
            this.firstMeansBoard = firstMeansBoard;
        }

        long secondsLeft(long now) {
            return Math.max(0, (shownAt + ASK_MILLIS - now + 999) / 1000);
        }
    }

    private static KeyBinding answerKey;
    private static final Random RANDOM = new Random();

    @Nullable
    private static Question question;
    /** Runner who was promised the doors would be held (scored when they board). */
    @Nullable
    private static PaxPerson heldRunner;
    private static long currentStop;
    private static int stopTicks;
    private static int triggerAt;
    private static boolean rolled;
    private static boolean askedThisStop;
    private static boolean askedLastStop;
    /** Forced by the dev hook: the type to ask next (empty = random). */
    @Nullable
    private static String forced;

    private CabQuestions() {
    }

    /** Called from {@link CabPassengers#register()}. */
    static void register() {
        answerKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.station_announcer.cab_answer", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_U, StationAnnouncerKeys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(CabQuestions::tick);
        HudRenderCallback.EVENT.register(CabQuestions::renderCard);
        WorldRenderEvents.AFTER_ENTITIES.register(CabQuestions::renderBubble);
    }

    /** The question waiting for an answer (shown on the HUD), or null. */
    @Nullable
    static Question current() {
        return question != null && question.shown && !question.answered ? question : null;
    }

    static Text answerKeyName() {
        return answerKey == null ? Text.literal("?") : answerKey.getBoundKeyLocalizedText();
    }

    private static boolean enabled() {
        AddonClientConfig config = AddonClientConfig.get();
        return config.cabQuestions > 0 && config.cabPassengers;
    }

    /** The guard answers; a driver only when working alone. */
    private static boolean asksMe() {
        return CrewView.isGuard() || (CrewView.isDriver() && !CrewView.hasGuard());
    }

    // ------------------------------------------------------------------ tick

    private static void tick(MinecraftClient client) {
        boolean pressed = false;
        while (answerKey.wasPressed()) {
            pressed = true;
        }
        if (client.player == null) {
            return;
        }
        if (!enabled() || !asksMe()) {
            if (question != null) {
                drop(question, false);
            }
            currentStop = CabPassengers.sessionPlatformId();
            return;
        }
        long now = System.currentTimeMillis();
        if (pressed && current() != null && client.currentScreen == null) {
            client.setScreen(new CabQuestionScreen(current()));
        }

        long stop = CabPassengers.sessionPlatformId();
        if (stop != currentStop) {
            currentStop = stop;
            if (stop != 0) {
                askedLastStop = askedThisStop;
                askedThisStop = false;
                stopTicks = 0;
                triggerAt = 40 + RANDOM.nextInt(60);
                int level = MathHelper.clamp(AddonClientConfig.get().cabQuestions, 0, 3);
                boolean cooldown = askedLastStop && level < 3;
                rolled = forced != null || (!cooldown && RANDOM.nextFloat() < CHANCE[level]);
            }
        }
        if (stop != 0) {
            stopTicks++;
        }
        if (question == null && stop != 0 && rolled && !askedThisStop && stopTicks >= triggerAt
                && CabPassengers.sessionDoorsOpen()) {
            String type = forced;
            forced = null;
            rolled = false;
            ask(client, type == null ? "" : type);
        }

        Question q = question;
        if (q == null) {
            return;
        }
        if (!CabPassengers.alive(q.person)) {
            question = null; // despawned (crowd cleared, out of range)
            return;
        }
        if (q.type.equals(HOLD)) {
            if (q.shown && !q.answered && now - q.shownAt > ASK_MILLIS) {
                question = null; // nobody answered: they just keep running, nothing scored
            }
            return;
        }
        if (!q.shown && now - q.createdAt > WALK_TIMEOUT_MILLIS) {
            drop(q, false);
            return;
        }
        if (q.shown && !q.answered && now - q.shownAt > ASK_MILLIS) {
            ignored(q);
        }
    }

    /** Picks a question type that has data here and sends a passenger to ask it. */
    private static void ask(MinecraftClient client, String wanted) {
        Context context = Context.build(client);
        if (context == null) {
            return;
        }
        List<String> order = new ArrayList<>(List.of(STOP, DEST, NEXT, ELEVATOR, HOLD, STOP, NEXT));
        Collections.shuffle(order, RANDOM);
        if (!wanted.isEmpty()) {
            order.add(0, wanted);
        }
        double px = client.player.getX();
        double pz = client.player.getZ();
        for (String type : order) {
            Question q = type.equals(HOLD) ? hold(context, px, pz) : build(context, type, px, pz);
            if (q == null) {
                continue;
            }
            askedThisStop = true;
            q.createdAt = System.currentTimeMillis();
            question = q;
            if (type.equals(HOLD)) {
                q.shown = true;
                q.shownAt = q.createdAt;
            }
            return;
        }
    }

    @Nullable
    private static Question build(Context context, String type, double px, double pz) {
        String text;
        String[] answers;
        int correct;
        int neutralFrom;
        String subject;
        boolean board = false;
        switch (type) {
            case STOP -> {
                boolean yes = RANDOM.nextBoolean() && !context.ahead.isEmpty();
                String station = yes ? pick(context.ahead) : context.notServed(px, pz);
                if (station == null) {
                    return null;
                }
                text = tr("gui.station_announcer.cab.question.stop", station);
                answers = new String[]{tr("gui.station_announcer.cab.question.a_yes_stops"),
                        tr("gui.station_announcer.cab.question.a_no_stops"), tr("gui.station_announcer.cab.question.a_map")};
                correct = yes ? 0 : 1;
                neutralFrom = 2;
                subject = (yes ? "stops at " : "does not stop at ") + station;
                board = true;
            }
            case DEST -> {
                if (context.destination.isEmpty()) {
                    return null;
                }
                boolean yes = RANDOM.nextBoolean() || context.opposite == null;
                String station = yes ? context.destination : context.opposite;
                text = tr("gui.station_announcer.cab.question.dest", station);
                answers = new String[]{tr("gui.station_announcer.cab.question.a_yes"),
                        tr("gui.station_announcer.cab.question.a_no_other_way"), tr("gui.station_announcer.cab.question.a_map")};
                correct = yes ? 0 : 1;
                neutralFrom = 2;
                subject = (yes ? "this train goes to " : "other direction for ") + station;
                board = true;
            }
            case NEXT -> {
                if (context.ahead.isEmpty()) {
                    return null;
                }
                String next = context.ahead.get(0);
                List<String> wrong = new ArrayList<>();
                if (context.ahead.size() > 1) {
                    wrong.add(context.ahead.get(1));
                }
                if (context.previous != null && !context.previous.equals(next)) {
                    wrong.add(context.previous);
                }
                String other = context.notServed(px, pz);
                if (other != null && !wrong.contains(other) && !other.equals(next)) {
                    wrong.add(other);
                }
                if (wrong.isEmpty()) {
                    return null;
                }
                Collections.shuffle(wrong, RANDOM);
                List<String> all = new ArrayList<>(wrong.subList(0, Math.min(2, wrong.size())));
                all.add(next);
                Collections.shuffle(all, RANDOM);
                text = tr("gui.station_announcer.cab.question.next");
                answers = all.toArray(new String[0]);
                correct = all.indexOf(next);
                neutralFrom = answers.length;
                subject = "next stop " + next;
            }
            case ELEVATOR -> {
                if (!context.stepFree) {
                    return null;
                }
                text = tr("gui.station_announcer.cab.question.elevator");
                answers = new String[]{tr("gui.station_announcer.cab.question.a_yes"),
                        tr("gui.station_announcer.cab.question.a_no"), tr("gui.station_announcer.cab.question.a_not_sure")};
                correct = 0;
                neutralFrom = 2;
                subject = "elevator at " + context.here;
            }
            default -> {
                return null;
            }
        }
        PaxPerson person = CabPassengers.pickAsker(px, pz, ASKER_RANGE, RANDOM);
        if (person == null || !CabPassengers.sendToWindow(person, px, pz)) {
            return null;
        }
        return new Question(type, text, answers, correct, neutralFrom, subject, person, board);
    }

    @Nullable
    private static Question hold(Context context, double px, double pz) {
        PaxPerson runner = CabPassengers.spawnHoldRunner(px, pz, RANDOM);
        if (runner == null) {
            return null;
        }
        return new Question(HOLD, tr("gui.station_announcer.cab.question.hold"),
                new String[]{tr("gui.station_announcer.cab.question.a_hold"), tr("gui.station_announcer.cab.question.a_sorry")},
                -1, 2, "runner", runner, false);
    }

    // ---------------------------------------------------------------- answers

    /** From {@link CabQuestionScreen}: the player picked answer {@code index}. */
    static void answer(Question q, int index) {
        if (q != question || q.answered || index < 0 || index >= q.answers.length) {
            return;
        }
        q.answered = true;
        if (q.type.equals(HOLD)) {
            if (index == 0) {
                heldRunner = q.person; // scored when they board (onBoarded)
            } else {
                CabPassengers.giveUp(q.person);
            }
            question = null;
            return;
        }
        boolean right = index == q.correct;
        if (index >= q.neutralFrom) {
            CabPassengers.backToWaiting(q.person); // "check the map": no points either way
        } else {
            CabScore.customer(right ? 2 : -2, (right ? "Answered a passenger: " : "Wrong answer: ") + q.subject);
            if (q.firstMeansBoard && index == 0) {
                CabPassengers.board(q.person);
            } else if (q.type.equals(NEXT)) {
                CabPassengers.board(q.person);
            } else {
                CabPassengers.walkOff(q.person);
            }
        }
        question = null;
    }

    private static void ignored(Question q) {
        CabScore.customer(-1, "Ignored a passenger's question");
        drop(q, true);
    }

    /** Ends a question without an answer; {@code annoyed} = they walk off, else they go back to waiting. */
    private static void drop(Question q, boolean annoyed) {
        if (question == q) {
            question = null;
        }
        if (CabPassengers.alive(q.person) && !q.type.equals(HOLD)
                && (q.person.state == PaxPerson.ASK_WALK || q.person.state == PaxPerson.ASKING)) {
            if (annoyed) {
                CabPassengers.walkOff(q.person);
            } else {
                CabPassengers.backToWaiting(q.person);
            }
        }
    }

    // --------------------------------------------------------- crowd callbacks

    /** The asker reached the window: the question appears. */
    static void onArrivedAtWindow(PaxPerson person) {
        Question q = question;
        if (q != null && q.person == person && !q.shown) {
            q.shown = true;
            q.shownAt = System.currentTimeMillis();
        }
    }

    /** Someone stepped into the train (CabPassengers, INTO_TRAIN done). */
    static void onBoarded(PaxPerson person) {
        if (person == heldRunner) {
            heldRunner = null;
            CabScore.customer(2, "Held the doors for a runner");
        }
        Question q = question;
        if (q != null && q.person == person && q.type.equals(HOLD)) {
            question = null; // made it before anyone answered
        }
    }

    /** The train left the stop: an open question counts as ignored. */
    static void onSessionEnd() {
        Question q = question;
        if (q != null) {
            if (q.shown && !q.answered && !q.type.equals(HOLD)) {
                ignored(q);
            } else {
                drop(q, false);
            }
        }
        question = null;
        heldRunner = null;
    }

    static void forget() {
        question = null;
        heldRunner = null;
        currentStop = 0;
    }

    /** Dev hook {@code #cab-question [type]}: ask at once (at the current stop, else the next one). */
    static void devAsk(String type) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (question != null) {
            drop(question, false);
        }
        if (CabPassengers.sessionPlatformId() != 0 && client.player != null) {
            askedThisStop = false;
            ask(client, type);
            if (question == null) {
                forced = type; // no passenger / data right now: try at the next stop
            }
        } else {
            forced = type;
        }
    }

    // ------------------------------------------------------------------ data

    /** What the questions are built from: the train's route around the current stop. */
    private static final class Context {
        final List<String> ahead = new ArrayList<>();
        final Set<String> served = new HashSet<>();
        String here = "";
        @Nullable
        String previous;
        String destination = "";
        @Nullable
        String opposite;
        boolean stepFree;

        @Nullable
        static Context build(MinecraftClient client) {
            VehicleExtension vehicle = DrivingHud.findDrivenVehicle();
            long platformId = CabPassengers.sessionPlatformId();
            if (vehicle == null || platformId == 0) {
                return null;
            }
            SimplifiedRoute route = MinecraftClientData.getInstance().simplifiedRouteIdMap.get(vehicle.vehicleExtraData.getThisRouteId());
            if (route == null) {
                return null;
            }
            List<SimplifiedRoutePlatform> stops = route.getPlatforms();
            int index = route.getPlatformIndex(platformId);
            if (index < 0 || stops.isEmpty()) {
                return null;
            }
            Context context = new Context();
            for (SimplifiedRoutePlatform stop : stops) {
                context.served.add(DrivingHud.firstLang(stop.getStationName()));
            }
            context.here = DrivingHud.firstLang(stops.get(index).getStationName());
            for (int i = index + 1; i < stops.size(); i++) {
                String name = DrivingHud.firstLang(stops.get(i).getStationName());
                if (!name.isEmpty() && !name.equals(context.here) && !context.ahead.contains(name)) {
                    context.ahead.add(name);
                }
            }
            for (int i = index - 1; i >= 0; i--) {
                String name = DrivingHud.firstLang(stops.get(i).getStationName());
                if (!name.isEmpty() && !name.equals(context.here)) {
                    context.previous = name;
                    break;
                }
            }
            CabSnapshot snap = CabHud.current();
            context.destination = snap != null && !snap.destination.isEmpty() ? snap.destination
                    : context.ahead.isEmpty() ? "" : context.ahead.get(context.ahead.size() - 1);
            String first = DrivingHud.firstLang(stops.get(0).getStationName());
            if (route.getCircularState().name().equals("NONE") && !first.isEmpty()
                    && !first.equals(context.destination) && !first.equals(context.here)) {
                context.opposite = first;
            }
            context.stepFree = ClientAccessibility.isAccessibleStation(stops.get(index).getStationId());
            return context;
        }

        /** A nearby station this route does not serve (one of the six nearest), or null. */
        @Nullable
        String notServed(double px, double pz) {
            List<Station> candidates = new ArrayList<>();
            for (Station station : MinecraftClientData.getInstance().stations) {
                String name = DrivingHud.firstLang(station.getName());
                if (!name.isEmpty() && !served.contains(name)) {
                    candidates.add(station);
                }
            }
            if (candidates.isEmpty()) {
                return null;
            }
            candidates.sort((a, b) -> Double.compare(distance(a, px, pz), distance(b, px, pz)));
            Station station = candidates.get(RANDOM.nextInt(Math.min(6, candidates.size())));
            return DrivingHud.firstLang(station.getName());
        }

        private static double distance(Station station, double px, double pz) {
            Position center = station.getCenter();
            if (center == null) {
                return Double.MAX_VALUE;
            }
            double dx = center.getX() - px;
            double dz = center.getZ() - pz;
            return dx * dx + dz * dz;
        }
    }

    private static String pick(List<String> list) {
        return list.get(RANDOM.nextInt(list.size()));
    }

    static String tr(String key, Object... args) {
        return Text.translatable(key, args).getString();
    }

    // ---------------------------------------------------------------- drawing

    /** Top-centre card under the cab HUD's event line: who asks, the question, "[U] Answer · 14s". */
    private static void renderCard(DrawContext ctx, float tickDelta) {
        Question q = current();
        MinecraftClient client = MinecraftClient.getInstance();
        if (q == null || client.options.hudHidden
                || (client.currentScreen != null && !(client.currentScreen instanceof ChatScreen))) {
            return;
        }
        TextRenderer font = client.textRenderer;
        int scale = MathHelper.clamp(AddonClientConfig.get().cabScale, 1, 4);
        ctx.getMatrices().push();
        ctx.getMatrices().scale(scale, scale, 1);
        int screenW = ctx.getScaledWindowWidth() / scale;
        int minX = HUD_MARGIN + HUD_DEST_W + 4;
        int maxW = Math.max(80, Math.min(220, screenW - HUD_MARGIN - minX));
        List<OrderedText> lines = font.wrapLines(Text.literal(q.text), maxW - 12);
        if (lines.size() > 3) {
            lines = lines.subList(0, 3);
        }
        String title = tr("gui.station_announcer.cab.question.title");
        String hint = q.type.equals(HOLD)
                ? tr("gui.station_announcer.cab.question.hint_now", answerKeyName().getString())
                : tr("gui.station_announcer.cab.question.hint", answerKeyName().getString(), q.secondsLeft(System.currentTimeMillis()));
        int textW = Math.max(font.getWidth(title), font.getWidth(hint));
        for (OrderedText line : lines) {
            textW = Math.max(textW, font.getWidth(line));
        }
        int w = Math.min(maxW, textW + 12);
        int h = 6 + 10 * (lines.size() + 2);
        int x = Math.max(minX, screenW / 2 - w / 2);
        int y = CARD_Y;
        ctx.fill(x, y, x + w, y + h, PANEL);
        ctx.fill(x, y, x + 2, y + h, AMBER);
        ctx.drawText(font, title, x + 7, y + 4, AMBER, true);
        int ly = y + 14;
        for (OrderedText line : lines) {
            ctx.drawText(font, line, x + 7, ly, 0xFFFFFFFF, true);
            ly += 10;
        }
        ctx.drawText(font, hint, x + 7, ly, 0xFFB0B8C0, true);
        ctx.getMatrices().pop();
    }

    /** The asker's speech bubble: a billboard label over their head, drawn like a name tag. */
    private static void renderBubble(WorldRenderContext context) {
        Question q = question;
        if (q == null || q.answered || !CabPassengers.alive(q.person)) {
            return;
        }
        String text;
        if (q.type.equals(HOLD)) {
            text = tr("gui.station_announcer.cab.question.bubble_hold");
        } else if (q.person.state == PaxPerson.ASK_WALK) {
            text = tr("gui.station_announcer.cab.question.bubble_walk");
        } else if (q.person.state == PaxPerson.ASKING) {
            text = "?";
        } else {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        MatrixStack matrices = context.matrixStack();
        VertexConsumerProvider.Immediate consumers = OverlayBuffers.get();
        if (matrices == null) {
            return;
        }
        Vec3d camera = context.camera().getPos();
        Vec3d pos = q.person.entity.getLerpedPos(context.tickDelta());
        matrices.push();
        matrices.translate(pos.x - camera.x, pos.y + q.person.entity.getHeight() + 0.45 - camera.y, pos.z - camera.z);
        matrices.multiply(context.camera().getRotation());
        matrices.scale(-0.025f, -0.025f, 0.025f);
        TextRenderer font = client.textRenderer;
        float x = -font.getWidth(text) / 2f;
        font.draw(text, x, 0, 0xFFFFE08A, false, matrices.peek().getPositionMatrix(), consumers,
                TextRenderer.TextLayerType.NORMAL, 0x99000000, 0xF000F0);
        matrices.pop();
        consumers.draw();
    }
}
