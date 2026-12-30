package com.dosland;

import java.util.HashMap;
import java.util.Map;

/**
 * Names the colour of a pixel on the graphics screen for a screen reader: "blue pixel", or
 * "background" when the pixel has the screen's most common colour.
 */
public final class PixelNamer {

    private PixelNamer() {}

    /** Reference colours; a pixel takes the name of the nearest one. */
    private static final int[] REF = {
        0x000000, 0x555555, 0xAAAAAA, 0xFFFFFF,
        0xFF0000, 0xAA0000, 0xFF8000, 0xAA5500,
        0xFFFF00, 0x00FF00, 0x008000, 0x00FFFF,
        0x008080, 0x0000FF, 0x0000AA, 0xFF00FF,
        0x800080, 0xFF80C0
    };
    private static final String[] NAME = {
        "black", "dark gray", "light gray", "white",
        "red", "dark red", "orange", "brown",
        "yellow", "green", "dark green", "cyan",
        "dark cyan", "blue", "dark blue", "magenta",
        "purple", "pink"
    };

    /** The name of the colour, without the word "pixel". */
    static String colourName(int rgb) {
        int r = (rgb >> 16) & 0xFF, g = (rgb >> 8) & 0xFF, b = rgb & 0xFF;
        int best = 0;
        long bestDist = Long.MAX_VALUE;
        for (int i = 0; i < REF.length; i++) {
            int dr = r - ((REF[i] >> 16) & 0xFF);
            int dg = g - ((REF[i] >> 8) & 0xFF);
            int db = b - (REF[i] & 0xFF);
            long d = (long) dr * dr + (long) dg * dg + (long) db * db;
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return NAME[best];
    }

    /** The colour that covers the most pixels: the background. */
    static int backgroundColour(int[] pixels) {
        Map<Integer, Integer> count = new HashMap<>();
        int best = pixels.length > 0 ? pixels[0] : 0;
        int bestCount = 0;
        for (int p : pixels) {
            Integer c = count.get(p);
            int n = c == null ? 1 : c + 1;
            count.put(p, n);
            if (n > bestCount) {
                bestCount = n;
                best = p;
            }
        }
        return best;
    }

    /**
     * What a screen reader should say for the pixel at (x, y) of a width-wide picture:
     * "background" for the background colour, otherwise "<colour> pixel".
     */
    public static String describe(int[] pixels, int width, int height, int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) return "outside the screen";
        int pixel = pixels[y * width + x];
        if (pixel == backgroundColour(pixels)) return "background";
        return colourName(pixel) + " pixel";
    }
}
