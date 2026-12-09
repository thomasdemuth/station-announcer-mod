import com.stationannouncer.client.mtr.SignSymbols;
import com.stationannouncer.client.mtraddon.PosterLayout;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Offline contact sheet of every sign pictogram, drawn by the REAL
 * {@link SignSymbols#draw} through a pixel-buffer {@link PosterLayout.Surface}:
 * each symbol at 64 px and at 16 px (and the 16 px one again, enlarged 4x
 * nearest-neighbour, to judge what survives), on the black panel and on the
 * white one. No anti-aliasing: the game rasterises these quads without it.
 *
 * <p>Run (after a whole-tree javac to OUT, classpath = the loom classpath):
 * {@code javac -cp OUT:CP -d OUT tools/sign_symbols_test/SignSymbolSheet.java &&
 * java -Djava.awt.headless=true -cp OUT:CP SignSymbolSheet tools/previews/sign_symbols.png}</p>
 */
public final class SignSymbolSheet {
    private record Op(int layer, int order, java.awt.Shape shape, int argb) {
    }

    /** Collects the primitives, then paints them in layer order (stable), like the world's z offsets. */
    private static final class Raster implements PosterLayout.Surface {
        final List<Op> ops = new ArrayList<>();

        @Override
        public void rect(float x1, float y1, float x2, float y2, int argb, int layer) {
            ops.add(new Op(layer, ops.size(), new Rectangle2D.Float(Math.min(x1, x2), Math.min(y1, y2),
                    Math.abs(x2 - x1), Math.abs(y2 - y1)), argb));
        }

        @Override
        public void poly(float[] xs, float[] ys, int argb, int layer) {
            Path2D.Float path = new Path2D.Float();
            path.moveTo(xs[0], ys[0]);
            for (int i = 1; i < xs.length; i++) {
                path.lineTo(xs[i], ys[i]);
            }
            path.closePath();
            checkConvex(xs, ys);
            ops.add(new Op(layer, ops.size(), path, argb));
        }

        @Override
        public void disc(float cx, float cy, float radius, int argb, int layer) {
            ops.add(new Op(layer, ops.size(), new Ellipse2D.Float(cx - radius, cy - radius, radius * 2, radius * 2), argb));
        }

        @Override
        public void text(String string, float x, float y, float size, int argb, boolean bold) {
        }

        @Override
        public float width(String string, float size, boolean bold) {
            return 0;
        }

        void paint(Graphics2D g) {
            ops.sort(Comparator.comparingInt(Op::layer).thenComparingInt(Op::order));
            for (Op op : ops) {
                g.setColor(new Color(op.argb(), true));
                g.fill(op.shape());
            }
        }
    }

    static int concave;

    /** The world surface draws polygons as fans: a concave one would render wrong. */
    private static void checkConvex(float[] xs, float[] ys) {
        int n = xs.length;
        int sign = 0;
        for (int i = 0; i < n; i++) {
            float ax = xs[(i + 1) % n] - xs[i];
            float ay = ys[(i + 1) % n] - ys[i];
            float bx = xs[(i + 2) % n] - xs[(i + 1) % n];
            float by = ys[(i + 2) % n] - ys[(i + 1) % n];
            float cross = ax * by - ay * bx;
            if (Math.abs(cross) < 1e-4f) {
                continue;
            }
            int s = cross > 0 ? 1 : -1;
            if (sign == 0) {
                sign = s;
            } else if (s != sign) {
                concave++;
                return;
            }
        }
    }

    private static BufferedImage render(int num, int px, int ink, int background) {
        BufferedImage image = new BufferedImage(px, px, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_OFF);
        g.setColor(new Color(background, true));
        g.fillRect(0, 0, px, px);
        Raster raster = new Raster();
        int before = concave;
        SignSymbols.draw(raster, num, 0, 0, px, ink, background, 2);
        if (concave != before) {
            System.out.println("CONCAVE polygon in " + SignSymbols.name(num));
        }
        raster.paint(g);
        g.dispose();
        return image;
    }

    public static void main(String[] args) throws Exception {
        int count = SignSymbols.NAMES.length;
        int columns = 4;
        int cellW = 330;
        int cellH = 96;
        int rows = (count + columns - 1) / columns;
        BufferedImage sheet = new BufferedImage(columns * cellW, rows * cellH, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = sheet.createGraphics();
        g.setColor(new Color(0x2B2D31));
        g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        int black = 0xFF101012;
        int white = 0xFFF7F7F7;
        int paper = 0xFFF2F0E8;
        int inkDark = 0xFF151515;
        for (int i = 0; i < count; i++) {
            int num = SignSymbols.FIRST + i;
            int x = (i % columns) * cellW + 6;
            int y = (i / columns) * cellH + 4;
            g.setColor(new Color(0xD0D0D0));
            g.drawString(i + " " + SignSymbols.NAMES[i] + "  {s:" + SignSymbols.KEYS[i] + "}", x, y + 11);
            int top = y + 16;
            // black panel: 64, 16, 16 enlarged; white panel: 64, 16, 16 enlarged
            for (int theme = 0; theme < 2; theme++) {
                int ink = theme == 0 ? white : inkDark;
                int bg = theme == 0 ? black : paper;
                int bx = x + theme * 160;
                g.setColor(new Color(bg));
                g.fillRect(bx, top, 156, 72);
                g.drawImage(render(num, 64, ink, bg), bx + 4, top + 4, null);
                BufferedImage small = render(num, 16, ink, bg);
                g.drawImage(small, bx + 72, top + 4, null);
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
                g.drawImage(small, bx + 90, top + 4, 64, 64, null);
            }
        }
        g.dispose();
        File out = new File(args.length > 0 ? args[0] : "sign_symbols.png");
        ImageIO.write(sheet, "png", out);
        System.out.println(count + " symbols -> " + out + (concave > 0 ? "  (" + concave + " concave polygons!)" : ""));
    }
}
