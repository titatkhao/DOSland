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

    private static final int[] PALETTE = {
        0xFF000000, 0xFF0000AA, 0xFF00AA00, 0xFF00AAAA, 0xFFAA0000, 0xFFAA00AA, 0xFFAA5500, 0xFFAAAAAA,
        0xFF555555, 0xFF5555FF, 0xFF55FF55, 0xFF55FFFF, 0xFFFF5555, 0xFFFF55FF, 0xFFFFFF55, 0xFFFFFFFF,
    };

    /** Code page 437 to Unicode, so box drawing and DOS symbols render. */
    private static final int[] CP437_LOW = {
        0x20, 0x263A, 0x263B, 0x2665, 0x2666, 0x2663, 0x2660, 0x2022,
        0x25D8, 0x25CB, 0x25D9, 0x2642, 0x2640, 0x266A, 0x266B, 0x263C,
        0x25BA, 0x25C4, 0x2195, 0x203C, 0x00B6, 0x00A7, 0x25AC, 0x21A8,
        0x2191, 0x2193, 0x2192, 0x2190, 0x221F, 0x2194, 0x25B2, 0x25BC,
    };
    private static final int[] CP437_HIGH = {
        0x00C7, 0x00FC, 0x00E9, 0x00E2, 0x00E4, 0x00E0, 0x00E5, 0x00E7,
        0x00EA, 0x00EB, 0x00E8, 0x00EF, 0x00EE, 0x00EC, 0x00C4, 0x00C5,
        0x00C9, 0x00E6, 0x00C6, 0x00F4, 0x00F6, 0x00F2, 0x00FB, 0x00F9,
        0x00FF, 0x00D6, 0x00DC, 0x00A2, 0x00A3, 0x00A5, 0x20A7, 0x0192,
        0x00E1, 0x00ED, 0x00F3, 0x00FA, 0x00F1, 0x00D1, 0x00AA, 0x00BA,
        0x00BF, 0x2310, 0x00AC, 0x00BD, 0x00BC, 0x00A1, 0x00AB, 0x00BB,
        0x2591, 0x2592, 0x2593, 0x2502, 0x2524, 0x2561, 0x2562, 0x2556,
        0x2555, 0x2563, 0x2551, 0x2557, 0x255D, 0x255C, 0x255B, 0x2510,
        0x2514, 0x2534, 0x252C, 0x251C, 0x2500, 0x253C, 0x255E, 0x255F,
        0x255A, 0x2554, 0x2569, 0x2566, 0x2560, 0x2550, 0x256C, 0x2567,
        0x2568, 0x2564, 0x2565, 0x2559, 0x2558, 0x2552, 0x2553, 0x256B,
        0x256A, 0x2518, 0x250C, 0x2588, 0x2584, 0x258C, 0x2590, 0x2580,
        0x03B1, 0x00DF, 0x0393, 0x03C0, 0x03A3, 0x03C3, 0x00B5, 0x03C4,
        0x03A6, 0x0398, 0x03A9, 0x03B4, 0x221E, 0x03C6, 0x03B5, 0x2229,
        0x2261, 0x00B1, 0x2265, 0x2264, 0x2320, 0x2321, 0x00F7, 0x2248,
        0x00B0, 0x2219, 0x00B7, 0x221A, 0x207F, 0x00B2, 0x25A0, 0x00A0,
    };
    private static final char[] GLYPH = new char[256];

    static {
        for (int i = 0; i < 256; i++) {
            int cp;
            if (i < 0x20) cp = CP437_LOW[i];
            else if (i < 0x7F) cp = i;
            else if (i == 0x7F) cp = 0x2302;
            else cp = CP437_HIGH[i - 0x80];
            GLYPH[i] = (char) cp;
        }
    }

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
                    paint.setColor(PALETTE[bg]);
                    canvas.drawRect(x, y, x + cellW, y + cellH, paint);
                }
                if (fg != runFg) {
                    flushRun(canvas, run, runX, y, runFg);
                    runFg = fg;
                    runX = x;
                }
                run.append(GLYPH[m.textChar(idx)]);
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
            paint.setColor(PALETTE[fg]);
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
                sb.append(GLYPH[m.textChar(r * cols + c)]);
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
