package com.dosland.emu;

/**
 * XMS 2.0 extended memory, written in Java. Programs find it through INT 2Fh (AX=4310h),
 * which gives them a far entry point. That entry is a ROM stub (vector {@link #VECTOR}),
 * so calls come here, and it returns with RETF.
 *
 * The 8 MB of RAM gives 7168 KB of extended memory (everything above the first 1 MB).
 * Each block is its own array, so there is no protected mode, no A20 gate and no HMA.
 * Lock/unlock and the upper memory blocks are not supported.
 */
final class Xms {

    /** Software interrupt vector whose ROM stub is the XMS entry point. */
    static final int VECTOR = 0xE0;
    /** Extended memory KB available: 8 MB of RAM less the first 1 MB. */
    static final int TOTAL_KB = 7168;
    static final int MAX_HANDLES = 32;

    private final Machine m;
    private final byte[][] blocks = new byte[MAX_HANDLES + 1][];   // index = handle; 0 unused
    private int usedKB;

    Xms(Machine m) {
        this.m = m;
    }

    /** Runs one XMS function. AH is the function; the other registers are the caller's. */
    void call() {
        Cpu c = m.cpu;
        switch (c.reg8(4)) {
            case 0x00: // get version
                c.r[Cpu.AX] = 0x0200;   // XMS 2.0
                c.r[Cpu.BX] = 0x0001;   // driver revision
                c.r[Cpu.DX] = 0;        // no high memory area
                return;
            case 0x08: { // query free extended memory
                int free = TOTAL_KB - usedKB;
                c.r[Cpu.AX] = free;     // largest block: all free memory is one area
                c.r[Cpu.DX] = free;     // total free
                c.setReg8(3, 0);        // BL: no error (AX holds the size, so not ok())
                return;
            }
            case 0x09: // allocate an extended memory block of DX KB
                allocate(c, c.r[Cpu.DX]);
                return;
            case 0x0A: // free the block with handle DX
                free(c, c.r[Cpu.DX]);
                return;
            case 0x0B: // move (copy) memory described by DS:SI
                move(c);
                return;
            case 0x0E: { // handle information
                byte[] b = handle(c.r[Cpu.DX]);
                if (b == null) {
                    fail(c, 0xA2);
                    return;
                }
                c.r[Cpu.DX] = b.length / 1024;
                c.setReg8(7, 0);                       // BH: lock count
                c.setReg8(3, freeHandles());           // BL: handles still free
                ok(c);
                return;
            }
            case 0x0F: // resize the block with handle DX to BX KB
                resize(c, c.r[Cpu.DX], c.r[Cpu.BX]);
                return;
            case 0x10: // request upper memory: none
                c.r[Cpu.AX] = 0;
                c.setReg8(3, 0xB1);
                return;
            default:   // includes lock/unlock (0C, 0D) and the rest
                fail(c, 0x80);
                return;
        }
    }

    private void allocate(Cpu c, int kb) {
        if (usedKB + kb > TOTAL_KB) {
            fail(c, 0xA0);                    // all extended memory is allocated
            return;
        }
        int h = freeHandleSlot();
        if (h < 0) {
            fail(c, 0xA1);                    // no handles left
            return;
        }
        blocks[h] = new byte[kb * 1024];
        usedKB += kb;
        c.r[Cpu.DX] = h;
        ok(c);
    }

    private void free(Cpu c, int h) {
        byte[] b = handle(h);
        if (b == null) {
            fail(c, 0xA2);
            return;
        }
        usedKB -= b.length / 1024;
        blocks[h] = null;
        ok(c);
    }

    private void resize(Cpu c, int h, int kb) {
        byte[] b = handle(h);
        if (b == null) {
            fail(c, 0xA2);
            return;
        }
        int oldKB = b.length / 1024;
        if (usedKB - oldKB + kb > TOTAL_KB) {
            fail(c, 0xA0);
            return;
        }
        byte[] nb = new byte[kb * 1024];
        System.arraycopy(b, 0, nb, 0, Math.min(b.length, nb.length));
        blocks[h] = nb;
        usedKB += kb - oldKB;
        ok(c);
    }

    /** The EMMove structure at DS:SI: length (dword), source handle and offset, destination handle and offset. */
    private void move(Cpu c) {
        int base = ((c.s[Cpu.DS] << 4) + c.r[Cpu.SI]) & 0xFFFFF;
        long length = u32(base);
        int srcH = u16(base + 4);
        long srcOff = u32(base + 6);
        int dstH = u16(base + 10);
        long dstOff = u32(base + 12);
        if (length > 0x7FFFFFFFL) {
            fail(c, 0xA7);
            return;
        }
        int len = (int) length;
        byte[] tmp = new byte[len];

        // Source: handle 0 means conventional memory, where the offset is a seg:off pointer.
        if (srcH == 0) {
            int lin = farAddress(srcOff);
            for (int i = 0; i < len; i++) tmp[i] = m.mem[(lin + i) & 0xFFFFF];
        } else {
            byte[] sb = handle(srcH);
            if (sb == null) { fail(c, 0xA3); return; }
            if (srcOff + len > sb.length) { fail(c, 0xA4); return; }
            System.arraycopy(sb, (int) srcOff, tmp, 0, len);
        }

        // Destination.
        if (dstH == 0) {
            int lin = farAddress(dstOff);
            for (int i = 0; i < len; i++) m.mem[(lin + i) & 0xFFFFF] = tmp[i];
        } else {
            byte[] db = handle(dstH);
            if (db == null) { fail(c, 0xA5); return; }
            if (dstOff + len > db.length) { fail(c, 0xA6); return; }
            System.arraycopy(tmp, 0, db, (int) dstOff, len);
        }
        ok(c);
    }

    private byte[] handle(int h) {
        if (h < 1 || h > MAX_HANDLES) return null;
        return blocks[h];
    }

    private int freeHandleSlot() {
        for (int h = 1; h <= MAX_HANDLES; h++) {
            if (blocks[h] == null) return h;
        }
        return -1;
    }

    private int freeHandles() {
        int n = 0;
        for (int h = 1; h <= MAX_HANDLES; h++) {
            if (blocks[h] == null) n++;
        }
        return n;
    }

    /** A far pointer stored as offset (low word) and segment (high word). */
    private static int farAddress(long farPtr) {
        return (int) ((((farPtr >>> 16) & 0xFFFF) << 4) + (farPtr & 0xFFFF)) & 0xFFFFF;
    }

    private int u16(int addr) {
        return (m.mem[addr & 0xFFFFF] & 0xFF) | (m.mem[(addr + 1) & 0xFFFFF] & 0xFF) << 8;
    }

    private long u32(int addr) {
        return (u16(addr) & 0xFFFFL) | ((long) u16(addr + 2) << 16);
    }

    private static void ok(Cpu c) {
        c.r[Cpu.AX] = 1;
        c.setReg8(3, 0);
    }

    private static void fail(Cpu c, int err) {
        c.r[Cpu.AX] = 0;
        c.setReg8(3, err);
    }
}
