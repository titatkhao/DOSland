package com.dosland;

import android.view.KeyEvent;

/**
 * Converts Android key input into BIOS keyboard codes. The code tables are in KeyCodes.
 */
final class Keys {

    private Keys() {}

    /** Returns {ascii, scan} for a key press, or null if DOS has no code for it. */
    static int[] fromKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        boolean ctrl = e.isCtrlPressed();
        boolean alt = e.isAltPressed();
        switch (code) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                return new int[] {13, KeyCodes.SCAN_ENTER};
            case KeyEvent.KEYCODE_DEL:
                return new int[] {8, KeyCodes.SCAN_BS};
            case KeyEvent.KEYCODE_FORWARD_DEL:
                return new int[] {0, KeyCodes.SCAN_DEL};
            case KeyEvent.KEYCODE_TAB:
                return new int[] {9, KeyCodes.SCAN_TAB};
            case KeyEvent.KEYCODE_ESCAPE:
                return new int[] {27, KeyCodes.SCAN_ESC};
            case KeyEvent.KEYCODE_DPAD_UP:
                return new int[] {0, KeyCodes.SCAN_UP};
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return new int[] {0, KeyCodes.SCAN_DOWN};
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return new int[] {0, KeyCodes.SCAN_LEFT};
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return new int[] {0, KeyCodes.SCAN_RIGHT};
            case KeyEvent.KEYCODE_MOVE_HOME:
                return new int[] {0, KeyCodes.SCAN_HOME};
            case KeyEvent.KEYCODE_MOVE_END:
                return new int[] {0, KeyCodes.SCAN_END};
            case KeyEvent.KEYCODE_PAGE_UP:
                return new int[] {0, KeyCodes.SCAN_PGUP};
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return new int[] {0, KeyCodes.SCAN_PGDN};
            case KeyEvent.KEYCODE_INSERT:
                return new int[] {0, KeyCodes.SCAN_INS};
            default:
                break;
        }
        if (code >= KeyEvent.KEYCODE_F1 && code <= KeyEvent.KEYCODE_F12) {
            return new int[] {0, KeyCodes.fnScan(code - KeyEvent.KEYCODE_F1 + 1)};
        }

        int letter = 0;
        if (code >= KeyEvent.KEYCODE_A && code <= KeyEvent.KEYCODE_Z) {
            letter = 'a' + (code - KeyEvent.KEYCODE_A);
        }
        if (letter != 0 && ctrl) {
            return new int[] {letter - 'a' + 1, KeyCodes.letterScan(letter)};   // Ctrl+A = 1 ... Ctrl+Z = 26
        }
        if (letter != 0 && alt) {
            return new int[] {0, KeyCodes.letterScan(letter)};                  // Alt+letter: ASCII 0 + scan
        }
        int uc = e.getUnicodeChar();                                   // respects Shift and layout
        if (uc >= 0x20 && uc < 0x7F) {
            return new int[] {uc, KeyCodes.scanOf(uc)};
        }
        return null;
    }
}
