package com.dosland.desktop;

import com.dosland.Cp437;
import com.dosland.PixelNamer;
import com.dosland.PixelText;
import com.dosland.emu.Machine;

import javax.accessibility.Accessible;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.accessibility.AccessibleText;
import javax.swing.JComponent;
import javax.swing.text.AttributeSet;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.GraphicsEnvironment;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.function.Supplier;

/**
 * Draws the emulated screen: the 80 by 25 text screen with the 16 VGA colours, or mode 13h
 * (320 by 200, 256 colours) when a program uses graphics. Mouse input goes to the emulated
 * mouse. The screen text is exposed to screen readers such as NVDA through Java Access Bridge.
 */
final class DosScreen extends JComponent implements Accessible {

    private static final float ZOOM_MIN = 0.75f;
    private static final float ZOOM_MAX = 2.5f;
    private static final int PAD = 4;

    private final Supplier<Machine> machine;
    private volatile String message = "Starting DOSland...";
    private float zoom = 1f;
    private Font font;
    private float cellW;
    private float cellH;
    private float ascent;

    private final BufferedImage picture = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
    private final int[] picturePixels = new int[320 * 200];
    private String lastSpoken = "";
    private String spokenName = "DOS screen";

    DosScreen(Supplier<Machine> machine) {
        this.machine = machine;
        setFocusable(true);
        setBackground(Color.BLACK);
        setOpaque(true);
        setPreferredSize(new Dimension(800, 500));
        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                requestFocusInWindow();
                sendMouse(e, 1);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                sendMouse(e, 0);
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                sendMouse(e, 1);
            }

            @Override
            public void mouseMoved(MouseEvent e) {
                sendMouse(e, 0);
                announceUnderMouse(e);
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    float getZoom() {
        return zoom;
    }

    void setZoom(float z) {
        zoom = Math.max(ZOOM_MIN, Math.min(ZOOM_MAX, z));
        font = null;
        repaint();
    }

    void setMessage(String text) {
        message = text;
        repaint();
    }

    // ---- drawing -----------------------------------------------------------------

    /** The font: Consolas when Windows has it (it has the DOS box characters), else the system monospace font. */
    private static Font baseFont() {
        for (String name : GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()) {
            if (name.equalsIgnoreCase("Consolas")) return new Font("Consolas", Font.PLAIN, 16);
        }
        return new Font(Font.MONOSPACED, Font.PLAIN, 16);
    }

    /** Sizes the font so 80 columns fill the width at zoom 1, then applies zoom. */
    private void computeMetrics(Graphics2D g, int cols) {
        Font base = baseFont();
        g.setFont(base.deriveFont(100f));
        float unit = g.getFontMetrics().charWidth('M');
        float size = 100f * (getWidth() - 2 * PAD) / (cols * unit) * zoom;
        font = base.deriveFont(Math.max(6f, size));
        g.setFont(font);
        FontMetrics fm = g.getFontMetrics();
        cellW = fm.charWidth('M');
        cellH = fm.getHeight();
        ascent = fm.getAscent();
    }

    @Override
    protected void paintComponent(Graphics g0) {
        Graphics2D g = (Graphics2D) g0.create();
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, getWidth(), getHeight());
            Machine m = machine.get();
            if (m == null) {
                drawMessage(g, message);
                return;
            }
            if (!m.textMode()) {
                drawPicture(g, m);
                return;
            }
            drawText(g, m);
        } finally {
            g.dispose();
        }
    }

    private void drawText(Graphics2D g, Machine m) {
        int cols = m.columns();
        int rows = m.rows();
        if (font == null) computeMetrics(g, cols);
        g.setFont(font);
        boolean cursorOn = (System.currentTimeMillis() / 500) % 2 == 0;
        int curRow = m.cursorRow();
        int curCol = m.cursorCol();
        for (int r = 0; r < rows; r++) {
            float y = PAD + r * cellH;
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
                float x = PAD + c * cellW;
                if (bg != 0) {
                    g.setColor(new Color(Cp437.PALETTE[bg]));
                    g.fillRect((int) x, (int) y, (int) Math.ceil(cellW), (int) Math.ceil(cellH));
                }
                g.setColor(new Color(Cp437.PALETTE[fg]));
                g.drawString(String.valueOf(Cp437.GLYPH[m.textChar(idx)]), x, y + ascent);
            }
        }
        String error = m.fatalError();
        if (error != null) {
            g.setColor(new Color(255, 120, 120));
            g.drawString("Emulator stopped: " + error, PAD, PAD + rows * cellH + ascent);
        }
        spokenName = "DOS text screen";
    }

    /** Mode 13h scaled to fit the window, with the mouse cursor when the program shows one. */
    private void drawPicture(Graphics2D g, Machine m) {
        if (m.videoMode() != 0x13) {
            drawMessage(g, "Graphics mode (VGA " + Integer.toHexString(m.videoMode())
                    + ") is not shown yet. Text programs work.");
            return;
        }
        m.renderMode13(picturePixels);
        picture.setRGB(0, 0, 320, 200, picturePixels, 0, 320);
        float s = Math.min(getWidth() / 320f, getHeight() / 200f);
        float left = (getWidth() - 320 * s) / 2f;
        float top = (getHeight() - 200 * s) / 2f;
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(picture, Math.round(left), Math.round(top), Math.round(320 * s), Math.round(200 * s), null);
        if (m.mouseVisible()) {
            float cx = left + (m.mouseX() + 0.5f) * s;
            float cy = top + (m.mouseY() + 0.5f) * s;
            float arm = Math.max(6f, 3 * s);
            g.setColor(Color.WHITE);
            g.setStroke(new java.awt.BasicStroke(Math.max(2f, s / 2)));
            g.drawLine(Math.round(cx - arm), Math.round(cy), Math.round(cx + arm), Math.round(cy));
            g.drawLine(Math.round(cx), Math.round(cy - arm), Math.round(cx), Math.round(cy + arm));
        }
        spokenName = "DOS graphics screen, 320 by 200";
    }

    private void drawMessage(Graphics2D g, String text) {
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 14));
        g.setColor(new Color(154, 154, 154));
        int y = PAD + 20;
        for (String line : text.split("\n")) {
            g.drawString(line, PAD + 4, y);
            y += 20;
        }
    }

    // ---- mouse -------------------------------------------------------------------

    /** Maps a point on screen to mouse units for the current screen (320 or 640 across, 200 or 400 down). */
    private int[] mouseUnits(Machine m, int x, int y) {
        if (m.textMode()) {
            int cols = Math.max(1, m.columns());
            int rows = Math.max(1, m.rows());
            return new int[] {
                (int) ((x - PAD) * m.mouseWidth() / (cols * cellW)),
                (int) ((y - PAD) * m.mouseHeight() / (rows * cellH)),
            };
        }
        float s = Math.min(getWidth() / 320f, getHeight() / 200f);
        float left = (getWidth() - 320 * s) / 2f;
        float top = (getHeight() - 200 * s) / 2f;
        return new int[] {(int) ((x - left) / s), (int) ((y - top) / s)};
    }

    private void sendMouse(MouseEvent e, int buttons) {
        Machine m = machine.get();
        if (m == null) return;
        if (m.textMode() && !m.mouseUsed()) return;       // text programs that do not use the mouse
        int[] u = mouseUnits(m, e.getX(), e.getY());
        m.setMouse(u[0], u[1], buttons);
    }

    /** Reads the text or colour under the mouse on the graphics screen, as the Android app does. */
    private void announceUnderMouse(MouseEvent e) {
        Machine m = machine.get();
        if (m == null || m.textMode() || m.videoMode() != 0x13) return;
        int[] u = mouseUnits(m, e.getX(), e.getY());
        m.renderMode13(picturePixels);
        String text = PixelText.readAt(picturePixels, 320, 200, u[0], u[1]);
        String said = text != null ? text : PixelNamer.describe(picturePixels, 320, 200, u[0], u[1]);
        if (!said.equals(lastSpoken)) {
            lastSpoken = said;
            String old = spokenName;
            spokenName = said;
            AccessibleContext ctx = getAccessibleContext();
            ctx.setAccessibleDescription(said);
            firePropertyChange(AccessibleContext.ACCESSIBLE_DESCRIPTION_PROPERTY, old, said);
        }
    }

    // ---- accessibility -----------------------------------------------------------

    /** The current text screen as plain lines, with trailing spaces removed. */
    String screenText() {
        Machine m = machine.get();
        if (m == null) return message;
        if (!m.textMode()) {
            if (m.videoMode() == 0x13) {
                return "Graphics screen, 320 by 200. Mouse cursor at " + m.mouseX() + ", " + m.mouseY() + ".";
            }
            return "Graphics mode (VGA " + Integer.toHexString(m.videoMode())
                    + ") is not shown yet. Text programs work.";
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

    @Override
    public AccessibleContext getAccessibleContext() {
        if (accessibleContext == null) {
            accessibleContext = new AccessibleDosScreen();
        }
        return accessibleContext;
    }

    /** The screen as an accessible object: its name, its description and its text for screen readers. */
    private final class AccessibleDosScreen extends JComponent.AccessibleJComponent implements AccessibleText {
        @Override
        public String getAccessibleName() {
            return spokenName;
        }

        @Override
        public String getAccessibleDescription() {
            return super.getAccessibleDescription() != null ? super.getAccessibleDescription() : screenText();
        }

        @Override
        public AccessibleRole getAccessibleRole() {
            return AccessibleRole.TEXT;
        }

        @Override
        public AccessibleText getAccessibleText() {
            return this;
        }

        @Override
        public int getIndexAtPoint(java.awt.Point p) {
            return -1;
        }

        @Override
        public java.awt.Rectangle getCharacterBounds(int i) {
            return null;
        }

        @Override
        public int getCharCount() {
            return screenText().length();
        }

        @Override
        public int getCaretPosition() {
            return 0;
        }

        @Override
        public String getAtIndex(int part, int index) {
            String text = screenText();
            if (index < 0 || index >= text.length()) return null;
            if (part == AccessibleText.CHARACTER) return String.valueOf(text.charAt(index));
            if (part == AccessibleText.WORD) {
                int start = index;
                while (start > 0 && !Character.isWhitespace(text.charAt(start - 1))) start--;
                int end = index;
                while (end < text.length() && !Character.isWhitespace(text.charAt(end))) end++;
                return text.substring(start, end);
            }
            // SENTENCE: the whole line the index is on
            int start = text.lastIndexOf('\n', index - 1) + 1;
            int end = text.indexOf('\n', index);
            return text.substring(start, end < 0 ? text.length() : end);
        }

        @Override
        public String getAfterIndex(int part, int index) {
            return null;
        }

        @Override
        public String getBeforeIndex(int part, int index) {
            return null;
        }

        @Override
        public AttributeSet getCharacterAttribute(int i) {
            return null;
        }

        @Override
        public int getSelectionStart() {
            return 0;
        }

        @Override
        public int getSelectionEnd() {
            return 0;
        }

        @Override
        public String getSelectedText() {
            return null;
        }
    }
}
