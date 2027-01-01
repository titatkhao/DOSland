package com.dosland;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.InputType;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import com.dosland.emu.Machine;

/**
 * Draws the emulated 80x25 text screen (VGA text memory, 16 colours, code page 437 glyphs)
 * like a Termux terminal, and turns keyboard input into key events for the listener.
 */
public final class TerminalView extends View {

    private static final float PAD_DP = 4f;
    private static final float ZOOM_MIN = 0.75f;
    private static final float ZOOM_MAX = 2.5f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private final int touchSlop;

    private volatile Machine machine;
    private volatile String message = "Starting DOSland...";
    private TerminalListener listener;

    private float zoom = 1f;
    private float cellW, cellH, baseline, textSize;
    private float scrollX;
    // graphics mode 13h: the picture, its place on screen, and the mouse cursor
    private final int[] gfxPixels = new int[320 * 200];
    private Bitmap gfxBitmap;
    private final Paint gfxPaint = new Paint();
    private final Paint cursorPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float gfxScale = 1f;
    private float gfxLeft;
    private float gfxTop;
    private float downX, lastX;
    private boolean panning;
    private final ScaleGestureDetector scaler;

    public TerminalView(Context context) {
        this(context, null);
    }

    public TerminalView(Context context, AttributeSet attrs) {
        super(context, attrs);
        density = context.getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.BLACK);
        paint.setTypeface(Typeface.MONOSPACE);
        scaler = new ScaleGestureDetector(context, new PinchZoom(this));
    }

    public void setListener(TerminalListener l) {
        listener = l;
    }

    public void setMachine(Machine m) {
        machine = m;
        postInvalidate();
    }

    public void setMessage(String text) {
        message = text;
        postInvalidate();
    }

    public float getZoom() {
        return zoom;
    }

    public void setZoom(float z) {
        zoom = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, z));
        cellW = 0;   // recompute metrics on the next draw
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        cellW = 0;
        super.onSizeChanged(w, h, oldw, oldh);
    }

    /** Sizes the font so 80 columns fill the width at zoom 1, then applies zoom. */
    private void computeMetrics(int cols) {
        float pad = PAD_DP * density;
        float avail = getWidth() - 2 * pad;
        if (avail <= 0) return;
        paint.setTextSize(100f);
        float unit = paint.measureText("M");
        textSize = 100f * avail / (cols * unit) * zoom;
        paint.setTextSize(textSize);
        cellW = paint.measureText("M");
        Paint.FontMetrics fm = paint.getFontMetrics();
        cellH = fm.descent - fm.ascent;
        baseline = -fm.ascent;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        canvas.drawColor(Color.BLACK);
        Machine m = machine;
        if (m == null) {
            drawMessage(canvas, message);
            return;
        }
        int cols = m.columns();
        int rows = m.rows();
        if (cellW <= 0) computeMetrics(cols);
        if (cellW <= 0) return;

        float pad = PAD_DP * density;
        float contentW = cols * cellW + 2 * pad;
        float maxScroll = Math.max(0, contentW - getWidth());
        scrollX = Math.max(0, Math.min(scrollX, maxScroll));
        canvas.translate(pad - scrollX, pad);

        if (!m.textMode()) {
            canvas.translate(scrollX - pad, -pad);      // the picture uses the whole view
            if (m.videoMode() == 0x13) {
                drawGraphics(canvas, m);
            } else {
                drawMessage(canvas, "Graphics mode (VGA " + Integer.toHexString(m.videoMode()) +
                        ") is not shown yet. Text programs work.");
            }
            return;
        }

        paint.setTextSize(textSize);
        boolean cursorOn = (System.currentTimeMillis() / 500) % 2 == 0;
        int curRow = m.cursorRow();
        int curCol = m.cursorCol();

        for (int r = 0; r < rows; r++) {
            float y = r * cellH;
            int runFg = -1;
            StringBuilder run = new StringBuilder();
            float runX = 0;
            for (int c = 0; c < cols; c++) {
                int idx = r * cols + c;
                int attr = m.textAttr(idx);
                int fg = attr & 0x0F;
                int bg = (attr >> 4) & 0x07;
                if (cursorOn && r == curRow && c == curCol) {
                    int t = fg;
                    fg = bg;
                    bg = t;
                }
                float x = c * cellW;
                if (bg != 0) {
                    paint.setColor(Cp437.PALETTE[bg]);
                    canvas.drawRect(x, y, x + cellW, y + cellH, paint);
                }
                if (fg != runFg) {
                    flushRun(canvas, run, runX, y, runFg);
                    runFg = fg;
                    runX = x;
                }
                run.append(Cp437.GLYPH[m.textChar(idx)]);
            }
            flushRun(canvas, run, runX, y, runFg);
        }

        String error = m.fatalError();
        if (error != null) {
            paint.setColor(Color.rgb(255, 120, 120));
            canvas.drawText("Emulator stopped: " + error, 0, rows * cellH + baseline, paint);
            paint.setTextSize(textSize);
        }
    }

    private void flushRun(Canvas canvas, StringBuilder run, float x, float y, int fg) {
        if (run.length() > 0 && fg >= 0) {
            paint.setColor(Cp437.PALETTE[fg]);
            canvas.drawText(run, 0, run.length(), x, y + baseline, paint);
        }
        run.setLength(0);
    }

    private void drawMessage(Canvas canvas, String text) {
        paint.setTextSize(14 * density);
        paint.setColor(Color.rgb(154, 154, 154));
        float pad = PAD_DP * density;
        float y = pad + paint.getTextSize();
        for (String line : text.split("\n")) {
            canvas.drawText(line, pad, y, paint);
            y += paint.getTextSize() * 1.3f;
        }
    }

    // ---- touch: a tap shows the keyboard, a drag pans a zoomed screen ------------

    /** Draws mode 13h (320 by 200) scaled to fit the view, with the mouse cursor when shown. */
    private void drawGraphics(Canvas canvas, Machine m) {
        m.renderMode13(gfxPixels);
        if (gfxBitmap == null) gfxBitmap = Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888);
        gfxBitmap.setPixels(gfxPixels, 0, 320, 0, 0, 320, 200);
        float s = Math.min(getWidth() / 320f, getHeight() / 200f);
        gfxScale = s;
        gfxLeft = (getWidth() - 320 * s) / 2f;
        gfxTop = (getHeight() - 200 * s) / 2f;
        gfxPaint.setFilterBitmap(false);                 // keep the pixels sharp
        canvas.drawBitmap(gfxBitmap, null,
                new RectF(gfxLeft, gfxTop, gfxLeft + 320 * s, gfxTop + 200 * s), gfxPaint);
        if (m.mouseVisible()) {
            float cx = gfxLeft + (m.mouseX() + 0.5f) * s;
            float cy = gfxTop + (m.mouseY() + 0.5f) * s;
            float arm = Math.max(6f, 3 * s);
            cursorPaint.setColor(Color.WHITE);
            cursorPaint.setStrokeWidth(Math.max(2f, s / 2));
            canvas.drawLine(cx - arm, cy, cx + arm, cy, cursorPaint);
            canvas.drawLine(cx, cy - arm, cx, cy + arm, cursorPaint);
        }
    }

    /**
     * Maps a touch to mouse units for the current screen: 320 or 640 across, 200 down. Returns
     * {x, y} in those units (they may lie outside the screen; the mouse clamps them).
     */
    private int[] mouseUnits(Machine m, float x, float y) {
        if (m.textMode()) {
            float pad = PAD_DP * density;
            float originX = pad - scrollX;
            int cols = Math.max(1, m.columns());
            int rows = Math.max(1, m.rows());
            float ux = (x - originX) * m.mouseWidth() / (cols * cellW);
            float uy = (y - pad) * m.mouseHeight() / (rows * cellH);
            return new int[] {(int) ux, (int) uy};
        }
        float ux = (x - gfxLeft) / gfxScale;
        float uy = (y - gfxTop) / gfxScale;
        return new int[] {(int) ux, (int) uy};
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        // Graphics, or a text program that uses the mouse: touches are mouse input.
        Machine mouseMachine = machine;
        if (mouseMachine != null && (!mouseMachine.textMode() || mouseMachine.mouseUsed())) {
            if (e.getPointerCount() > 1 || scaler.isInProgress()) {
                scaler.onTouchEvent(e);
                return true;
            }
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE
                    || action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                int buttons = (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) ? 1 : 0;
                int[] u = mouseUnits(mouseMachine, e.getX(), e.getY());
                mouseMachine.setMouse(u[0], u[1], buttons);
                invalidate();
            }
            return true;
        }
        // A pinch zooms the text. Once a pinch has happened, this touch is never a tap.
        boolean wasScaling = scaler.isInProgress();
        scaler.onTouchEvent(e);
        if (wasScaling || scaler.isInProgress()) {
            panning = true;
            return true;
        }
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = e.getX();
                panning = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getX() - lastX;
                if (!panning && Math.abs(e.getX() - downX) > touchSlop) panning = true;
                if (panning) {
                    scrollX -= dx;
                    invalidate();
                }
                lastX = e.getX();
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (!panning && listener != null) {
                    listener.onTap();
                }
                return true;
            default:
                return true;
        }
    }

    // ---- accessibility ------------------------------------------------------------

    /**
     * The screen drawn on the canvas is invisible to TalkBack and other screen readers,
     * so the text on screen is also exposed as this view's text. Screen readers ask for it
     * when the user moves focus to the terminal. Each line of DOS output is one line here.
     */
    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        String text = screenText();
        info.setClassName("android.widget.TextView");
        info.setText(text);
        info.setContentDescription(text);
        info.setFocusable(true);
        Machine m = machine;
        if (m != null && !m.textMode() && m.videoMode() == 0x13) {
            // A picture has no text for a screen reader, so the view is a clickable control:
            // TalkBack's click clicks the mouse at its cursor, which is where the user sees it.
            info.setClickable(true);
            info.addAction(AccessibilityNodeInfo.ACTION_CLICK);
        }
    }

    /**
     * Touch-explore (TalkBack) sends hover events. On the graphics screen, hovering moves the
     * mouse cursor to that point and announces the text there, or else the colour there:
     * "blue pixel", or "background".
     */
    @Override
    public boolean onHoverEvent(MotionEvent e) {
        Machine m = machine;
        if (m == null || m.textMode() || m.videoMode() != 0x13) return super.onHoverEvent(e);
        int action = e.getActionMasked();
        if (action != MotionEvent.ACTION_HOVER_ENTER && action != MotionEvent.ACTION_HOVER_MOVE) {
            return super.onHoverEvent(e);
        }
        int[] u = mouseUnits(m, e.getX(), e.getY());
        m.setMouse(u[0], u[1], 0);
        m.renderMode13(gfxPixels);
        String text = PixelText.readAt(gfxPixels, 320, 200, u[0], u[1]);
        String said = text != null ? text : PixelNamer.describe(gfxPixels, 320, 200, u[0], u[1]);
        if (!said.equals(lastSpoken)) {
            lastSpoken = said;
            announceForAccessibility(said);
        }
        return true;
    }

    private String lastSpoken = "";

    /** TalkBack's click on the graphics screen presses and releases the mouse where its cursor is. */
    @Override
    public boolean performAccessibilityAction(int action, Bundle args) {
        Machine m = machine;
        if (action == AccessibilityNodeInfo.ACTION_CLICK && m != null && !m.textMode()
                && m.videoMode() == 0x13) {
            final int x = m.mouseX();
            final int y = m.mouseY();
            m.setMouse(x, y, 1);
            postDelayed(() -> {
                Machine now = machine;
                if (now != null) now.setMouse(x, y, 0);
            }, 80);
            return true;
        }
        return super.performAccessibilityAction(action, args);
    }

    /** The current text screen as plain lines, with trailing spaces removed. */
    String screenText() {
        Machine m = machine;
        if (m == null) return message;
        if (!m.textMode()) {
            if (m.videoMode() == 0x13) {
                return "Graphics screen, 320 by 200. Mouse cursor at " + m.mouseX() + ", " +
                        m.mouseY() + ". Activate to click where the cursor is.";
            }
            return "Graphics mode (VGA " + Integer.toHexString(m.videoMode()) +
                    ") is not shown yet. Text programs work.";
        }
        int cols = m.columns();
        int rows = m.rows();
        StringBuilder sb = new StringBuilder(rows * (cols + 1));
        for (int r = 0; r < rows; r++) {
            int end = cols;
            while (end > 0 && m.textChar(r * cols + end - 1) == ' ') end--;
            for (int c = 0; c < end; c++) {
                sb.append(Cp437.GLYPH[m.textChar(r * cols + c)]);
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    // ---- keyboard ---------------------------------------------------------------

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (listener != null && listener.onKey(event)) return true;
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        outAttrs.imeOptions = EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        return new DosInputConnection(this, listener);
    }
}
