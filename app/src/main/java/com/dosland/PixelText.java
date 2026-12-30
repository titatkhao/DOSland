package com.dosland;

/**
 * Reads DOS text drawn as pixels, in any of the IBM PC screen fonts in DosFonts. A cell is text
 * only when its pixels match one glyph exactly, in two colours: ink and background. Matching is
 * exact, so scaled, smoothed or anti-aliased text is not read; the caller then falls back to the
 * colour of the pixel.
 */
public final class PixelText {

    private PixelText() {}


    /** Glyph rows per font, computed once: [font][glyph][row]. */
    private static int[][][] glyphs;
    /** Glyph order to try: printable ASCII first, then the other CP437 symbols. */
    private static final int[] ORDER = order();

    private static int[] order() {
        int[] o = new int[256];
        int n = 0;
        for (int i = 32; i <= 126; i++) o[n++] = i;
        for (int i = 0; i < 256; i++) if (i < 32 || i > 126) o[n++] = i;
        return o;
    }

    /** The glyph rows of every font, for the approximate reader. */
    static synchronized int[][][] glyphs() {
        if (glyphs == null) {
            int[][][] all = new int[DosFonts.count()][][];
            for (int f = 0; f < all.length; f++) {
                all[f] = new int[256][];
                for (int g = 0; g < 256; g++) all[f][g] = DosFonts.rows(f, g);
            }
            glyphs = all;
        }
        return glyphs;
    }

    /**
     * The text on the row through (x, y), or null when the point is not on a matching glyph.
     * Blank cells read as spaces; the result is trimmed. The longest reading over all fonts wins.
     */
    public static String readAt(int[] px, int w, int h, int x, int y) {
        int bg = PixelNamer.backgroundColour(px);
        String best = null;
        int[][][] g = glyphs();
        String exact = null;
        for (int f = 0; f < DosFonts.count(); f++) {
            String line = readFont(px, w, h, x, y, f, g[f], bg);
            if (line != null && (best == null || line.length() > best.length())) best = line;
        }
        if (best != null && best.replace("?", "").trim().isEmpty()) best = null;  // only unknown symbols
        if (best != null) return best;
        return FuzzyText.readAt(px, w, h, x, y, bg);
    }

    /** Tries every cell position that contains (x, y) for one font. */
    private static String readFont(int[] px, int w, int h, int x, int y, int f, int[][] glyph, int bg) {
        int cw = DosFonts.WIDTH[f];
        int ch = DosFonts.HEIGHT[f];
        String best = null;
        for (int oy = 0; oy < ch; oy++) {
            for (int ox = 0; ox < cw; ox++) {
                int gx = x - ox;
                int gy = y - oy;
                if (gx < 0 || gy < 0 || gx + cw > w || gy + ch > h) continue;
                if (cellChar(px, w, gx, gy, cw, ch, glyph, bg) < 0) continue;
                String line = readRow(px, w, h, gx, gy, cw, ch, glyph, bg);
                if (best == null || line.length() > best.length()) best = line;
            }
        }
        if (best == null || best.trim().isEmpty()) return null;
        return best.trim();
    }

    /**
     * The glyph of the cell at (gx, gy), or -1 if the cell is not exactly one glyph in two colours.
     * A cell of the background colour alone is a space (32).
     */
    private static int cellChar(int[] px, int w, int gx, int gy, int cw, int ch, int[][] glyph, int bg) {
        int c1 = px[gy * w + gx];
        int c2 = c1;
        for (int r = 0; r < ch; r++) {
            int row = (gy + r) * w + gx;
            for (int c = 0; c < cw; c++) {
                int p = px[row + c];
                if (p != c1) {
                    if (c2 == c1) {
                        c2 = p;
                    } else if (p != c2) {
                        return -1;
                    }
                }
            }
        }
        if (c2 == c1) return c1 == bg ? 32 : -1;
        // Ink is c1 or ink is c2: each gives one bit pattern per row; the glyph must match it.
        int[] asC1 = pattern(px, w, gx, gy, cw, ch, c1);
        int hit = find(asC1, glyph);
        if (hit >= 0) return hit;
        return find(pattern(px, w, gx, gy, cw, ch, c2), glyph);
    }

    /** One bit per pixel: 1 where the pixel is the ink colour, leftmost in bit cw-1. */
    private static int[] pattern(int[] px, int w, int gx, int gy, int cw, int ch, int ink) {
        int[] rows = new int[ch];
        for (int r = 0; r < ch; r++) {
            int row = (gy + r) * w + gx;
            int bits = 0;
            for (int c = 0; c < cw; c++) {
                bits = (bits << 1) | (px[row + c] == ink ? 1 : 0);
            }
            rows[r] = bits;
        }
        return rows;
    }

    private static int find(int[] pattern, int[][] glyph) {
        for (int g : ORDER) {
            int[] rows = glyph[g];
            boolean same = true;
            for (int r = 0; r < rows.length && same; r++) {
                if (rows[r] != pattern[r]) same = false;
            }
            if (same) return g;
        }
        return -1;
    }

    /** The text along the row of cells through the matched cell at (gx, gy). */
    private static String readRow(int[] px, int w, int h, int gx, int gy, int cw, int ch,
                                  int[][] glyph, int bg) {
        StringBuilder left = new StringBuilder();
        int x = gx - cw;
        for (; x >= 0; x -= cw) {
            int c = cellChar(px, w, x, gy, cw, ch, glyph, bg);
            if (c < 0) break;
            left.insert(0, toChar(c));
        }
        StringBuilder right = new StringBuilder();
        x = gx;
        for (; x + cw <= w; x += cw) {
            int c = cellChar(px, w, x, gy, cw, ch, glyph, bg);
            if (c < 0) break;
            right.append(toChar(c));
        }
        return left.toString() + right.toString();
    }

    private static char toChar(int glyph) {
        return glyph >= 32 && glyph <= 126 ? (char) glyph : (glyph == 32 ? ' ' : '?');
    }
}
