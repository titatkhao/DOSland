package com.dosland;

/**
 * Reads DOS text that is scaled (2x, 3x) or smoothed (anti-aliased) in the frame. Each glyph
 * cell is averaged back to glyph resolution, the ink share of every glyph pixel is worked out
 * between the background and ink colours, and the best glyph is taken only when it is close to
 * the cell and clearly better than the others. Less certain than PixelText, so it is used only
 * when exact matching finds nothing.
 */
final class FuzzyText {

    private FuzzyText() {}

    private static final int[] SCALES = {1, 2, 3};
    /** Minimum colour distance (sum of channel differences) between ink and background. */
    private static final int MIN_INK = 120;

    static String readAt(int[] px, int w, int h, int x, int y, int bg) {
        String best = null;
        for (int f = 0; f < DosFonts.count(); f++) {
            for (int s : SCALES) {
                int cw = DosFonts.WIDTH[f];
                int ch = DosFonts.HEIGHT[f];
                int cellW = cw * s;
                int cellH = ch * s;
                for (int oy = 0; oy < cellH; oy++) {
                    for (int ox = 0; ox < cellW; ox++) {
                        int gx = x - ox;
                        int gy = y - oy;
                        if (gx < 0 || gy < 0 || gx + cellW > w || gy + cellH > h) continue;
                        Cell c = cellAt(px, w, gx, gy, f, s, bg);
                        if (c == null || c.glyph < 0) continue;
                        String line = readRow(px, w, h, gx, gy, f, s, bg);
                        if (best == null || line.length() > best.length()) best = line;
                    }
                }
            }
        }
        if (best == null) return null;
        String t = best.trim();
        int letters = 0;
        for (int i = 0; i < t.length(); i++) if (Character.isLetterOrDigit(t.charAt(i))) letters++;
        return letters >= 2 ? t : null;     // a lone symbol is too likely to be noise
    }

    /** A recognised cell: its glyph (or -1), or a space for an empty cell (glyph 32). */
    static final class Cell {
        final int glyph;
        Cell(int glyph) { this.glyph = glyph; }
    }

    /**
     * Recognises the cell whose top-left is (gx, gy) for font f at scale s. Returns null when the
     * cell is not clearly text, and a Cell with glyph 32 when it is empty.
     */
    static Cell cellAt(int[] px, int w, int gx, int gy, int f, int s, int bg) {
        int cw = DosFonts.WIDTH[f];
        int ch = DosFonts.HEIGHT[f];
        int ink = inkColour(px, w, gx, gy, cw * s, ch * s, bg);
        if (ink == bg) return new Cell(32);
        int[] bits = coverage(px, w, gx, gy, cw, ch, s, bg, ink);
        int[][][] g = PixelText.glyphs();
        int bestG = -1;
        int bestMiss = Integer.MAX_VALUE;
        int secondMiss = Integer.MAX_VALUE;
        for (int gl = 0; gl < 256; gl++) {
            int[] rows = g[f][gl];
            int miss = 0;
            for (int r = 0; r < ch; r++) miss += Integer.bitCount(rows[r] ^ bits[r]);
            if (miss < bestMiss) {
                secondMiss = bestMiss;
                bestMiss = miss;
                bestG = gl;
            } else if (miss < secondMiss) {
                secondMiss = miss;
            }
        }
        int allowed = Math.max(1, (cw * ch) / 16);          // up to about 6% of the pixels
        if (bestMiss > allowed || secondMiss < bestMiss + 2) return null;
        if (bestG < 32 || bestG > 126) return null;      // approximate matches only for ASCII
        return new Cell(bestG);
    }

    /** The ink colour: the colour in the cell farthest from the background, if clearly distinct. */
    private static int inkColour(int[] px, int w, int gx, int gy, int cw, int ch, int bg) {
        int best = bg;
        int bestD = 0;
        for (int r = 0; r < ch; r++) {
            for (int c = 0; c < cw; c++) {
                int p = px[(gy + r) * w + gx + c];
                int d = dist(p, bg);
                if (d > bestD) {
                    bestD = d;
                    best = p;
                }
            }
        }
        return bestD < MIN_INK ? bg : best;
    }

    /** Ink share of each glyph pixel, averaged over its s by s block, thresholded at one half. */
    private static int[] coverage(int[] px, int w, int gx, int gy, int cw, int ch, int s, int bg, int ink) {
        int[] rows = new int[ch];
        int total = dist(ink, bg);
        for (int r = 0; r < ch; r++) {
            int bits = 0;
            for (int c = 0; c < cw; c++) {
                int sum = 0;
                for (int j = 0; j < s; j++) {
                    int row = (gy + r * s + j) * w + gx + c * s;
                    for (int i = 0; i < s; i++) {
                        sum += Math.min(total, dist(px[row + i], bg));
                    }
                }
                double share = (double) sum / ((double) s * s * total);
                bits = (bits << 1) | (share >= 0.5 ? 1 : 0);
            }
            rows[r] = bits;
        }
        return rows;
    }

    /** Sum of channel differences, used as the colour distance. */
    private static int dist(int a, int b) {
        return Math.abs(((a >> 16) & 0xFF) - ((b >> 16) & 0xFF))
                + Math.abs(((a >> 8) & 0xFF) - ((b >> 8) & 0xFF))
                + Math.abs((a & 0xFF) - (b & 0xFF));
    }

    private static String readRow(int[] px, int w, int h, int gx, int gy, int f, int s, int bg) {
        int cellW = DosFonts.WIDTH[f] * s;
        StringBuilder left = new StringBuilder();
        int x = gx - cellW;
        for (; x >= 0; x -= cellW) {
            Cell c = cellAt(px, w, x, gy, f, s, bg);
            if (c == null) break;
            left.insert(0, toChar(c.glyph));
        }
        StringBuilder right = new StringBuilder();
        x = gx;
        for (; x + cellW <= w; x += cellW) {
            Cell c = cellAt(px, w, x, gy, f, s, bg);
            if (c == null) break;
            right.append(toChar(c.glyph));
        }
        return left.toString() + right.toString();
    }

    private static char toChar(int glyph) {
        return glyph >= 32 && glyph <= 126 ? (char) glyph : (glyph == 32 ? ' ' : '?');
    }
}
