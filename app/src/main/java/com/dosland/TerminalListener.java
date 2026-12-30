package com.dosland;

import android.view.KeyEvent;

/** Receives input from hardware keys, the soft keyboard and taps. */
public interface TerminalListener {
    /** A key was pressed. Return true if it was used. */
    boolean onKey(KeyEvent event);

    /** Text typed on the soft keyboard. */
    void onCommit(CharSequence text);

    /** Backspace from the soft keyboard. */
    void onDeleteBefore(int count);

    /** The screen was tapped (show the keyboard). */
    void onTap();
}
