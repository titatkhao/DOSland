package com.dosland.emu;

/**
 * The mouse driver (INT 33h) and the mouse. The phone's touch screen moves it: a touch is a
 * left-button press at the touched point. Coordinates are in the units of the screen: 640 by
 * 200 in 80-column text, 320 by 200 in graphics mode 13h and 40-column text.
 */
public final class Mouse {

    /** Buttons the driver reports: left and right (bit 0 and bit 1). */
    static final int BUTTONS = 2;

    private int x;
    private int y;
    private int buttons;             // bit 0 left, bit 1 right, bit 2 middle
    private final int[] pressCount = new int[3];
    private final int[] releaseCount = new int[3];
    private final int[] pressX = new int[3];
    private final int[] pressY = new int[3];
    private final int[] releaseX = new int[3];
    private final int[] releaseY = new int[3];
    private int motionX;
    private int motionY;
    private int shown = -1;          // the cursor is drawn while this is 0 or more
    private int minX;
    private int maxX = 639;
    private int minY;
    private int maxY = 199;
    private boolean used;            // a program has called the driver since the boot

    public Mouse() {
        reset();
    }

    /** Power-on state of the driver: centred, hidden, no presses counted. */
    synchronized void reset() {
        x = (minX + maxX) / 2;
        y = (minY + maxY) / 2;
        buttons = 0;
        shown = -1;
        motionX = 0;
        motionY = 0;
        java.util.Arrays.fill(pressCount, 0);
        java.util.Arrays.fill(releaseCount, 0);
        java.util.Arrays.fill(pressX, 0);
        java.util.Arrays.fill(pressY, 0);
        java.util.Arrays.fill(releaseX, 0);
        java.util.Arrays.fill(releaseY, 0);
    }

    /** Sets the default range for a screen this wide (the height is always 200). */
    synchronized void setRange(int width) {
        minX = 0;
        maxX = width - 1;
        minY = 0;
        maxY = 199;
        x = Math.max(minX, Math.min(maxX, x));
        y = Math.max(minY, Math.min(maxY, y));
    }

    /** The phone reports the mouse: position in screen units, and the buttons held down. */
    synchronized void host(int nx, int ny, int nb) {
        nx = Math.max(minX, Math.min(maxX, nx));
        ny = Math.max(minY, Math.min(maxY, ny));
        int changed = nb ^ buttons;
        for (int b = 0; b < 3; b++) {
            int bit = 1 << b;
            if ((changed & bit) == 0) continue;
            if ((nb & bit) != 0) {
                pressCount[b]++;
                pressX[b] = nx;
                pressY[b] = ny;
            } else {
                releaseCount[b]++;
                releaseX[b] = nx;
                releaseY[b] = ny;
            }
        }
        motionX += nx - x;
        motionY += ny - y;
        x = nx;
        y = ny;
        buttons = nb & 7;
    }

    synchronized void show() {
        used = true;
        shown++;
    }

    synchronized void hide() {
        used = true;
        shown--;
    }

    synchronized void setPosition(int nx, int ny) {
        used = true;
        x = Math.max(minX, Math.min(maxX, nx));
        y = Math.max(minY, Math.min(maxY, ny));
    }

    synchronized void setHorizontal(int lo, int hi) {
        used = true;
        minX = lo;
        maxX = hi;
        x = Math.max(minX, Math.min(maxX, x));
    }

    synchronized void setVertical(int lo, int hi) {
        used = true;
        minY = lo;
        maxY = hi;
        y = Math.max(minY, Math.min(maxY, y));
    }

    /** Returns the press or release count of a button (0 left, 1 right, 2 middle) and clears it. */
    synchronized int takeCount(boolean press, int button) {
        int b = button < 0 || button > 2 ? 0 : button;
        used = true;
        int n;
        if (press) {
            n = pressCount[b];
            pressCount[b] = 0;
        } else {
            n = releaseCount[b];
            releaseCount[b] = 0;
        }
        return n;
    }

    synchronized int lastX(boolean press, int button) {
        int b = button < 0 || button > 2 ? 0 : button;
        return press ? pressX[b] : releaseX[b];
    }

    synchronized int lastY(boolean press, int button) {
        int b = button < 0 || button > 2 ? 0 : button;
        return press ? pressY[b] : releaseY[b];
    }

    /** Returns the motion since the last call (signed counts) and clears it. */
    synchronized int takeMotionX() {
        int v = motionX;
        motionX = 0;
        used = true;
        return v;
    }

    synchronized int takeMotionY() {
        int v = motionY;
        motionY = 0;
        return v;
    }

    synchronized int buttons() {
        used = true;
        return buttons;
    }

    synchronized int x() {
        return x;
    }

    synchronized int y() {
        return y;
    }

    /** True when a program has called the driver since the boot. */
    public synchronized boolean used() {
        return used;
    }

    /** True when the driver has been told to show the cursor and not hidden it again. */
    public synchronized boolean visible() {
        return shown >= 0;
    }
}
