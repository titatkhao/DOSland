package com.dosland;

/**
 * Key codes shared by the Android app and the Windows version. They turn a key into the
 * BIOS keyboard codes DOS reads: an ASCII byte plus a PS/2 scan code (set 1). This class has
 * no Android code, so it builds on any Java.
 */
public final class KeyCodes {

    private KeyCodes() {}

    public static final int SCAN_ESC = 0x01;
    public static final int SCAN_BS = 0x0E;
    public static final int SCAN_TAB = 0x0F;
    public static final int SCAN_ENTER = 0x1C;
    public static final int SCAN_HOME = 0x47;
    public static final int SCAN_UP = 0x48;
    public static final int SCAN_PGUP = 0x49;
    public static final int SCAN_LEFT = 0x4B;
    public static final int SCAN_RIGHT = 0x4D;
    public static final int SCAN_END = 0x4F;
    public static final int SCAN_DOWN = 0x50;
    public static final int SCAN_PGDN = 0x51;
    public static final int SCAN_INS = 0x52;
    public static final int SCAN_DEL = 0x53;

    /** Scan codes for a..z, indexed by letter - 'a'. */
    private static final int[] LETTER_SCAN = {
        0x1E, 0x30, 0x2E, 0x20, 0x12, 0x21, 0x22, 0x23, 0x17, 0x24, 0x25, 0x26, 0x32,
        0x31, 0x18, 0x19, 0x10, 0x13, 0x1F, 0x14, 0x16, 0x2F, 0x11, 0x2D, 0x15, 0x2C,
    };

    public static int letterScan(int lowerCase) {
        return LETTER_SCAN[lowerCase - 'a'];
    }

    /**
     * Applies latched CTRL and ALT to one key the way the PC BIOS does (INT 16h):
     * CTRL+letter gives control codes 1-26, CTRL+[ \ ] ^ _ @ give 27-31 and 0, CTRL+Enter gives
     * LF, CTRL+Backspace gives DEL, and CTRL with any other printable key gives ASCII 0. ALT always
     * gives ASCII 0. The scan code is kept in every case, so programs read the key that was pressed.
     * Returns {ascii, scan}.
     */
    public static int[] withModifiers(int ascii, int scan, boolean ctrl, boolean alt) {
        int a = ascii;
        int s = scan;
        if (ctrl) {
            int lower = (a >= 'A' && a <= 'Z') ? a + 32 : a;
            if (lower >= 'a' && lower <= 'z') {
                a = lower - 'a' + 1;
                s = letterScan(lower);
            } else if (a >= 0x40 && a <= 0x5F) {
                a &= 0x1F;                         // CTRL+@ [ \ ] ^ _
            } else if (a == 13) {
                a = 10;                            // CTRL+Enter = LF
            } else if (a == 8) {
                a = 0x7F;                          // CTRL+Backspace = DEL
            } else if (a >= 0x20 && a < 0x7F) {
                a = 0;                             // CTRL+digit, CTRL+symbol, CTRL+Space: no control code
            }
        }
        if (alt) {
            a = 0;                                 // ALT+key: ASCII 0 and the scan code
        }
        return new int[] {a, s};
    }

    /** Scan code of the key that types c on a US keyboard (0 if unknown). */
    public static int scanOf(int c) {
        if (c >= 'a' && c <= 'z') return letterScan(c);
        if (c >= 'A' && c <= 'Z') return letterScan(c + 32);
        if (c >= '1' && c <= '9') return c - '1' + 0x02;
        switch (c) {
            case '0': return 0x0B;
            case ' ': return 0x39;
            case '-': return 0x0C;
            case '=': return 0x0D;
            case '[': return 0x1A;
            case ']': return 0x1B;
            case ';': return 0x27;
            case '\'': return 0x28;
            case '`': return 0x29;
            case '~': return 0x29;
            case '\\': return 0x2B;
            case '|': return 0x2B;
            case ',': return 0x33;
            case '.': return 0x34;
            case '/': return 0x35;
            case ':': return 0x27;
            case '"': return 0x28;
            case '_': return 0x0C;
            case '+': return 0x0D;
            case '{': return 0x1A;
            case '}': return 0x1B;
            case '<': return 0x33;
            case '>': return 0x34;
            case '?': return 0x35;
            case '!': return 0x02;
            case '@': return 0x03;
            case '#': return 0x04;
            case '$': return 0x05;
            case '%': return 0x06;
            case '^': return 0x07;
            case '&': return 0x08;
            case '*': return 0x09;
            case '(': return 0x0A;
            case ')': return 0x0B;
            default: return 0;
        }
    }

    /** Scan code of function key n (1..12). */
    public static int fnScan(int n) {
        if (n <= 10) return 0x3A + n;
        return n == 11 ? 0x85 : 0x86;
    }
}
