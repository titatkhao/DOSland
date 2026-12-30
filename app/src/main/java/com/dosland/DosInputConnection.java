package com.dosland;

import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.BaseInputConnection;

/**
 * Soft keyboard bridge: text goes to DOS as keystrokes, not into a text field.
 * A top-level class (not nested in TerminalView) because d8 in build-tools 34
 * crashes on nested classes.
 *
 * Keyboards such as Gboard send letters as *composing* text, which they revise as the
 * user types (and may send the same letters again). So this class sends DOS only the
 * part that changed: backspaces for what was removed, then the new characters.
 */
final class DosInputConnection extends BaseInputConnection {

    private final TerminalListener listener;

    /** The composing text that has already been sent to DOS. */
    private String composing = "";

    DosInputConnection(View target, TerminalListener listener) {
        super(target, true);
        this.listener = listener;
    }

    /** Makes DOS show `text` in place of the composing text that was sent before. */
    private void replaceComposing(CharSequence text) {
        String next = text == null ? "" : text.toString();
        int common = 0;
        while (common < composing.length() && common < next.length()
                && composing.charAt(common) == next.charAt(common)) {
            common++;
        }
        int back = composing.length() - common;
        if (listener != null) {
            if (back > 0) listener.onDeleteBefore(back);
            if (next.length() > common) listener.onCommit(next.substring(common));
        }
        composing = next;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        replaceComposing(text);
        return true;
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        replaceComposing(text);
        composing = "";              // the text is final now; later edits start fresh
        return true;
    }

    @Override
    public boolean finishComposingText() {
        composing = "";              // already sent to DOS; keep it, just stop tracking it
        return true;
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        if (beforeLength > 0) {
            // Keep the tracked text in step with the backspaces sent to DOS.
            int fromComposing = Math.min(beforeLength, composing.length());
            composing = composing.substring(0, composing.length() - fromComposing);
            if (listener != null) listener.onDeleteBefore(beforeLength);
        }
        return true;
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        return deleteSurroundingText(beforeLength, afterLength);
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && listener != null) {
            listener.onKey(event);
        }
        return true;
    }
}
