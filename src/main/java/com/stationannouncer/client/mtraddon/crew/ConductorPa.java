package com.stationannouncer.client.mtraddon.crew;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.stationannouncer.StationAnnouncer;
import com.stationannouncer.client.StationAnnouncerKeys;
import com.stationannouncer.client.mtraddon.cab.CabHud;
import com.stationannouncer.client.mtraddon.cab.CabSnapshot;
import com.stationannouncer.mtraddon.crew.CrewPa;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.network.PacketByteBuf;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CONDUCTOR PA MIC, client side (CONDUCTOR_PLAN.md §3.5): the PA key (default Y) opens
 * {@link ConductorPaScreen} for any crew member riding their train; the picked phrase has its
 * tokens filled here from the cab HUD's snapshot and goes to the server ({@link CrewPa}),
 * which speaks it to the riders and the platform.
 *
 * <p>Tokens: {@code {line}} route bullet text, {@code {dest}} destination, {@code {station}} the
 * station the train stands at, {@code {next}} the next stop (the stop after this one while
 * standing at a platform). A SENTENCE containing a token with no value is dropped, so
 * "This is a {line} train to {dest}. The next stop is {next}." still says the next stop when the
 * destination is unknown.</p>
 *
 * <p>Phrases: built-ins + the player's own in {@code config/station_announcer/conductor_phrases.json}
 * ({@code {"phrases": ["…", …]}}), added and deleted in the screen. Client thread only.</p>
 */
@Environment(EnvType.CLIENT)
public final class ConductorPa {
    static final List<String> BUILT_IN = List.of(
            "Stand clear of the closing doors, please.",
            "This is a {line} train to {dest}. The next stop is {next}.",
            "This is {station}.",
            "We are being held momentarily by the train dispatcher. We apologize for the delay.",
            "Please move all the way into the car.",
            "Watch the gap.",
            "Please do not hold the doors.",
            "This train is going out of service. Everyone please leave the train.");
    static final int MAX_USER = 40;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Pattern TOKEN = Pattern.compile("\\{(line|dest|station|next)}");
    private static final Pattern SENTENCE = Pattern.compile("[^.!?]+[.!?]*\\s*");

    private static KeyBinding paKey;
    private static List<String> userPhrases;

    private ConductorPa() {
    }

    public static void register() {
        paKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.station_announcer.conductor_pa", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_Y,
                StationAnnouncerKeys.CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(ConductorPa::tick);
    }

    private static void tick(MinecraftClient client) {
        boolean pressed = false;
        while (paKey.wasPressed()) {
            pressed = true;
        }
        if (!pressed || client.player == null || client.currentScreen != null) {
            return;
        }
        if (!CrewView.active()) {
            client.player.sendMessage(Text.translatable("msg.station_announcer.conductor_pa.not_crew"), true);
            return;
        }
        client.setScreen(new ConductorPaScreen());
    }

    /** Dev rig: "#cab-pa open" opens the phrase screen, "#cab-pa N" says built-in phrase N (0-based). */
    public static void dev(String arg) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (arg.equals("open")) {
            client.setScreen(new ConductorPaScreen());
            return;
        }
        int index = Integer.parseInt(arg);
        boolean sent = index >= 0 && index < BUILT_IN.size() && send(BUILT_IN.get(index));
        org.slf4j.LoggerFactory.getLogger("Station Announcer").info("[cab-pa] phrase {} sent={} text='{}'", index, sent,
                index >= 0 && index < BUILT_IN.size() ? fill(BUILT_IN.get(index)) : "");
    }

    public static Text keyName() {
        return paKey == null ? Text.literal("?") : paKey.getBoundKeyLocalizedText();
    }

    /** Sends a phrase (tokens filled); false when nothing is left to say. */
    static boolean send(String phrase) {
        String text = fill(phrase);
        if (text.isEmpty() || !ClientPlayNetworking.canSend(CrewPa.PA_C2S)) {
            return false;
        }
        if (text.length() > CrewPa.MAX_TEXT) {
            text = text.substring(0, CrewPa.MAX_TEXT);
        }
        PacketByteBuf buf = PacketByteBufs.create();
        buf.writeString(text, CrewPa.MAX_TEXT);
        ClientPlayNetworking.send(CrewPa.PA_C2S, buf);
        return true;
    }

    /** The phrase as it will be spoken right now ("" = nothing left). */
    static String fill(String phrase) {
        CabSnapshot snap = CabHud.current();
        String line = "";
        String dest = "";
        String station = "";
        String next = "";
        if (snap != null) {
            line = clean(snap.routeLabel);
            dest = clean(snap.destination);
            if (snap.atPlatform) {
                station = clean(snap.nextName);
                next = clean(snap.afterName);
            } else {
                next = clean(snap.nextName);
            }
        }
        StringBuilder out = new StringBuilder();
        Matcher sentences = SENTENCE.matcher(phrase);
        while (sentences.find()) {
            String sentence = sentences.group();
            Matcher tokens = TOKEN.matcher(sentence);
            StringBuilder filled = new StringBuilder();
            boolean missing = false;
            while (tokens.find()) {
                String value = switch (tokens.group(1)) {
                    case "line" -> line;
                    case "dest" -> dest;
                    case "station" -> station;
                    default -> next;
                };
                if (value.isEmpty()) {
                    missing = true;
                    break;
                }
                tokens.appendReplacement(filled, Matcher.quoteReplacement(value));
            }
            if (!missing) {
                tokens.appendTail(filled);
                out.append(filled);
            }
        }
        return out.toString().trim();
    }

    /** First language of an MTR name ("Eng|Other"), "?" and blanks = unknown. */
    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        int bar = value.indexOf('|');
        String first = (bar >= 0 ? value.substring(0, bar) : value).trim();
        return first.equals("?") || first.equals("--") ? "" : first;
    }

    // ---------------------------------------------------------------- user phrases

    static List<String> userPhrases() {
        if (userPhrases == null) {
            userPhrases = load();
        }
        return userPhrases;
    }

    static void addUser(String phrase) {
        String trimmed = phrase.trim();
        if (trimmed.isEmpty() || userPhrases().size() >= MAX_USER || userPhrases().contains(trimmed)) {
            return;
        }
        userPhrases().add(trimmed.length() > CrewPa.MAX_TEXT ? trimmed.substring(0, CrewPa.MAX_TEXT) : trimmed);
        save();
    }

    static void removeUser(int index) {
        if (index >= 0 && index < userPhrases().size()) {
            userPhrases().remove(index);
            save();
        }
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("station_announcer").resolve("conductor_phrases.json");
    }

    private static List<String> load() {
        List<String> list = new ArrayList<>();
        Path path = file();
        if (!Files.exists(path)) {
            return list;
        }
        try {
            JsonElement root = JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8));
            JsonArray array = root.isJsonObject() && root.getAsJsonObject().has("phrases")
                    ? root.getAsJsonObject().getAsJsonArray("phrases")
                    : root.isJsonArray() ? root.getAsJsonArray() : new JsonArray();
            for (JsonElement element : array) {
                if (element.isJsonPrimitive() && list.size() < MAX_USER) {
                    String phrase = element.getAsString().trim();
                    if (!phrase.isEmpty()) {
                        list.add(phrase.length() > CrewPa.MAX_TEXT ? phrase.substring(0, CrewPa.MAX_TEXT) : phrase);
                    }
                }
            }
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not read {}: {}", path, e.toString());
        }
        return list;
    }

    private static void save() {
        Path path = file();
        try {
            Files.createDirectories(path.getParent());
            JsonObject root = new JsonObject();
            JsonArray array = new JsonArray();
            userPhrases().forEach(array::add);
            root.add("phrases", array);
            Files.writeString(path, GSON.toJson(root), StandardCharsets.UTF_8);
        } catch (Exception e) {
            StationAnnouncer.LOGGER.warn("Could not write {}: {}", path, e.toString());
        }
    }
}
