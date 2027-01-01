package com.dosland.desktop;

import com.dosland.KeyCodes;
import com.dosland.emu.Machine;

import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.event.KeyEvent;
import java.util.function.Supplier;

/**
 * Turns computer keys into BIOS keystrokes (ASCII plus scan code), with the same rules as the
 * Android app. Pasted text is sent at the pace DOS reads it.
 */
final class DosKeys {

    private final Supplier<Machine> machine;
    private boolean suppressTyped;   // the key was already sent from keyPressed

    DosKeys(Supplier<Machine> machine) {
        this.machine = machine;
    }

    /** Sends Ctrl+C (Break), as the Break menu item does. */
    void sendBreak() {
        deliver(3, KeyCodes.letterScan('c'), false, false);
    }

    // ---- keys from the screen ----------------------------------------------------

    void keyPressed(KeyEvent e) {
        int code = e.getKeyCode();
        boolean ctrl = e.isControlDown();
        boolean alt = e.isAltDown();
        pushShiftFlags(e.isShiftDown(), ctrl, alt);
        suppressTyped = false;

        // Ctrl+Shift+V pastes the clipboard. DOS has no use for this key, so the app keeps it.
        if (ctrl && e.isShiftDown() && code == KeyEvent.VK_V) {
            paste(clipboardText());
            suppressTyped = true;
            return;
        }
        int[] special = specialKey(code);
        if (special != null) {
            deliver(special[0], special[1], ctrl, alt);
            suppressTyped = true;
            return;
        }
        if (ctrl || alt) {
            // Letters and digits come from the key code, so Ctrl+C and Alt+F use the right scan code.
            if (code >= KeyEvent.VK_A && code <= KeyEvent.VK_Z) {
                int lower = code + 32;
                deliver(lower, KeyCodes.letterScan(lower), ctrl, alt);
                suppressTyped = true;
            } else if (code >= KeyEvent.VK_0 && code <= KeyEvent.VK_9) {
                deliver(code, KeyCodes.scanOf(code), ctrl, alt);
                suppressTyped = true;
            } else {
                char c = e.getKeyChar();
                if (c >= 0x20 && c < 0x7F) {
                    deliver(c, KeyCodes.scanOf(c), ctrl, alt);
                    suppressTyped = true;
                }
            }
        }
    }

    void keyReleased(KeyEvent e) {
        pushShiftFlags(e.isShiftDown(), e.isControlDown(), e.isAltDown());
    }

    void keyTyped(KeyEvent e) {
        if (suppressTyped) {
            suppressTyped = false;
            return;
        }
        char c = e.getKeyChar();
        if (c >= 0x20 && c < 0x7F) {
            deliver(c, KeyCodes.scanOf(c), false, false);
        }
    }

    /** The DOS keys that have no character: Enter, Backspace, Tab, Esc, arrows, function keys and so on. */
    private static int[] specialKey(int code) {
        switch (code) {
            case KeyEvent.VK_ENTER: return new int[] {13, KeyCodes.SCAN_ENTER};
            case KeyEvent.VK_BACK_SPACE: return new int[] {8, KeyCodes.SCAN_BS};
            case KeyEvent.VK_TAB: return new int[] {9, KeyCodes.SCAN_TAB};
            case KeyEvent.VK_ESCAPE: return new int[] {27, KeyCodes.SCAN_ESC};
            case KeyEvent.VK_UP: return new int[] {0, KeyCodes.SCAN_UP};
            case KeyEvent.VK_DOWN: return new int[] {0, KeyCodes.SCAN_DOWN};
            case KeyEvent.VK_LEFT: return new int[] {0, KeyCodes.SCAN_LEFT};
            case KeyEvent.VK_RIGHT: return new int[] {0, KeyCodes.SCAN_RIGHT};
            case KeyEvent.VK_HOME: return new int[] {0, KeyCodes.SCAN_HOME};
            case KeyEvent.VK_END: return new int[] {0, KeyCodes.SCAN_END};
            case KeyEvent.VK_PAGE_UP: return new int[] {0, KeyCodes.SCAN_PGUP};
            case KeyEvent.VK_PAGE_DOWN: return new int[] {0, KeyCodes.SCAN_PGDN};
            case KeyEvent.VK_INSERT: return new int[] {0, KeyCodes.SCAN_INS};
            case KeyEvent.VK_DELETE: return new int[] {0, KeyCodes.SCAN_DEL};
            default:
                if (code >= KeyEvent.VK_F1 && code <= KeyEvent.VK_F12) {
                    return new int[] {0, KeyCodes.fnScan(code - KeyEvent.VK_F1 + 1)};
                }
                return null;
        }
    }

    // ---- sending -----------------------------------------------------------------

    /** Sends one key, applying Ctrl and Alt if they are held down. */
    private void deliver(int ascii, int scan, boolean ctrl, boolean alt) {
        Machine m = machine.get();
        if (m == null) return;
        int[] key = KeyCodes.withModifiers(ascii, scan, ctrl, alt);
        m.pushKey(key[0], key[1]);
    }

    /** Tells DOS which Ctrl, Alt and Shift keys are held (INT 16h shift status). */
    private void pushShiftFlags(boolean shift, boolean ctrl, boolean alt) {
        Machine m = machine.get();
        if (m != null) {
            m.setShiftFlags((shift ? 0x03 : 0) | (ctrl ? 0x04 : 0) | (alt ? 0x08 : 0));
        }
    }

    private static String clipboardText() {
        try {
            Transferable t = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (t != null && t.isDataFlavorSupported(DataFlavor.stringFlavor)) {
                return (String) t.getTransferData(DataFlavor.stringFlavor);
            }
        } catch (Exception e) {
            // No clipboard text: nothing to paste.
        }
        return "";
    }

    /** Pastes the clipboard text, as Ctrl+Shift+V does. */
    void pasteClipboard() {
        paste(clipboardText());
    }

    /**
     * Sends pasted text. A single newline is Enter. A longer paste is sent key by key: at the DOS
     * prompt its line breaks become spaces, so the paste is one command line; in a program editor
     * such as QBasic they stay as Enter, because the program needs them.
     */
    void paste(String text) {
        if (text == null || text.isEmpty()) return;
        Machine m = machine.get();
        if (m == null) return;
        boolean paste = text.length() > 1;
        boolean oneLine = paste && m.atDosPrompt();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') continue;
            if (c == '\r' || c == '\n') {
                if (!paste) deliver(13, KeyCodes.SCAN_ENTER, false, false);
                else if (oneLine) m.pushPasteKey(' ', KeyCodes.scanOf(' '));
                else m.pushPasteKey(13, KeyCodes.SCAN_ENTER);
            } else if (c < 0x80) {
                if (paste) m.pushPasteKey(c, KeyCodes.scanOf(c));
                else deliver(c, KeyCodes.scanOf(c), false, false);
            }
        }
    }
}
