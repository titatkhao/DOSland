package com.dosland.emu;

/** Drives the XMS driver through the same entry points a DOS program uses. */
public class XmsTest {
    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    static void ah(Machine m, int ah) {          // AH = function, the rest set by the caller
        m.cpu.r[Cpu.AX] = (m.cpu.r[Cpu.AX] & 0x00FF) | (ah << 8);
    }

    static void putU16(Machine m, int addr, int v) {
        m.mem[addr] = (byte) v;
        m.mem[addr + 1] = (byte) (v >> 8);
    }

    static void putU32(Machine m, int addr, long v) {
        putU16(m, addr, (int) (v & 0xFFFF));
        putU16(m, addr + 2, (int) ((v >>> 16) & 0xFFFF));
    }

    public static void main(String[] args) {
        Machine m = new Machine(new byte[1474560]);
        Cpu c = m.cpu;

        // INT 2Fh: installation check and entry point
        c.r[Cpu.AX] = 0x4300;
        m.bios.service(0x2F);
        check("INT 2Fh AX=4300h reports XMS installed (AL=80h)", c.reg8(0) == 0x80);
        c.r[Cpu.AX] = 0x4310;
        m.bios.service(0x2F);
        check("INT 2Fh AX=4310h gives the entry at F000:0480", c.s[Cpu.ES] == 0xF000 && c.r[Cpu.BX] == 0x480);
        check("entry stub returns with RETF (0xCB)", (m.mem[(0xF000 << 4) + 0x481] & 0xFF) == 0xCB);

        // version
        ah(m, 0x00);
        m.bios.service(Xms.VECTOR);
        check("XMS version is 2.0", c.r[Cpu.AX] == 0x0200);

        // query and allocate 64 KB
        ah(m, 0x08);
        m.bios.service(Xms.VECTOR);
        check("free extended memory starts at 7168 KB", c.r[Cpu.DX] == 7168 && c.r[Cpu.AX] == 7168);

        ah(m, 0x09);
        c.r[Cpu.DX] = 64;
        m.bios.service(Xms.VECTOR);
        int h = c.r[Cpu.DX];
        check("allocate 64 KB succeeds", c.r[Cpu.AX] == 1 && h == 1);

        // copy conventional 0000:2000 -> block, then block -> conventional 0000:4000
        for (int i = 0; i < 256; i++) m.mem[0x2000 + i] = (byte) i;
        int em = 0x3000;
        putU32(m, em, 256);            // length
        putU16(m, em + 4, 0);          // source: conventional
        putU32(m, em + 6, 0x2000);     // source far pointer 0000:2000
        putU16(m, em + 10, h);         // destination: the block
        putU32(m, em + 12, 0);         // offset in block
        c.s[Cpu.DS] = 0;
        c.r[Cpu.SI] = em;
        ah(m, 0x0B);
        m.bios.service(Xms.VECTOR);
        check("move conventional -> extended succeeds", c.r[Cpu.AX] == 1);

        for (int i = 0; i < 256; i++) m.mem[0x2000 + i] = 0;
        putU16(m, em + 4, h);          // source: the block
        putU32(m, em + 6, 0);
        putU16(m, em + 10, 0);         // destination: conventional
        putU32(m, em + 12, 0x4000);
        ah(m, 0x0B);
        m.bios.service(Xms.VECTOR);
        boolean same = true;
        for (int i = 0; i < 256; i++) same &= (m.mem[0x4000 + i] & 0xFF) == i;
        check("data comes back unchanged after a round trip", same);

        // handle info and free memory
        ah(m, 0x0E);
        c.r[Cpu.DX] = h;
        m.bios.service(Xms.VECTOR);
        check("handle info reports 64 KB", c.r[Cpu.AX] == 1 && c.r[Cpu.DX] == 64);

        ah(m, 0x08);
        m.bios.service(Xms.VECTOR);
        check("free memory drops to 7104 KB while the block is held", c.r[Cpu.DX] == 7104);

        // too big: error A0h
        ah(m, 0x09);
        c.r[Cpu.DX] = 8000;
        m.bios.service(Xms.VECTOR);
        check("allocating more than is free fails with A0h", c.r[Cpu.AX] == 0 && c.reg8(3) == 0xA0);

        // resize, free, and a second free fails
        ah(m, 0x0F);
        c.r[Cpu.DX] = h;
        c.r[Cpu.BX] = 128;
        m.bios.service(Xms.VECTOR);
        check("resize to 128 KB succeeds", c.r[Cpu.AX] == 1);

        ah(m, 0x0A);
        c.r[Cpu.DX] = h;
        m.bios.service(Xms.VECTOR);
        check("free succeeds", c.r[Cpu.AX] == 1);
        ah(m, 0x0A);
        c.r[Cpu.DX] = h;
        m.bios.service(Xms.VECTOR);
        check("freeing the same handle again fails with A2h", c.r[Cpu.AX] == 0 && c.reg8(3) == 0xA2);

        ah(m, 0x08);
        m.bios.service(Xms.VECTOR);
        check("all extended memory is free again", c.r[Cpu.DX] == 7168);

        // INT 15h AH=88 reports the extended memory size
        c.r[Cpu.AX] = 0x8800;
        m.bios.service(0x15);
        check("INT 15h AH=88 reports 7168 KB", c.r[Cpu.AX] == 7168);

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
