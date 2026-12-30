package com.dosland;

import android.view.ScaleGestureDetector;

/** Pinch to zoom the terminal text, as in Termux. A top-level class: see DosInputConnection. */
final class PinchZoom implements ScaleGestureDetector.OnScaleGestureListener {

    private final TerminalView view;

    PinchZoom(TerminalView view) {
        this.view = view;
    }

    @Override
    public boolean onScale(ScaleGestureDetector d) {
        view.setZoom(view.getZoom() * d.getScaleFactor());
        return true;
    }

    @Override
    public boolean onScaleBegin(ScaleGestureDetector d) {
        return true;
    }

    @Override
    public void onScaleEnd(ScaleGestureDetector d) {
    }
}
