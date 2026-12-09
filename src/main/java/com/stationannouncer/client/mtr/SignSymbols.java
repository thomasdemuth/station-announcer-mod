package com.stationannouncer.client.mtr;

import com.stationannouncer.client.mtraddon.PosterLayout;
import com.stationannouncer.client.mtraddon.PosterLayout.Surface;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.util.math.MathHelper;

/**
 * The pictograms a sign's SYMBOL tile can show beside its arrows: the
 * accessibility glyph, ramp, elevator, escalator, stairs, do-not-enter,
 * information, bus and train, and (2026-12) the wider station vocabulary:
 * airplane, ferry, restrooms, police, help point, taxi, parking, bicycle,
 * telephone, tickets, exit, no smoking, baggage, escalator up / down, tram and
 * railroad.
 *
 * <p>A symbol tile is the old ARROW tile: {@code num} 0..7 is still an arrow
 * direction, and {@link #FIRST}{@code + index} is one of these — so signs
 * saved before symbols existed keep their arrows, and nothing about storage
 * or packets changed. Every glyph is authored in a 100-unit box with the
 * Surface primitives (rects, convex polygons, discs), so the editor preview
 * and the block in the world draw the same thing. Pictograms take the panel's
 * ink; the wheelchair, ramp, help point and parking keep their blue tile, the
 * exit its green one, and do-not-enter / no-smoking their red, as on the real signs.</p>
 *
 * <p>The index is what a sign stores ({@link #FIRST}{@code + index}): APPEND new
 * symbols, never reorder. {@code tools/sign_symbols_test} rasterises every one
 * to {@code tools/previews/sign_symbols.png}.</p>
 */
@Environment(EnvType.CLIENT)
public final class SignSymbols {
    private SignSymbols() {
    }

    /** {@code num} of the first symbol; everything below is an arrow direction. */
    public static final int FIRST = 16;

    public static final int WHEELCHAIR = 0;
    public static final int RAMP = 1;
    public static final int ELEVATOR = 2;
    public static final int ESCALATOR = 3;
    public static final int STAIRS = 4;
    public static final int NO_ENTRY = 5;
    public static final int INFO = 6;
    public static final int BUS = 7;
    public static final int TRAIN = 8;
    public static final int AIRPLANE = 9;
    public static final int FERRY = 10;
    public static final int RESTROOMS = 11;
    public static final int MEN = 12;
    public static final int WOMEN = 13;
    public static final int POLICE = 14;
    public static final int HELP = 15;
    public static final int TAXI = 16;
    public static final int PARKING = 17;
    public static final int BICYCLE = 18;
    public static final int TELEPHONE = 19;
    public static final int TICKETS = 20;
    public static final int EXIT = 21;
    public static final int NO_SMOKING = 22;
    public static final int BAGGAGE = 23;
    public static final int ESCALATOR_UP = 24;
    public static final int ESCALATOR_DOWN = 25;
    public static final int TRAM = 26;
    public static final int RAILROAD = 27;

    public static final String[] NAMES = {"Wheelchair", "Ramp", "Elevator", "Escalator", "Stairs",
            "Do not enter", "Information", "Bus", "Train",
            "Airplane", "Ferry", "Restrooms", "Men", "Women", "Police", "Help point", "Taxi", "Parking",
            "Bicycle", "Telephone", "Tickets", "Exit", "No smoking", "Baggage", "Escalator up",
            "Escalator down", "Tram", "Railroad"};

    /** Inline token keys, {@code {s:KEY}} in a text tile — same order as {@link #NAMES}. */
    public static final String[] KEYS = {"wheelchair", "ramp", "elevator", "escalator", "stairs",
            "noentry", "info", "bus", "train",
            "airplane", "ferry", "restrooms", "men", "women", "police", "help", "taxi", "parking",
            "bicycle", "phone", "tickets", "exit", "nosmoking", "baggage", "escalatorup",
            "escalatordown", "tram", "railroad"};

    /** The {@code num} of the symbol with this token key, or -1. */
    public static int byKey(String key) {
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equalsIgnoreCase(key)) {
                return FIRST + i;
            }
        }
        return -1;
    }

    private static final int BLUE = 0xFF157AC0;
    private static final int RED = 0xFFEE352E;
    private static final int WHITE = 0xFFF7F7F7;
    private static final int GREEN = 0xFF00933C;

    public static boolean isSymbol(int num) {
        return num >= FIRST && num < FIRST + NAMES.length;
    }

    public static String name(int num) {
        return isSymbol(num) ? NAMES[num - FIRST] : "";
    }

    /**
     * Draws symbol {@code num} in the square whose top-left is x/y.
     * {@code ink} is the panel's text colour and {@code background} the panel itself
     * (what a cut-out — a bus windscreen, the "i" — shows through to).
     */
    public static void draw(Surface s, int num, float x, float y, float size, int ink, int background, int layer) {
        float u = size / 100.0f;
        switch (num - FIRST) {
            case WHEELCHAIR -> PosterLayout.wheelchair(s, x, y, size, layer, false, background);
            case RAMP -> {
                PosterLayout.roundedSquare(s, x, y, size, 10 * u, BLUE, layer);
                PosterLayout.wheelchairFigure(s, x + 8 * u, y + 22 * u, 70 * u, WHITE, layer + 2);
                s.poly(new float[]{x + 8 * u, x + 92 * u, x + 92 * u}, new float[]{y + 92 * u, y + 92 * u, y + 72 * u},
                        WHITE, layer + 2);
            }
            case ELEVATOR -> {
                frame(s, x + 10 * u, y + 10 * u, 80 * u, 7 * u, ink, layer);
                s.poly(new float[]{x + 50 * u, x + 69 * u, x + 31 * u}, new float[]{y + 23 * u, y + 45 * u, y + 45 * u}, ink, layer);
                s.poly(new float[]{x + 31 * u, x + 69 * u, x + 50 * u}, new float[]{y + 55 * u, y + 55 * u, y + 77 * u}, ink, layer);
            }
            case ESCALATOR -> escalator(s, x, y, u, ink, layer);
            case ESCALATOR_UP -> {
                escalator(s, x, y, u, ink, layer);
                arrow(s, x + 64 * u, y + 90 * u, x + 92 * u, y + 62 * u, u, ink, layer);
            }
            case ESCALATOR_DOWN -> {
                escalator(s, x, y, u, ink, layer);
                arrow(s, x + 92 * u, y + 62 * u, x + 64 * u, y + 90 * u, u, ink, layer);
            }
            case STAIRS -> {
                for (int i = 0; i < 4; i++) {
                    s.rect(x + (10 + 20 * i) * u, y + (74 - 15 * i) * u, x + 90 * u, y + (89 - 15 * i) * u, ink, layer);
                }
            }
            case NO_ENTRY -> {
                s.disc(x + 50 * u, y + 50 * u, 48 * u, RED, layer);
                s.rect(x + 17 * u, y + 41 * u, x + 83 * u, y + 59 * u, WHITE, layer + 1);
            }
            case INFO -> {
                s.disc(x + 50 * u, y + 50 * u, 46 * u, ink, layer);
                s.disc(x + 50 * u, y + 27 * u, 8 * u, background, layer + 1);
                s.rect(x + 43 * u, y + 41 * u, x + 57 * u, y + 78 * u, background, layer + 1);
            }
            case BUS -> {
                s.rect(x + 14 * u, y + 12 * u, x + 86 * u, y + 80 * u, ink, layer);
                s.rect(x + 22 * u, y + 20 * u, x + 78 * u, y + 48 * u, background, layer + 1);
                s.disc(x + 28 * u, y + 65 * u, 6 * u, background, layer + 1);
                s.disc(x + 72 * u, y + 65 * u, 6 * u, background, layer + 1);
                s.rect(x + 20 * u, y + 80 * u, x + 34 * u, y + 91 * u, ink, layer);
                s.rect(x + 66 * u, y + 80 * u, x + 80 * u, y + 91 * u, ink, layer);
            }
            case TRAIN -> {
                s.rect(x + 18 * u, y + 8 * u, x + 82 * u, y + 76 * u, ink, layer);
                s.rect(x + 26 * u, y + 17 * u, x + 47 * u, y + 44 * u, background, layer + 1);
                s.rect(x + 53 * u, y + 17 * u, x + 74 * u, y + 44 * u, background, layer + 1);
                s.disc(x + 31 * u, y + 61 * u, 5.5f * u, background, layer + 1);
                s.disc(x + 69 * u, y + 61 * u, 5.5f * u, background, layer + 1);
                line(s, x + 32 * u, y + 78 * u, x + 18 * u, y + 95 * u, 7 * u, ink, layer);
                line(s, x + 68 * u, y + 78 * u, x + 82 * u, y + 95 * u, 7 * u, ink, layer);
            }
            case AIRPLANE -> {
                // Seen from above, nose up: fuselage, swept wings, tailplane.
                s.rect(x + 44 * u, y + 14 * u, x + 56 * u, y + 88 * u, ink, layer);
                s.disc(x + 50 * u, y + 14 * u, 6 * u, ink, layer);
                for (int side = -1; side <= 1; side += 2) {
                    float c = x + 50 * u;
                    float k = side * u;
                    s.poly(new float[]{c + 5 * k, c + 5 * k, c + 45 * k, c + 45 * k},
                            new float[]{y + 34 * u, y + 56 * u, y + 70 * u, y + 60 * u}, ink, layer);
                    s.poly(new float[]{c + 5 * k, c + 5 * k, c + 22 * k, c + 22 * k},
                            new float[]{y + 74 * u, y + 88 * u, y + 94 * u, y + 86 * u}, ink, layer);
                }
            }
            case FERRY -> {
                s.poly(new float[]{x + 6 * u, x + 94 * u, x + 80 * u, x + 20 * u},
                        new float[]{y + 56 * u, y + 56 * u, y + 76 * u, y + 76 * u}, ink, layer);
                s.rect(x + 22 * u, y + 38 * u, x + 78 * u, y + 56 * u, ink, layer);
                s.rect(x + 54 * u, y + 16 * u, x + 66 * u, y + 38 * u, ink, layer);
                for (int i = 0; i < 3; i++) {
                    s.rect(x + (29 + 16 * i) * u, y + 43 * u, x + (39 + 16 * i) * u, y + 51 * u, background, layer + 1);
                }
                for (int i = 0; i < 3; i++) {
                    float wx = x + (8 + 28 * i) * u;
                    line(s, wx, y + 90 * u, wx + 14 * u, y + 83 * u, 5 * u, ink, layer);
                    line(s, wx + 14 * u, y + 83 * u, wx + 28 * u, y + 90 * u, 5 * u, ink, layer);
                }
            }
            case RESTROOMS -> {
                man(s, x + 26 * u, y, u, 1.0f, ink, layer);
                woman(s, x + 75 * u, y, u, 1.0f, ink, layer);
                s.rect(x + 48.5f * u, y + 6 * u, x + 52.5f * u, y + 94 * u, ink, layer);
            }
            case MEN -> man(s, x + 50 * u, y, u, 1.25f, ink, layer);
            case WOMEN -> woman(s, x + 50 * u, y, u, 1.25f, ink, layer);
            case POLICE -> {
                // A badge: shield with a star cut out of it.
                s.poly(new float[]{x + 16 * u, x + 84 * u, x + 84 * u, x + 50 * u, x + 16 * u},
                        new float[]{y + 10 * u, y + 10 * u, y + 56 * u, y + 94 * u, y + 56 * u}, ink, layer);
                star(s, x + 50 * u, y + 42 * u, 24 * u, background, layer + 1);
            }
            case HELP -> {
                PosterLayout.roundedSquare(s, x, y, size, 10 * u, BLUE, layer);
                arc(s, x + 50 * u, y + 36 * u, 11 * u, 23 * u, 180, 450, 18, WHITE, layer + 1);
                s.rect(x + 44 * u, y + 52 * u, x + 56 * u, y + 66 * u, WHITE, layer + 1);
                s.disc(x + 50 * u, y + 80 * u, 7.5f * u, WHITE, layer + 1);
            }
            case TAXI -> {
                s.rect(x + 38 * u, y + 12 * u, x + 62 * u, y + 24 * u, ink, layer);
                s.poly(new float[]{x + 28 * u, x + 72 * u, x + 84 * u, x + 16 * u},
                        new float[]{y + 24 * u, y + 24 * u, y + 48 * u, y + 48 * u}, ink, layer);
                s.poly(new float[]{x + 32 * u, x + 68 * u, x + 75 * u, x + 25 * u},
                        new float[]{y + 30 * u, y + 30 * u, y + 46 * u, y + 46 * u}, background, layer + 1);
                s.rect(x + 8 * u, y + 48 * u, x + 92 * u, y + 76 * u, ink, layer);
                s.disc(x + 23 * u, y + 62 * u, 6 * u, background, layer + 1);
                s.disc(x + 77 * u, y + 62 * u, 6 * u, background, layer + 1);
                s.rect(x + 14 * u, y + 76 * u, x + 30 * u, y + 90 * u, ink, layer);
                s.rect(x + 70 * u, y + 76 * u, x + 86 * u, y + 90 * u, ink, layer);
            }
            case PARKING -> {
                PosterLayout.roundedSquare(s, x, y, size, 10 * u, BLUE, layer);
                s.rect(x + 24 * u, y + 14 * u, x + 40 * u, y + 86 * u, WHITE, layer + 1);
                s.rect(x + 40 * u, y + 14 * u, x + 50 * u, y + 28 * u, WHITE, layer + 1);
                s.rect(x + 40 * u, y + 52 * u, x + 50 * u, y + 66 * u, WHITE, layer + 1);
                arc(s, x + 50 * u, y + 40 * u, 12 * u, 26 * u, 270, 450, 14, WHITE, layer + 1);
            }
            case BICYCLE -> {
                arc(s, x + 22 * u, y + 64 * u, 13 * u, 19 * u, 0, 360, 20, ink, layer);
                arc(s, x + 78 * u, y + 64 * u, 13 * u, 19 * u, 0, 360, 20, ink, layer);
                float t = 5.5f * u;
                line(s, x + 22 * u, y + 64 * u, x + 40 * u, y + 36 * u, t, ink, layer);   // seat stay
                line(s, x + 22 * u, y + 64 * u, x + 48 * u, y + 64 * u, t, ink, layer);   // chain stay
                line(s, x + 48 * u, y + 64 * u, x + 38 * u, y + 30 * u, t, ink, layer);   // seat tube
                line(s, x + 40 * u, y + 37 * u, x + 68 * u, y + 37 * u, t, ink, layer);   // top tube
                line(s, x + 48 * u, y + 64 * u, x + 68 * u, y + 37 * u, t, ink, layer);   // down tube
                line(s, x + 66 * u, y + 28 * u, x + 78 * u, y + 64 * u, t, ink, layer);   // fork
                s.rect(x + 30 * u, y + 25 * u, x + 46 * u, y + 31 * u, ink, layer);       // saddle
                s.rect(x + 58 * u, y + 22 * u, x + 74 * u, y + 28 * u, ink, layer);       // bars
            }
            case TELEPHONE -> {
                // A desk telephone: handset across the top, the body with its dial under it.
                s.rect(x + 10 * u, y + 16 * u, x + 90 * u, y + 32 * u, ink, layer);
                s.rect(x + 10 * u, y + 32 * u, x + 30 * u, y + 44 * u, ink, layer);
                s.rect(x + 70 * u, y + 32 * u, x + 90 * u, y + 44 * u, ink, layer);
                s.poly(new float[]{x + 34 * u, x + 66 * u, x + 88 * u, x + 12 * u},
                        new float[]{y + 38 * u, y + 38 * u, y + 86 * u, y + 86 * u}, ink, layer);
                s.disc(x + 50 * u, y + 64 * u, 11 * u, background, layer + 1);
            }
            case TICKETS -> {
                // A fare card: clipped corner, magnetic stripe, a line of print.
                s.rect(x + 8 * u, y + 24 * u, x + 92 * u, y + 76 * u, ink, layer);
                s.poly(new float[]{x + 76 * u, x + 93 * u, x + 93 * u},
                        new float[]{y + 23 * u, y + 23 * u, y + 40 * u}, background, layer + 1);
                s.rect(x + 8 * u, y + 56 * u, x + 92 * u, y + 66 * u, background, layer + 1);
                s.rect(x + 16 * u, y + 34 * u, x + 54 * u, y + 42 * u, background, layer + 1);
            }
            case EXIT -> {
                // The running figure on the emergency-exit green.
                PosterLayout.roundedSquare(s, x, y, size, 10 * u, GREEN, layer);
                int l = layer + 1;
                s.disc(x + 60 * u, y + 20 * u, 9 * u, WHITE, l);
                line(s, x + 56 * u, y + 32 * u, x + 44 * u, y + 58 * u, 14 * u, WHITE, l);   // torso
                line(s, x + 57 * u, y + 36 * u, x + 78 * u, y + 46 * u, 7 * u, WHITE, l);    // leading arm
                line(s, x + 52 * u, y + 35 * u, x + 32 * u, y + 34 * u, 7 * u, WHITE, l);    // trailing arm
                line(s, x + 33 * u, y + 34 * u, x + 26 * u, y + 46 * u, 7 * u, WHITE, l);
                line(s, x + 45 * u, y + 56 * u, x + 64 * u, y + 68 * u, 9 * u, WHITE, l);    // leading leg
                line(s, x + 63 * u, y + 66 * u, x + 62 * u, y + 88 * u, 9 * u, WHITE, l);
                line(s, x + 44 * u, y + 56 * u, x + 32 * u, y + 74 * u, 9 * u, WHITE, l);    // trailing leg
                line(s, x + 34 * u, y + 73 * u, x + 14 * u, y + 78 * u, 9 * u, WHITE, l);
            }
            case NO_SMOKING -> {
                s.rect(x + 20 * u, y + 52 * u, x + 64 * u, y + 64 * u, ink, layer);
                s.rect(x + 68 * u, y + 52 * u, x + 80 * u, y + 64 * u, ink, layer);
                line(s, x + 74 * u, y + 46 * u, x + 69 * u, y + 37 * u, 5 * u, ink, layer);
                line(s, x + 69 * u, y + 38 * u, x + 75 * u, y + 28 * u, 5 * u, ink, layer);
                arc(s, x + 50 * u, y + 50 * u, 38 * u, 48 * u, 0, 360, 32, RED, layer + 1);
                line(s, x + 19 * u, y + 19 * u, x + 81 * u, y + 81 * u, 10 * u, RED, layer + 1);
            }
            case BAGGAGE -> {
                s.rect(x + 12 * u, y + 34 * u, x + 88 * u, y + 86 * u, ink, layer);
                s.rect(x + 34 * u, y + 14 * u, x + 66 * u, y + 22 * u, ink, layer);
                s.rect(x + 34 * u, y + 22 * u, x + 42 * u, y + 34 * u, ink, layer);
                s.rect(x + 58 * u, y + 22 * u, x + 66 * u, y + 34 * u, ink, layer);
                s.rect(x + 26 * u, y + 34 * u, x + 32 * u, y + 86 * u, background, layer + 1);
                s.rect(x + 68 * u, y + 34 * u, x + 74 * u, y + 86 * u, background, layer + 1);
            }
            case TRAM -> {
                // Street running: one wide windscreen, the pantograph up to its wire, rail under the wheels.
                s.rect(x + 14 * u, y + 4 * u, x + 86 * u, y + 9 * u, ink, layer);
                line(s, x + 38 * u, y + 26 * u, x + 50 * u, y + 8 * u, 5 * u, ink, layer);
                line(s, x + 62 * u, y + 26 * u, x + 50 * u, y + 8 * u, 5 * u, ink, layer);
                s.rect(x + 20 * u, y + 24 * u, x + 80 * u, y + 78 * u, ink, layer);
                s.rect(x + 28 * u, y + 32 * u, x + 72 * u, y + 54 * u, background, layer + 1);
                s.disc(x + 32 * u, y + 66 * u, 5.5f * u, background, layer + 1);
                s.disc(x + 68 * u, y + 66 * u, 5.5f * u, background, layer + 1);
                s.rect(x + 26 * u, y + 78 * u, x + 40 * u, y + 86 * u, ink, layer);
                s.rect(x + 60 * u, y + 78 * u, x + 74 * u, y + 86 * u, ink, layer);
                s.rect(x + 8 * u, y + 90 * u, x + 92 * u, y + 95 * u, ink, layer);
            }
            case RAILROAD -> {
                // Commuter rail, side on: a sloped-nose car on its track.
                s.poly(new float[]{x + 20 * u, x + 96 * u, x + 96 * u, x + 4 * u, x + 4 * u},
                        new float[]{y + 26 * u, y + 26 * u, y + 70 * u, y + 70 * u, y + 50 * u}, ink, layer);
                s.poly(new float[]{x + 10 * u, x + 21 * u, x + 26 * u, x + 26 * u},
                        new float[]{y + 50 * u, y + 34 * u, y + 34 * u, y + 50 * u}, background, layer + 1);
                for (int i = 0; i < 3; i++) {
                    s.rect(x + (34 + 21 * i) * u, y + 34 * u, x + (48 + 21 * i) * u, y + 50 * u, background, layer + 1);
                }
                s.disc(x + 22 * u, y + 77 * u, 7.5f * u, ink, layer);
                s.disc(x + 50 * u, y + 77 * u, 7.5f * u, ink, layer);
                s.disc(x + 78 * u, y + 77 * u, 7.5f * u, ink, layer);
                s.rect(x + 2 * u, y + 88 * u, x + 98 * u, y + 93 * u, ink, layer);
            }
            default -> {
            }
        }
    }

    /** The handrail band: low landing, the incline, high landing — and a rider on it. */
    private static void escalator(Surface s, float x, float y, float u, int ink, int layer) {
        s.rect(x + 6 * u, y + 74 * u, x + 32 * u, y + 86 * u, ink, layer);
        line(s, x + 28 * u, y + 80 * u, x + 72 * u, y + 36 * u, 12 * u, ink, layer);
        s.rect(x + 68 * u, y + 30 * u, x + 94 * u, y + 42 * u, ink, layer);
        s.disc(x + 42 * u, y + 20 * u, 8 * u, ink, layer);
        s.rect(x + 36 * u, y + 31 * u, x + 48 * u, y + 56 * u, ink, layer);
    }

    /** A small arrow from x1/y1 to its tip at x2/y2 (the escalator's direction mark). */
    private static void arrow(Surface s, float x1, float y1, float x2, float y2, float u, int argb, int layer) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        float length = MathHelper.sqrt(dx * dx + dy * dy);
        dx /= length;
        dy /= length;
        float bx = x2 - dx * 16 * u;
        float by = y2 - dy * 16 * u;
        line(s, x1, y1, bx + dx * u, by + dy * u, 8 * u, argb, layer);
        s.poly(new float[]{x2, bx - dy * 12 * u, bx + dy * 12 * u}, new float[]{y2, by + dx * 12 * u, by - dx * 12 * u},
                argb, layer);
    }

    /** The standing man of a restroom sign, centred on cx; {@code k} widens him when he stands alone. */
    private static void man(Surface s, float cx, float y, float u, float k, int ink, int layer) {
        float w = u * k;
        s.disc(cx, y + 15 * u, 9 * w, ink, layer);
        s.rect(cx - 11 * w, y + 27 * u, cx + 11 * w, y + 60 * u, ink, layer);
        s.rect(cx - 20 * w, y + 27 * u, cx - 14 * w, y + 56 * u, ink, layer);
        s.rect(cx + 14 * w, y + 27 * u, cx + 20 * w, y + 56 * u, ink, layer);
        s.rect(cx - 11 * w, y + 60 * u, cx - 2 * w, y + 94 * u, ink, layer);
        s.rect(cx + 2 * w, y + 60 * u, cx + 11 * w, y + 94 * u, ink, layer);
    }

    /** The woman of a restroom sign: the same figure in a flared dress. */
    private static void woman(Surface s, float cx, float y, float u, float k, int ink, int layer) {
        float w = u * k;
        s.disc(cx, y + 15 * u, 9 * w, ink, layer);
        s.poly(new float[]{cx - 8 * w, cx + 8 * w, cx + 21 * w, cx - 21 * w},
                new float[]{y + 27 * u, y + 27 * u, y + 70 * u, y + 70 * u}, ink, layer);
        line(s, cx - 9 * w, y + 29 * u, cx - 20 * w, y + 52 * u, 6 * w, ink, layer);
        line(s, cx + 9 * w, y + 29 * u, cx + 20 * w, y + 52 * u, 6 * w, ink, layer);
        s.rect(cx - 9 * w, y + 70 * u, cx - 2 * w, y + 94 * u, ink, layer);
        s.rect(cx + 2 * w, y + 70 * u, cx + 9 * w, y + 94 * u, ink, layer);
    }

    /** A five-pointed star, point up: the inner pentagon plus five triangles (all convex). */
    private static void star(Surface s, float cx, float cy, float r, int argb, int layer) {
        float inner = r * 0.42f;
        float[] xs = new float[10];
        float[] ys = new float[10];
        for (int i = 0; i < 10; i++) {
            float a = (float) Math.toRadians(-90 + 36 * i);
            float rad = i % 2 == 0 ? r : inner;
            xs[i] = cx + rad * MathHelper.cos(a);
            ys[i] = cy + rad * MathHelper.sin(a);
        }
        s.poly(new float[]{xs[1], xs[3], xs[5], xs[7], xs[9]}, new float[]{ys[1], ys[3], ys[5], ys[7], ys[9]}, argb, layer);
        for (int i = 0; i < 10; i += 2) {
            int before = (i + 9) % 10;
            int after = (i + 1) % 10;
            s.poly(new float[]{xs[before], xs[i], xs[after]}, new float[]{ys[before], ys[i], ys[after]}, argb, layer);
        }
    }

    /** A ring sector from {@code fromDeg} to {@code toDeg} (screen angles, y down, 90 = bottom), as quads. */
    private static void arc(Surface s, float cx, float cy, float r0, float r1, float fromDeg, float toDeg,
                            int segments, int argb, int layer) {
        for (int i = 0; i < segments; i++) {
            float a0 = (float) Math.toRadians(fromDeg + (toDeg - fromDeg) * i / segments);
            float a1 = (float) Math.toRadians(fromDeg + (toDeg - fromDeg) * (i + 1) / segments);
            float c0 = MathHelper.cos(a0);
            float s0 = MathHelper.sin(a0);
            float c1 = MathHelper.cos(a1);
            float s1 = MathHelper.sin(a1);
            s.poly(new float[]{cx + r0 * c0, cx + r1 * c0, cx + r1 * c1, cx + r0 * c1},
                    new float[]{cy + r0 * s0, cy + r1 * s0, cy + r1 * s1, cy + r0 * s1}, argb, layer);
        }
    }

    /** A square outline of the given stroke, as four rects (corners shared, never overlapping). */
    private static void frame(Surface s, float x, float y, float size, float stroke, int argb, int layer) {
        s.rect(x, y, x + size, y + stroke, argb, layer);
        s.rect(x, y + size - stroke, x + size, y + size, argb, layer);
        s.rect(x, y + stroke, x + stroke, y + size - stroke, argb, layer);
        s.rect(x + size - stroke, y + stroke, x + size, y + size - stroke, argb, layer);
    }

    /** A straight stroke of the given thickness, square-ended. */
    private static void line(Surface s, float x1, float y1, float x2, float y2, float thickness, int argb, int layer) {
        float dx = x2 - x1;
        float dy = y2 - y1;
        float length = MathHelper.sqrt(dx * dx + dy * dy);
        if (length <= 0) {
            return;
        }
        float nx = -dy / length * thickness / 2.0f;
        float ny = dx / length * thickness / 2.0f;
        s.poly(new float[]{x1 + nx, x2 + nx, x2 - nx, x1 - nx}, new float[]{y1 + ny, y2 + ny, y2 - ny, y1 - ny}, argb, layer);
    }
}
