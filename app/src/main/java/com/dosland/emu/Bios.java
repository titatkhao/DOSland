package com.dosland.emu;

import java.util.Calendar;

/**
 * BIOS services written in Java: video (INT 10h), equipment (INT 11h/12h), disk (INT 13h),
 * keyboard (INT 16h) and clock (INT 1Ah), plus harmless defaults for the rest.
 * MS-DOS calls these through the interrupt vectors exactly as it would on real hardware.
 */
public final class Bios {

    private static final int TEXT_COLS = 80;
    private static final int TEXT_ROWS = 25;

    private final Machine m;
    private final Cpu c;
    private final byte[] mem;

    private boolean waitingForKey;
    private int shiftFlags;
    private int textAttr = 0x07;

    Bios(Machine m) {
        this.m = m;
        this.c = m.cpu;
        this.mem = m.mem;
    }

    // ---- state set up at reset -------------------------------------------

    void initDataArea() {
        put16(0x410, 0x0021);                 // equipment: one floppy, 80x25 colour
        put16(0x413, 640);                    // base memory in KB
        mem[0x475] = (byte) ((m.hard != null ? 1 : 0) + (m.hard2 != null ? 1 : 0));  // hard disks installed
        mem[0x449] = 3;                       // video mode 3 (80x25 colour text)
        put16(0x44A, TEXT_COLS);              // columns
        put16(0x44C, TEXT_COLS * TEXT_ROWS * 2);
        put16(0x44E, 0);
        for (int i = 0; i < 16; i++) mem[0x450 + i] = 0;  // cursors for 8 pages
        mem[0x460] = 7;                       // cursor end line
        mem[0x461] = 6;                       // cursor start line
        mem[0x462] = 0;                       // active page
        put16(0x463, 0x3D4);                  // CRT controller port
        mem[0x484] = TEXT_ROWS - 1;           // rows - 1
        put16(0x485, 16);                     // character height
        put16(0x41A, KBD_START);              // keyboard buffer head
        put16(0x41C, KBD_START);              // keyboard buffer tail
        put16(0x480, KBD_START);              // buffer start offset
        put16(0x482, KBD_END);                // buffer end offset
        waitingForKey = false;
        shiftFlags = 0;
    }

    void clearScreen() {
        for (int i = 0; i < TEXT_COLS * TEXT_ROWS; i++) {
            mem[0xB8000 + i * 2] = 0x20;
            mem[0xB8000 + i * 2 + 1] = (byte) textAttr;
        }
        setCursor(0, 0);
    }

    // ---- keyboard: the BIOS ring buffer in the BIOS data area -------------
    // DOS reads keys straight from this buffer (0x41E-0x43D, head at 0x41A, tail at 0x41C),
    // so the UI writes keys here exactly as a real keyboard interrupt would.

    private static final int KBD_START = 0x41E;
    private static final int KBD_END = 0x43E;

    /** Pasted keys that wait for room in the buffer. Typed keys never wait: they are lost when the buffer is full. */
    private final java.util.ArrayDeque<Integer> pasteQueue = new java.util.ArrayDeque<>();

    /** Adds a typed key. ascii is 0 for keys without a character (arrows, F-keys). */
    public synchronized void pushKey(int ascii, int scan) {
        int word = ((scan & 0xFF) << 8) | (ascii & 0xFF);
        if (!pasteQueue.isEmpty()) { pasteQueue.add(word); return; }   // keep typing after a paste in order
        putWord(word);                                  // a full buffer drops the key, as on a real PC
    }

    /** Adds a pasted key: it waits its turn, so a long paste arrives complete. */
    public synchronized void pushPasteKey(int ascii, int scan) {
        pasteQueue.add(((scan & 0xFF) << 8) | (ascii & 0xFF));
        refill();
    }

    /** Writes one key into the BIOS buffer if there is room. */
    private boolean putWord(int word) {
        int head = get16(0x41A);
        int tail = get16(0x41C);
        int next = tail + 2;
        if (next >= KBD_END) next = KBD_START;
        if (next == head) return false;                // buffer full
        put16(tail, word);
        put16(0x41C, next);                            // publish after the word is written
        return true;
    }

    /** Moves waiting paste keys into the buffer while there is room. */
    private void refill() {
        while (!pasteQueue.isEmpty() && putWord(pasteQueue.peek())) pasteQueue.poll();
    }

    public synchronized void setShiftFlags(int flags) {
        shiftFlags = flags;
        mem[0x417] = (byte) flags;
    }

    synchronized boolean hasKey() {
        return get16(0x41A) != get16(0x41C);
    }

    private synchronized int takeKey() {
        int head = get16(0x41A);
        int k = get16(head);
        head += 2;
        if (head >= KBD_END) head = KBD_START;
        put16(0x41A, head);
        refill();                                      // room again: the next paste key moves in
        return k;
    }

    private synchronized int peekKey() {
        return get16(get16(0x41A));
    }

    private int get16(int addr) {
        return (mem[addr] & 0xFF) | ((mem[addr + 1] & 0xFF) << 8);
    }

    public boolean isBlocked() {
        return waitingForKey && !hasKey();
    }

    // ---- dispatch -----------------------------------------------------

    /** Private interrupt that the mouse driver (MOUSE.COM) uses to reach the emulated mouse. */
    static final int MOUSE_IRQ = 0x7F;

    /** Handles one BIOS vector. Returns true if the caller must retry later (blocked). */
    boolean service(int vec) {
        waitingForKey = false;
        switch (vec) {
            case 0x10: video(); return false;
            case 0x11: c.r[Cpu.AX] = 0x0021; return false;             // equipment list
            case 0x12: c.r[Cpu.AX] = 640; return false;                // memory size in KB
            case 0x13: disk(); return false;
            case 0x14: case 0x17: // serial and printer: report timeout, no devices
                c.setReg8(4, 0x80);
                return false;
            case 0x15: system(); return false;
            case 0x16: return keyboard();
            case 0x19: bootstrap(); return false;
            case 0x1A: clock(); return false;
            case 0x2F: multiplex(); return false;
            case Xms.VECTOR: m.xms.call(); return false;               // XMS entry point (far call)
            case MOUSE_IRQ: mouse(); return false;                     // the mouse driver's services (MOUSE.COM)
            case 0x08: m.pic.writeCommand(0x20); return false;         // timer tick: end of interrupt, as the BIOS does
            case NetCard.SERVICE: net(); return false;                 // the packet driver's card services (NETDRV.COM)
            default: return false;                                       // IRET: nothing to do
        }
    }

    /** The packet driver's services for the virtual network card (see NetCard). */
    private void net() {
        switch (c.reg8(4)) {
            case 0x02: { // receive: the next frame into ES:DI, at most CX bytes; CX = its length or 0
                byte[] f = m.net.take();
                int max = c.r[Cpu.CX] & 0xFFFF;
                if (f == null || f.length > max) {
                    c.r[Cpu.CX] = 0;
                    break;
                }
                System.arraycopy(f, 0, mem, linear(c.s[Cpu.ES], c.r[Cpu.DI]), f.length);
                c.r[Cpu.CX] = f.length;
                break;
            }
            case 0x03: // address: the card's 6-byte MAC into ES:DI
                System.arraycopy(NetCard.MAC, 0, mem, linear(c.s[Cpu.ES], c.r[Cpu.DI]), 6);
                break;
            case 0x04: { // send: the frame at DS:SI, CX bytes long
                int len = c.r[Cpu.CX] & 0xFFFF;
                if (len < 14 || len > NetCard.MAX_FRAME) break;
                byte[] f = new byte[len];
                System.arraycopy(mem, linear(c.s[Cpu.DS], c.r[Cpu.SI]), f, 0, len);
                m.net.transmit(f);
                break;
            }
            default:
                break;
        }
    }

    private static int linear(int seg, int off) {
        return (((seg & 0xFFFF) << 4) + (off & 0xFFFF)) & 0xFFFFF;
    }

    // ---- INT 10h: video ------------------------------------------------

    private void video() {
        int ah = c.reg8(4);
        int al = c.reg8(0);
        int bh = c.reg8(7);
        int bl = c.reg8(3);
        switch (ah) {
            case 0x00: // set mode: AL bit 7 means "keep the screen memory", which the mode uses
                setMode(al & 0x7F, (al & 0x80) == 0);
                break;
            case 0x01: // cursor shape
                mem[0x460] = (byte) (c.reg8(1) & 0x1F);   // CL = end line
                mem[0x461] = (byte) (c.reg8(5) & 0x1F);   // CH = start line
                break;
            case 0x02: // set cursor
                setCursor(c.reg8(6), c.reg8(2));
                break;
            case 0x03: // get cursor
                c.r[Cpu.DX] = (mem[0x451] & 0xFF) << 8 | (mem[0x450] & 0xFF);
                c.r[Cpu.CX] = (mem[0x461] & 0xFF) << 8 | (mem[0x460] & 0xFF);
                break;
            case 0x05: // select active page: only page 0 exists
                break;
            case 0x06: // scroll up
            case 0x07: // scroll down
                scroll(ah == 0x06, al, bh, c.reg8(5), c.reg8(1), c.reg8(6), c.reg8(2));
                break;
            case 0x08: { // read character and attribute at cursor
                int idx = cursorIndex();
                c.setReg8(0, mem[0xB8000 + idx * 2] & 0xFF);
                c.setReg8(4, mem[0xB8000 + idx * 2 + 1] & 0xFF);
                break;
            }
            case 0x09: // write character and attribute, count times, cursor unchanged
                writeCells(c.reg8(0), bl, c.r[Cpu.CX], false);
                break;
            case 0x0A: // write character only
                writeCells(c.reg8(0), -1, c.r[Cpu.CX], false);
                break;
            case 0x0E: // teletype output
                teletype(al);
                break;
            case 0x0F: // current mode
                c.r[Cpu.AX] = (TEXT_COLS << 8) | (mem[0x449] & 0xFF);
                c.setReg8(7, 0);
                break;
            case 0x13: // write string
                writeString(al, bl);
                break;
            case 0x12: // alternate select; BL=10h asks for the EGA/VGA information
                if (bl == 0x10) {
                    c.setReg8(7, 0);      // BH: colour mode
                    c.setReg8(3, 0x03);   // BL: 256 KB of video memory
                    c.setReg8(5, 0);      // CH: feature bits
                    c.setReg8(1, 0x09);   // CL: switch settings
                }
                break;
            case 0x10: // palette registers
                palette();
                break;
            case 0x1A: // display combination code: a VGA with a colour display
                if (al == 0x00) {
                    c.setReg8(0, 0x1A);   // AL=1Ah: the function is supported
                    c.setReg8(3, 0x08);   // BL: active display, VGA colour
                    c.setReg8(7, 0x00);   // BH: no inactive display
                }
                break;
            default:
                break;
        }
    }

    /**
     * INT 10h AH=10h: the DAC palette. 10h sets one register (BX index, DH red, CH green, CL blue),
     * 12h sets a block (BX first, CX count, ES:DX table of red, green, blue bytes), 15h and 17h read
     * them back. Values are 6-bit, as the VGA palette ports use.
     */
    private void palette() {
        int al = c.reg8(0);
        int index = c.r[Cpu.BX] & 0xFF;
        switch (al) {
            case 0x10:
                m.setDac(index, c.reg8(6), c.reg8(5), c.reg8(1));
                break;
            case 0x12: {
                int count = c.r[Cpu.CX] & 0xFFFF;
                int table = linear(c.s[Cpu.ES], c.r[Cpu.DX]);
                for (int i = 0; i < count; i++) {
                    int p = table + i * 3;
                    m.setDac((index + i) & 0xFF, mem[p] & 0xFF, mem[p + 1] & 0xFF, mem[p + 2] & 0xFF);
                }
                break;
            }
            case 0x15: {
                c.setReg8(6, m.dacValue(index, 0));
                c.setReg8(5, m.dacValue(index, 1));
                c.setReg8(1, m.dacValue(index, 2));
                break;
            }
            case 0x17: {
                int count = c.r[Cpu.CX] & 0xFFFF;
                int table = linear(c.s[Cpu.ES], c.r[Cpu.DX]);
                for (int i = 0; i < count; i++) {
                    int p = table + i * 3;
                    mem[p] = (byte) m.dacValue((index + i) & 0xFF, 0);
                    mem[p + 1] = (byte) m.dacValue((index + i) & 0xFF, 1);
                    mem[p + 2] = (byte) m.dacValue((index + i) & 0xFF, 2);
                }
                break;
            }
            default:
                break;
        }
    }

    /**
     * Sets a video mode. Text modes 0-3 and 7, and graphics mode 13h, are provided. Other modes
     * are refused and the current mode stays, rather than showing a blank screen.
     */
    private void setMode(int mode, boolean clear) {
        if (mode == 0x13) {
            mem[0x449] = (byte) mode;
            put16(0x44A, 320);
            if (clear) java.util.Arrays.fill(mem, 0xA0000, 0xAFA00, (byte) 0);   // the framebuffer starts black
            m.mouse.setRange(320);
            return;
        }
        if (mode == 0 || mode == 1 || mode == 2 || mode == 3 || mode == 7) {
            mem[0x449] = (byte) mode;
            put16(0x44A, mode == 0 || mode == 1 ? 40 : TEXT_COLS);
            textAttr = 0x07;
            if (clear) clearScreen();
            m.mouse.setRange(mode == 0 || mode == 1 ? 320 : 640);
        }
    }

    private int cursorIndex() {
        int row = mem[0x451] & 0xFF;
        int col = mem[0x450] & 0xFF;
        return row * TEXT_COLS + col;
    }

    private void setCursor(int row, int col) {
        if (row >= TEXT_ROWS) row = TEXT_ROWS - 1;
        if (col >= TEXT_COLS) col = TEXT_COLS - 1;
        mem[0x450] = (byte) col;
        mem[0x451] = (byte) row;
    }

    private void writeCells(int ch, int attr, int count, boolean advance) {
        int idx = cursorIndex();
        for (int i = 0; i < count && idx + i < TEXT_COLS * TEXT_ROWS; i++) {
            int p = 0xB8000 + (idx + i) * 2;
            mem[p] = (byte) ch;
            if (attr >= 0) mem[p + 1] = (byte) attr;
        }
    }

    private void teletype(int ch) {
        int row = mem[0x451] & 0xFF;
        int col = mem[0x450] & 0xFF;
        switch (ch) {
            case 0x07: // bell: a short tone on the sound card
                m.sb.beep(880, 120);
                break;
            case 0x08: // backspace
                if (col > 0) col--;
                break;
            case 0x09: // tab
                col = Math.min(TEXT_COLS - 1, (col + 8) & ~7);
                break;
            case 0x0A: // line feed
                row++;
                break;
            case 0x0D: // carriage return
                col = 0;
                break;
            default: {
                int p = 0xB8000 + (row * TEXT_COLS + col) * 2;
                mem[p] = (byte) ch;
                mem[p + 1] = (byte) textAttr;
                col++;
                if (col >= TEXT_COLS) {
                    col = 0;
                    row++;
                }
                break;
            }
        }
        if (row >= TEXT_ROWS) {
            scrollLines(1, textAttr, 0, 0, TEXT_ROWS - 1, TEXT_COLS - 1);
            row = TEXT_ROWS - 1;
        }
        setCursor(row, col);
    }

    /** INT 10h AH=13h. AL bit 0: move cursor after; bit 1: each char is followed by an attribute. */
    private void writeString(int mode, int attr) {
        int row = c.reg8(6);                       // DH
        int col = c.reg8(2);                       // DL
        int len = c.r[Cpu.CX];
        int seg = c.s[Cpu.ES];
        int off = c.r[Cpu.BP];
        boolean withAttr = (mode & 2) != 0;
        int cur = row * TEXT_COLS + col;
        for (int i = 0; i < len && cur < TEXT_COLS * TEXT_ROWS; i++) {
            int src = (seg << 4) + off + (withAttr ? i * 2 : i);
            int ch = mem[src & 0xFFFFF] & 0xFF;
            int a = withAttr ? (mem[(src + 1) & 0xFFFFF] & 0xFF) : attr;
            int p = 0xB8000 + cur * 2;
            mem[p] = (byte) ch;
            mem[p + 1] = (byte) a;
            cur++;
        }
        if ((mode & 1) != 0) setCursor(cur / TEXT_COLS, cur % TEXT_COLS);
    }

    private void scroll(boolean up, int lines, int attr, int top, int left, int bottom, int right) {
        if (lines == 0) {
            for (int r = top; r <= bottom; r++) fillRow(r, left, right, attr);
            return;
        }
        if (up) scrollLines(lines, attr, top, left, bottom, right);
        else scrollDown(lines, attr, top, left, bottom, right);
    }

    private void scrollLines(int lines, int attr, int top, int left, int bottom, int right) {
        for (int r = top; r <= bottom; r++) {
            int src = r + lines;
            for (int col = left; col <= right; col++) {
                int d = 0xB8000 + (r * TEXT_COLS + col) * 2;
                if (src <= bottom) {
                    int s = 0xB8000 + (src * TEXT_COLS + col) * 2;
                    mem[d] = mem[s];
                    mem[d + 1] = mem[s + 1];
                } else {
                    mem[d] = 0x20;
                    mem[d + 1] = (byte) attr;
                }
            }
        }
    }

    private void scrollDown(int lines, int attr, int top, int left, int bottom, int right) {
        for (int r = bottom; r >= top; r--) {
            int src = r - lines;
            for (int col = left; col <= right; col++) {
                int d = 0xB8000 + (r * TEXT_COLS + col) * 2;
                if (src >= top) {
                    int s = 0xB8000 + (src * TEXT_COLS + col) * 2;
                    mem[d] = mem[s];
                    mem[d + 1] = mem[s + 1];
                } else {
                    mem[d] = 0x20;
                    mem[d + 1] = (byte) attr;
                }
            }
        }
    }

    private void fillRow(int row, int left, int right, int attr) {
        for (int col = left; col <= right; col++) {
            int p = 0xB8000 + (row * TEXT_COLS + col) * 2;
            mem[p] = 0x20;
            mem[p + 1] = (byte) attr;
        }
    }

    // ---- INT 13h: disk (0 = floppy A:, 0x80 = hard disk C:, 0x81 = hard disk D:) ----

    private void disk() {
        int ah = c.reg8(4);
        int drive = c.reg8(2);
        DiskImage hdImg = drive == 0x80 ? m.hard : drive == 0x81 ? m.hard2 : null;
        boolean hd = hdImg != null;
        int hardCount = (m.hard != null ? 1 : 0) + (m.hard2 != null ? 1 : 0);
        if (drive != 0 && !hd) {
            // No such drive. Report "invalid" like a machine without it.
            c.setReg8(4, 0x01);
            flagOut(Cpu.CF, true);
            return;
        }
        switch (ah) {
            case 0x00: // reset
                c.setReg8(4, 0);
                flagOut(Cpu.CF, false);
                break;
            case 0x02: // read sectors (CHS)
                rw(false, hdImg);
                break;
            case 0x03: // write sectors (CHS)
                rw(true, hdImg);
                break;
            case 0x08: { // drive parameters
                if (hd) {
                    int cyl = (int) (hdImg.length() / (Machine.HD_HEADS * Machine.HD_SPT * Machine.SECTOR)) - 1;
                    c.r[Cpu.CX] = ((cyl & 0xFF) << 8) | (((cyl >> 8) & 3) << 6) | Machine.HD_SPT;
                    c.setReg8(6, Machine.HD_HEADS - 1);  // DH = last head
                    c.setReg8(2, hardCount);             // DL = number of hard disks
                } else {
                    c.r[Cpu.CX] = (79 << 8) | (18 & 0x3F); // CH = 79 cylinders, CL = 18 sectors
                    c.setReg8(6, 1);                       // DH = last head
                    c.setReg8(2, 1);                       // DL = number of drives
                    c.setReg8(3, 4);                       // BL = 1.44 MB
                }
                c.setReg8(4, 0);
                flagOut(Cpu.CF, false);
                break;
            }
            case 0x15: // drive type
                if (hd) {
                    long sectors = hdImg.length() / Machine.SECTOR;
                    c.setReg8(4, 3);                       // fixed disk
                    c.r[Cpu.CX] = (int) ((sectors >>> 16) & 0xFFFF);
                    c.r[Cpu.DX] = (int) (sectors & 0xFFFF);
                } else {
                    c.setReg8(4, 1);                       // floppy without change line
                }
                flagOut(Cpu.CF, false);
                break;
            case 0x16: // change status: no change
                c.setReg8(4, 0);
                flagOut(Cpu.CF, false);
                break;
            default:
                // Includes the LBA extensions (AH=41h-48h): not supported, so DOS uses CHS.
                c.setReg8(4, 0x01);
                flagOut(Cpu.CF, true);
                break;
        }
    }

    /** Reads or writes sectors on the given hard disk, or on the floppy if hdImg is null. */
    private void rw(boolean write, DiskImage hdImg) {
        boolean hd = hdImg != null;
        DiskImage img = hd ? hdImg : m.floppy;
        int heads = hd ? Machine.HD_HEADS : 2;
        int spt = hd ? Machine.HD_SPT : 18;
        int count = c.reg8(0);
        int track = c.reg8(5) | ((c.reg8(1) & 0xC0) << 2);
        int sector = c.reg8(1) & 0x3F;
        int head = c.reg8(6);
        int lba = (track * heads + head) * spt + (sector - 1);
        int seg = c.s[Cpu.ES];
        int off = c.r[Cpu.BX];
        int bytes = count * Machine.SECTOR;
        int diskOff = lba * Machine.SECTOR;
        if (count == 0 || sector < 1 || head >= heads || lba < 0 || diskOff + bytes > img.length()) {
            c.setReg8(4, 0x04); // sector not found
            c.setReg8(0, 0);
            flagOut(Cpu.CF, true);
            return;
        }
        byte[] tmp = new byte[bytes];
        boolean ok;
        if (write) {
            for (int i = 0; i < bytes; i++) tmp[i] = mem[((seg << 4) + off + i) & 0xFFFFF];
            ok = img.write(diskOff, tmp, bytes);
        } else {
            ok = img.read(diskOff, tmp, bytes);
            for (int i = 0; i < bytes && ok; i++) mem[((seg << 4) + off + i) & 0xFFFFF] = tmp[i];
        }
        if (!ok) {
            c.setReg8(4, 0x0C); // read/write error
            c.setReg8(0, 0);
            flagOut(Cpu.CF, true);
            return;
        }
        c.setReg8(4, 0);
        c.setReg8(0, count);
        flagOut(Cpu.CF, false);
    }

    // ---- INT 2Fh: multiplex. Only XMS is provided -------------------------

    private void multiplex() {
        if (c.r[Cpu.AX] == 0x4300) {                  // XMS installation check
            c.setReg8(0, 0x80);
        } else if (c.r[Cpu.AX] == 0x4310) {           // XMS entry point: ES:BX
            c.s[Cpu.ES] = Cpu.STUB_SEG;
            c.r[Cpu.BX] = Cpu.STUB_BASE + Xms.VECTOR * 4;
        } else {
            c.setReg8(0, 0);                          // not installed
        }
    }

    // ---- INT 15h: system services (extended memory from XMS, no APM) -------

    private void system() {
        int ah = c.reg8(4);
        if (ah == 0x88) { // extended memory size, in KB above 1 MB
            c.r[Cpu.AX] = Xms.TOTAL_KB;
            flagOut(Cpu.CF, false);
            return;
        }
        c.setReg8(4, 0x86);  // function not supported
        flagOut(Cpu.CF, true);
    }

    // ---- INT 16h: keyboard ------------------------------------------------

    /** Returns true to block (no key available yet). */
    /** INT 33h: the mouse driver. Only the functions that programs use are provided. */
    private void mouse() {
        Mouse ms = m.mouse;
        switch (c.r[Cpu.AX] & 0xFFFF) {
            case 0x00:                              // reset: installed, two buttons
                ms.reset();
                ms.setRange(m.mouseWidth());
                c.r[Cpu.AX] = 0xFFFF;
                c.r[Cpu.BX] = Mouse.BUTTONS;
                break;
            case 0x01:                              // show cursor
                ms.show();
                break;
            case 0x02:                              // hide cursor
                ms.hide();
                break;
            case 0x03:                              // position and buttons
                c.r[Cpu.BX] = ms.buttons();
                c.r[Cpu.CX] = ms.x();
                c.r[Cpu.DX] = ms.y();
                break;
            case 0x04:                              // set position
                ms.setPosition(c.r[Cpu.CX], c.r[Cpu.DX]);
                break;
            case 0x05:                              // button press info
            case 0x06: {                            // button release info
                boolean press = (c.r[Cpu.AX] & 0xFFFF) == 0x05;
                int button = c.r[Cpu.BX] & 0xFFFF;
                c.r[Cpu.AX] = ms.buttons();
                c.r[Cpu.BX] = ms.takeCount(press, button);
                c.r[Cpu.CX] = ms.lastX(press, button);
                c.r[Cpu.DX] = ms.lastY(press, button);
                break;
            }
            case 0x07:                              // horizontal range
                ms.setHorizontal(c.r[Cpu.CX] & 0xFFFF, c.r[Cpu.DX] & 0xFFFF);
                break;
            case 0x08:                              // vertical range
                ms.setVertical(c.r[Cpu.CX] & 0xFFFF, c.r[Cpu.DX] & 0xFFFF);
                break;
            case 0x0B:                              // motion since the last call
                c.r[Cpu.CX] = ms.takeMotionX() & 0xFFFF;
                c.r[Cpu.DX] = ms.takeMotionY() & 0xFFFF;
                break;
            default:
                break;                              // other functions have no effect here
        }
    }

    private boolean keyboard() {
        int ah = c.reg8(4);
        switch (ah) {
            case 0x00:
            case 0x10: // read key (wait)
                if (!hasKey()) {
                    waitingForKey = true;
                    return true;
                }
                c.r[Cpu.AX] = takeKey();
                return false;
            case 0x01:
            case 0x11: // key waiting? (does not remove it)
                if (!hasKey()) {
                    flagOut(Cpu.ZF, true);
                } else {
                    flagOut(Cpu.ZF, false);
                    c.r[Cpu.AX] = peekKey();
                }
                return false;
            case 0x02:
            case 0x12: // shift status
                c.setReg8(0, shiftFlags);
                return false;
            case 0x05: // store a keystroke: CH = scan code, CL = ASCII
                pushKey(c.reg8(1), c.reg8(5));
                c.setReg8(0, 0);
                return false;
            default:
                return false;
        }
    }

    // ---- INT 19h / INT 1Ah --------------------------------------------------

    /** Reboot: load the boot sector of the boot drive again and jump to it. */
    private void bootstrap() {
        int drive = m.loadBootSector();
        if (drive < 0) {
            m.halt("No operating system found on drive C:");
            return;
        }
        c.s[Cpu.CS] = 0;
        c.ip = 0x7C00;
        c.r[Cpu.DX] = drive;
    }

    /** Called by the timer every 1/18.2 s: bump the tick count at 0040:006C (wraps at midnight). */
    void tick() {
        long ticks = (get16(0x46C) | (get16(0x46E) << 16)) + 1;
        if (ticks >= 0x1800B0L) {        // 24 hours of ticks: set the midnight flag and wrap
            ticks = 0;
            mem[0x470] = 1;
        }
        put16(0x46C, (int) (ticks & 0xFFFF));
        put16(0x46E, (int) ((ticks >> 16) & 0xFFFF));
    }

    private void clock() {
        Calendar cal = Calendar.getInstance();
        switch (c.reg8(4)) {
            case 0x00: { // ticks since midnight, from the timer
                c.r[Cpu.CX] = get16(0x46E);
                c.r[Cpu.DX] = get16(0x46C);
                c.setReg8(0, mem[0x470] & 0xFF);
                mem[0x470] = 0;
                break;
            }
            case 0x02: { // real-time clock time, BCD
                c.r[Cpu.CX] = (bcd(cal.get(Calendar.HOUR_OF_DAY)) << 8) | bcd(cal.get(Calendar.MINUTE));
                c.r[Cpu.DX] = (bcd(cal.get(Calendar.SECOND)) << 8);
                flagOut(Cpu.CF, false);
                break;
            }
            case 0x04: { // real-time clock date, BCD
                c.r[Cpu.CX] = (0x20 << 8) | bcd(cal.get(Calendar.YEAR) % 100);
                c.r[Cpu.DX] = (bcd(cal.get(Calendar.MONTH) + 1) << 8) | bcd(cal.get(Calendar.DAY_OF_MONTH));
                flagOut(Cpu.CF, false);
                break;
            }
            default:
                break;
        }
    }

    private static int bcd(int v) {
        return ((v / 10) << 4) | (v % 10);
    }

    // ---- helpers ------------------------------------------------------------

    /**
     * Sets a result flag (CF/ZF) in the FLAGS word saved by the INT that called us.
     * The stub ends with IRET, which restores FLAGS from the stack, so this is what
     * the caller actually sees, exactly as on a real BIOS.
     */
    private void flagOut(int bit, boolean on) {
        int addr = ((c.s[Cpu.SS] << 4) + ((c.r[Cpu.SP] + 4) & 0xFFFF)) & 0xFFFFF;
        int f = (mem[addr] & 0xFF) | ((mem[addr + 1] & 0xFF) << 8);
        f = on ? (f | bit) : (f & ~bit);
        mem[addr] = (byte) f;
        mem[addr + 1] = (byte) (f >> 8);
    }

    private void put16(int addr, int v) {
        mem[addr] = (byte) v;
        mem[addr + 1] = (byte) (v >> 8);
    }
}
