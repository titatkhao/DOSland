package com.dosland.emu;

/**
 * Intel 8086 real-mode CPU. Implements the whole 8086 instruction set (no FPU, no
 * 286+ extensions), which is what MS-DOS 6.22 boot code and COMMAND.COM use.
 *
 * Interrupts are real: INT pushes FLAGS/CS/IP and jumps through the IVT. The IVT
 * points at small stubs in ROM (F000:0100 + 4*n) that contain the byte 0xF1 (a
 * private "hook" opcode handled by {@link Machine}) followed by IRET. That lets
 * BIOS services be written in Java while DOS can still hook and chain vectors.
 */
public final class Cpu {

    static final int AX = 0, CX = 1, DX = 2, BX = 3, SP = 4, BP = 5, SI = 6, DI = 7;
    static final int ES = 0, CS = 1, SS = 2, DS = 3;

    static final int CF = 0x0001, PF = 0x0004, AF = 0x0010, ZF = 0x0040, SF = 0x0080;
    static final int TF = 0x0100, IF = 0x0200, DF = 0x0400, OF = 0x0800;

    static final int STUB_SEG = 0xF000;
    static final int STUB_BASE = 0x0100;   // stub for vector n is at F000:(0x100 + 4n)

    final Machine m;
    final byte[] mem;
    final int[] r = new int[8];
    final int[] s = new int[4];
    int ip;
    int flags = 0x0002;

    /** Set by the BIOS when a service must wait (e.g. no key yet); run() returns. */
    boolean yield;

    private int segOverride = -1;
    private boolean modRegOp;
    private int modReg, modRm, ea, eaSeg;

    Cpu(Machine m) {
        this.m = m;
        this.mem = m.mem;
    }

    // ---- memory -------------------------------------------------------

    private int phys(int seg, int off) {
        return ((seg << 4) + off) & 0xFFFFF;
    }

    int rd8(int seg, int off) {
        return mem[phys(s[seg], off)] & 0xFF;
    }

    int rd16(int seg, int off) {
        return rd8(seg, off) | (rd8(seg, (off + 1) & 0xFFFF) << 8);
    }

    void wr8(int seg, int off, int v) {
        mem[phys(s[seg], off)] = (byte) v;
    }

    void wr16(int seg, int off, int v) {
        wr8(seg, off, v);
        wr8(seg, (off + 1) & 0xFFFF, v >> 8);
    }

    private int fetch8() {
        int v = mem[phys(s[CS], ip)] & 0xFF;
        ip = (ip + 1) & 0xFFFF;
        return v;
    }

    private int fetch16() {
        int lo = fetch8();
        return lo | (fetch8() << 8);
    }

    private int sext8(int v) {
        return (byte) v;
    }

    private void push(int v) {
        r[SP] = (r[SP] - 2) & 0xFFFF;
        wr16(SS, r[SP], v);
    }

    private int pop() {
        int v = rd16(SS, r[SP]);
        r[SP] = (r[SP] + 2) & 0xFFFF;
        return v;
    }

    // ---- registers and flags -----------------------------------------

    int reg8(int i) {
        return i < 4 ? (r[i] & 0xFF) : ((r[i - 4] >> 8) & 0xFF);
    }

    void setReg8(int i, int v) {
        if (i < 4) r[i] = (r[i] & 0xFF00) | (v & 0xFF);
        else r[i - 4] = (r[i - 4] & 0x00FF) | ((v & 0xFF) << 8);
    }

    boolean flag(int bit) {
        return (flags & bit) != 0;
    }

    void setFlag(int bit, boolean on) {
        if (on) flags |= bit;
        else flags &= ~bit;
    }

    private void szp(int res, int size) {
        int mask = size == 1 ? 0xFF : 0xFFFF;
        int sign = size == 1 ? 0x80 : 0x8000;
        setFlag(ZF, (res & mask) == 0);
        setFlag(SF, (res & sign) != 0);
        setFlag(PF, (Integer.bitCount(res & 0xFF) & 1) == 0);
    }

    // ---- operand decoding --------------------------------------------

    private void modrm() {
        int b = fetch8();
        int mod = b >> 6;
        modReg = (b >> 3) & 7;
        modRm = b & 7;
        if (mod == 3) {
            modRegOp = true;
            return;
        }
        modRegOp = false;
        int off;
        int defSeg = DS;
        switch (modRm) {
            case 0: off = r[BX] + r[SI]; break;
            case 1: off = r[BX] + r[DI]; break;
            case 2: off = r[BP] + r[SI]; defSeg = SS; break;
            case 3: off = r[BP] + r[DI]; defSeg = SS; break;
            case 4: off = r[SI]; break;
            case 5: off = r[DI]; break;
            case 6:
                if (mod == 0) {
                    off = fetch16();
                } else {
                    off = r[BP];
                    defSeg = SS;
                }
                break;
            default: off = r[BX]; break;
        }
        if (mod == 1) off += sext8(fetch8());
        else if (mod == 2) off += fetch16();
        ea = off & 0xFFFF;
        eaSeg = segOverride >= 0 ? segOverride : defSeg;
    }

    private int getRM8() {
        return modRegOp ? reg8(modRm) : rd8(eaSeg, ea);
    }

    private void setRM8(int v) {
        if (modRegOp) setReg8(modRm, v);
        else wr8(eaSeg, ea, v);
    }

    private int getRM16() {
        return modRegOp ? r[modRm] : rd16(eaSeg, ea);
    }

    private void setRM16(int v) {
        if (modRegOp) r[modRm] = v & 0xFFFF;
        else wr16(eaSeg, ea, v);
    }

    // ---- arithmetic --------------------------------------------------

    /** op: 0 ADD, 1 OR, 2 ADC, 3 SBB, 4 AND, 5 SUB, 6 XOR, 7 CMP. Returns result (masked). */
    private int alu(int op, int a, int b, int size) {
        int mask = size == 1 ? 0xFF : 0xFFFF;
        int sign = size == 1 ? 0x80 : 0x8000;
        a &= mask;
        b &= mask;
        int res;
        switch (op) {
            case 0: {
                res = a + b;
                setFlag(CF, res > mask);
                setFlag(OF, ((a ^ res) & (b ^ res) & sign) != 0);
                setFlag(AF, ((a ^ b ^ res) & 0x10) != 0);
                break;
            }
            case 2: {
                int c = flag(CF) ? 1 : 0;
                res = a + b + c;
                setFlag(CF, res > mask);
                setFlag(OF, ((a ^ res) & (b ^ res) & sign) != 0);
                setFlag(AF, ((a ^ b ^ res) & 0x10) != 0);
                break;
            }
            case 3: {
                int c = flag(CF) ? 1 : 0;
                res = a - b - c;
                setFlag(CF, a < b + c);
                setFlag(OF, ((a ^ b) & (a ^ res) & sign) != 0);
                setFlag(AF, ((a ^ b ^ res) & 0x10) != 0);
                break;
            }
            case 5:
            case 7: {
                res = a - b;
                setFlag(CF, a < b);
                setFlag(OF, ((a ^ b) & (a ^ res) & sign) != 0);
                setFlag(AF, ((a ^ b ^ res) & 0x10) != 0);
                break;
            }
            case 1:
                res = a | b;
                setFlag(CF, false); setFlag(OF, false); setFlag(AF, false);
                break;
            case 6:
                res = a ^ b;
                setFlag(CF, false); setFlag(OF, false); setFlag(AF, false);
                break;
            default: // 4: AND (also TEST)
                res = a & b;
                setFlag(CF, false); setFlag(OF, false); setFlag(AF, false);
                break;
        }
        res &= mask;
        szp(res, size);
        return res;
    }

    private int incdec(int a, int size, boolean dec) {
        int mask = size == 1 ? 0xFF : 0xFFFF;
        int sign = size == 1 ? 0x80 : 0x8000;
        a &= mask;
        int res = (dec ? a - 1 : a + 1) & mask;
        boolean cfSave = flag(CF);
        setFlag(OF, dec ? a == sign : a == (sign - 1));
        setFlag(AF, ((a ^ res) & 0x10) != 0);
        szp(res, size);
        setFlag(CF, cfSave);
        return res;
    }

    /** Group 2: rotates and shifts. op = modReg of the ModRM byte. */
    private int shift(int op, int v, int count, int size) {
        int bits = size * 8;
        int mask = size == 1 ? 0xFF : 0xFFFF;
        int sign = size == 1 ? 0x80 : 0x8000;
        v &= mask;
        count &= 0xFF;
        if (count == 0) return v;
        boolean cf = flag(CF);
        int orig = v;
        for (int i = 0; i < count; i++) {
            switch (op) {
                case 0: { // ROL
                    int msb = (v & sign) != 0 ? 1 : 0;
                    v = ((v << 1) | msb) & mask;
                    cf = msb == 1;
                    break;
                }
                case 1: { // ROR
                    int lsb = v & 1;
                    v = ((v >> 1) | (lsb << (bits - 1))) & mask;
                    cf = lsb == 1;
                    break;
                }
                case 2: { // RCL
                    int msb = (v & sign) != 0 ? 1 : 0;
                    v = ((v << 1) | (cf ? 1 : 0)) & mask;
                    cf = msb == 1;
                    break;
                }
                case 3: { // RCR
                    int lsb = v & 1;
                    v = ((v >> 1) | ((cf ? 1 : 0) << (bits - 1))) & mask;
                    cf = lsb == 1;
                    break;
                }
                case 4:
                case 6: { // SHL / SAL
                    cf = (v & sign) != 0;
                    v = (v << 1) & mask;
                    break;
                }
                case 5: { // SHR
                    cf = (v & 1) != 0;
                    v = v >> 1;
                    break;
                }
                default: { // 7: SAR
                    cf = (v & 1) != 0;
                    v = ((v >> 1) | (v & sign)) & mask;
                    break;
                }
            }
        }
        setFlag(CF, cf);
        if (count == 1) {
            boolean of;
            switch (op) {
                case 0: of = ((v & sign) != 0) != cf; break;
                case 1: of = ((v & sign) != 0) != ((v & (sign >> 1)) != 0); break;
                case 2: case 3: of = ((v & sign) != 0) != cf; break;
                case 5: of = (orig & sign) != 0; break;
                case 7: of = false; break;
                default: of = ((v & sign) != 0) != cf; break;
            }
            setFlag(OF, of);
        }
        if (op >= 4) szp(v, size);
        return v;
    }

    private boolean cond(int n) {
        boolean c;
        switch ((n >> 1) & 7) {
            case 0: c = flag(OF); break;
            case 1: c = flag(CF); break;
            case 2: c = flag(ZF); break;
            case 3: c = flag(CF) || flag(ZF); break;
            case 4: c = flag(SF); break;
            case 5: c = flag(PF); break;
            case 6: c = flag(SF) != flag(OF); break;
            default: c = flag(ZF) || (flag(SF) != flag(OF)); break;
        }
        return (n & 1) != 0 ? !c : c;
    }

    // ---- interrupts --------------------------------------------------

    /** Software or internal interrupt: push FLAGS, CS, IP and jump through the IVT. */
    void interrupt(int n) {
        push(flags & 0x0FFF);                  // an 80186 has bits 12-15 clear, so DOS does not see an 8086
        push(s[CS]);
        push(ip);
        flags &= ~(IF | TF);
        int vec = n * 4;           // IVT lives at absolute address 0
        ip = readAbs16(vec);
        s[CS] = readAbs16(vec + 2);
    }

    private int readAbs16(int addr) {
        return (mem[addr & 0xFFFFF] & 0xFF) | ((mem[(addr + 1) & 0xFFFFF] & 0xFF) << 8);
    }

    // ---- string instructions ----------------------------------------

    private int readSz(int seg, int off, int size) {
        return size == 1 ? rd8(seg, off) : rd16(seg, off);
    }

    private void writeSz(int seg, int off, int size, int v) {
        if (size == 1) wr8(seg, off, v);
        else wr16(seg, off, v);
    }

    private void stringOp(int op, int rep) {
        int size = (op & 1) == 0 ? 1 : 2;
        int step = flag(DF) ? -size : size;
        int srcSeg = segOverride >= 0 ? segOverride : DS;
        int kind = op & 0xFE;
        boolean compare = kind == 0xA6 || kind == 0xAE;
        do {
            if (rep != 0 && r[CX] == 0) break;
            switch (kind) {
                case 0xA4: // MOVS
                    writeSz(ES, r[DI], size, readSz(srcSeg, r[SI], size));
                    r[SI] = (r[SI] + step) & 0xFFFF;
                    r[DI] = (r[DI] + step) & 0xFFFF;
                    break;
                case 0xA6: // CMPS
                    alu(7, readSz(srcSeg, r[SI], size), readSz(ES, r[DI], size), size);
                    r[SI] = (r[SI] + step) & 0xFFFF;
                    r[DI] = (r[DI] + step) & 0xFFFF;
                    break;
                case 0xAA: // STOS
                    writeSz(ES, r[DI], size, size == 1 ? r[AX] & 0xFF : r[AX]);
                    r[DI] = (r[DI] + step) & 0xFFFF;
                    break;
                case 0xAC: // LODS
                    if (size == 1) setReg8(0, rd8(srcSeg, r[SI]));
                    else r[AX] = rd16(srcSeg, r[SI]);
                    r[SI] = (r[SI] + step) & 0xFFFF;
                    break;
                default: // 0xAE SCAS
                    alu(7, size == 1 ? r[AX] & 0xFF : r[AX], readSz(ES, r[DI], size), size);
                    r[DI] = (r[DI] + step) & 0xFFFF;
                    break;
            }
            if (rep == 0) break;
            r[CX] = (r[CX] - 1) & 0xFFFF;
            if (compare) {
                if (rep == 1 && !flag(ZF)) break;   // REPE/REPZ stops on mismatch
                if (rep == 2 && flag(ZF)) break;    // REPNE/REPNZ stops on match
            }
        } while (r[CX] != 0);
    }

    // ---- execution ---------------------------------------------------

    /** Executes one instruction (including any prefixes). */
    public void step() {
        segOverride = -1;
        int rep = 0;
        int op;
        while (true) {
            op = fetch8();
            if (op == 0x26) segOverride = ES;
            else if (op == 0x2E) segOverride = CS;
            else if (op == 0x36) segOverride = SS;
            else if (op == 0x3E) segOverride = DS;
            else if (op == 0xF3) rep = 1;
            else if (op == 0xF2) rep = 2;
            else if (op == 0xF0) { /* LOCK: no effect */ }
            else break;
        }
        exec(op, rep);
    }

    private void exec(int op, int rep) {
        if (op < 0x40) {
            int form = op & 7;
            if (form < 6) {
                int aop = (op >> 3) & 7;
                switch (form) {
                    case 0: { modrm(); int v = alu(aop, getRM8(), reg8(modReg), 1); if (aop != 7) setRM8(v); break; }
                    case 1: { modrm(); int v = alu(aop, getRM16(), r[modReg], 2); if (aop != 7) setRM16(v); break; }
                    case 2: { modrm(); int v = alu(aop, reg8(modReg), getRM8(), 1); if (aop != 7) setReg8(modReg, v); break; }
                    case 3: { modrm(); int v = alu(aop, r[modReg], getRM16(), 2); if (aop != 7) r[modReg] = v; break; }
                    case 4: { int v = alu(aop, r[AX] & 0xFF, fetch8(), 1); if (aop != 7) setReg8(0, v); break; }
                    default: { int v = alu(aop, r[AX], fetch16(), 2); if (aop != 7) r[AX] = v; break; }
                }
                return;
            }
            switch (op) {
                case 0x06: push(s[ES]); return;
                case 0x07: s[ES] = pop(); return;
                case 0x0E: push(s[CS]); return;
                case 0x16: push(s[SS]); return;
                case 0x17: s[SS] = pop(); return;
                case 0x1E: push(s[DS]); return;
                case 0x1F: s[DS] = pop(); return;
                case 0x27: daa(); return;
                case 0x2F: das(); return;
                case 0x37: aaa(); return;
                case 0x3F: aas(); return;
                default: throw unsupported(op);
            }
        }

        if (op < 0x48) { // INC r16
            r[op & 7] = incdec(r[op & 7], 2, false);
            return;
        }
        if (op < 0x50) { // DEC r16
            r[op & 7] = incdec(r[op & 7], 2, true);
            return;
        }
        if (op < 0x58) { push(r[op & 7]); return; }
        if (op < 0x60) { r[op & 7] = pop(); return; }
        if (op < 0x70) { // 80186 additions
            switch (op) {
                case 0x60: { // PUSHA
                    int sp = r[SP];
                    push(r[AX]); push(r[CX]); push(r[DX]); push(r[BX]);
                    push(sp); push(r[BP]); push(r[SI]); push(r[DI]);
                    return;
                }
                case 0x61: { // POPA
                    r[DI] = pop(); r[SI] = pop(); r[BP] = pop();
                    pop();                       // discard SP
                    r[BX] = pop(); r[DX] = pop(); r[CX] = pop(); r[AX] = pop();
                    return;
                }
                case 0x62: { // BOUND r16, m16&16
                    modrm();
                    if (modRegOp) throw unsupported(op);
                    int idx = (short) r[modReg];
                    int lo = (short) rd16(eaSeg, ea);
                    int hi = (short) rd16(eaSeg, (ea + 2) & 0xFFFF);
                    if (idx < lo || idx > hi) interrupt(5);
                    return;
                }
                case 0x68: push(fetch16()); return;                              // PUSH imm16
                case 0x6A: push(sext8(fetch8()) & 0xFFFF); return;               // PUSH imm8
                case 0x69: case 0x6B: { // IMUL r16, rm16, imm
                    modrm();
                    long a = (short) getRM16();
                    long b = op == 0x69 ? (short) fetch16() : sext8(fetch8());
                    long res = a * b;
                    r[modReg] = (int) (res & 0xFFFF);
                    setFlag(CF, res != (short) res);
                    setFlag(OF, res != (short) res);
                    return;
                }
                case 0x6C: case 0x6D: { // INS
                    int size = op == 0x6C ? 1 : 2;
                    int step = flag(DF) ? -size : size;
                    do {
                        if (rep != 0 && r[CX] == 0) break;
                        writeSz(ES, r[DI], size, m.in(r[DX], size));
                        r[DI] = (r[DI] + step) & 0xFFFF;
                        if (rep == 0) break;
                        r[CX] = (r[CX] - 1) & 0xFFFF;
                    } while (r[CX] != 0);
                    return;
                }
                case 0x6E: case 0x6F: { // OUTS
                    int size = op == 0x6E ? 1 : 2;
                    int step = flag(DF) ? -size : size;
                    int seg = segOverride >= 0 ? segOverride : DS;
                    do {
                        if (rep != 0 && r[CX] == 0) break;
                        m.out(r[DX], readSz(seg, r[SI], size), size);
                        r[SI] = (r[SI] + step) & 0xFFFF;
                        if (rep == 0) break;
                        r[CX] = (r[CX] - 1) & 0xFFFF;
                    } while (r[CX] != 0);
                    return;
                }
                default: throw unsupported(op);
            }
        }
        if (op < 0x80) {
            int rel = sext8(fetch8());
            if (cond(op & 0xF)) ip = (ip + rel) & 0xFFFF;
            return;
        }

        switch (op) {
            case 0x80: case 0x82: {
                modrm();
                int imm = fetch8();
                int aop = modReg;
                int v = alu(aop, getRM8(), imm, 1);
                if (aop != 7) setRM8(v);
                return;
            }
            case 0x81: {
                modrm();
                int imm = fetch16();
                int aop = modReg;
                int v = alu(aop, getRM16(), imm, 2);
                if (aop != 7) setRM16(v);
                return;
            }
            case 0x83: {
                modrm();
                int imm = sext8(fetch8()) & 0xFFFF;
                int aop = modReg;
                int v = alu(aop, getRM16(), imm, 2);
                if (aop != 7) setRM16(v);
                return;
            }
            case 0x84: { modrm(); alu(4, getRM8(), reg8(modReg), 1); return; }
            case 0x85: { modrm(); alu(4, getRM16(), r[modReg], 2); return; }
            case 0x86: { modrm(); int a = getRM8(); setRM8(reg8(modReg)); setReg8(modReg, a); return; }
            case 0x87: { modrm(); int a = getRM16(); setRM16(r[modReg]); r[modReg] = a; return; }
            case 0x88: { modrm(); setRM8(reg8(modReg)); return; }
            case 0x89: { modrm(); setRM16(r[modReg]); return; }
            case 0x8A: { modrm(); setReg8(modReg, getRM8()); return; }
            case 0x8B: { modrm(); r[modReg] = getRM16(); return; }
            case 0x8C: { modrm(); setRM16(s[modReg & 3]); return; }
            case 0x8D: { modrm(); if (!modRegOp) r[modReg] = ea; return; }
            case 0x8E: { modrm(); s[modReg & 3] = getRM16(); return; }
            case 0x8F: { modrm(); setRM16(pop()); return; }
            case 0x90: return; // NOP (also PAUSE with F3)
            case 0x91: case 0x92: case 0x93: case 0x94: case 0x95: case 0x96: case 0x97: {
                int i = op & 7;
                int t = r[AX];
                r[AX] = r[i];
                r[i] = t;
                return;
            }
            case 0x98: { // CBW
                int al = r[AX] & 0xFF;
                r[AX] = (al & 0x80) != 0 ? (al | 0xFF00) : al;
                return;
            }
            case 0x99: { // CWD
                r[DX] = (r[AX] & 0x8000) != 0 ? 0xFFFF : 0;
                return;
            }
            case 0x9A: { // CALL FAR
                int off = fetch16();
                int seg = fetch16();
                push(s[CS]);
                push(ip);
                ip = off;
                s[CS] = seg;
                return;
            }
            case 0x9B: return; // WAIT
            case 0x9C: push(flags & 0x0FFF); return; // PUSHF: bits 12-15 clear, as on an 80186
            case 0x9D: flags = (pop() & 0x0FD5) | 0x0002; return; // POPF
            case 0x9E: { // SAHF
                int ah = (r[AX] >> 8) & 0xFF;
                flags = (flags & ~0xD5) | (ah & 0xD5) | 0x0002;
                return;
            }
            case 0x9F: r[AX] = (r[AX] & 0x00FF) | ((flags & 0xFF) << 8); return; // LAHF
            case 0xA0: { int seg = segOverride >= 0 ? segOverride : DS; setReg8(0, rd8(seg, fetch16())); return; }
            case 0xA1: { int seg = segOverride >= 0 ? segOverride : DS; r[AX] = rd16(seg, fetch16()); return; }
            case 0xA2: { int seg = segOverride >= 0 ? segOverride : DS; wr8(seg, fetch16(), r[AX] & 0xFF); return; }
            case 0xA3: { int seg = segOverride >= 0 ? segOverride : DS; wr16(seg, fetch16(), r[AX]); return; }
            case 0xA4: case 0xA5: case 0xA6: case 0xA7:
            case 0xAA: case 0xAB: case 0xAC: case 0xAD: case 0xAE: case 0xAF:
                stringOp(op, rep);
                return;
            case 0xA8: { alu(4, r[AX] & 0xFF, fetch8(), 1); return; }
            case 0xA9: { alu(4, r[AX], fetch16(), 2); return; }
            case 0xB0: case 0xB1: case 0xB2: case 0xB3: case 0xB4: case 0xB5: case 0xB6: case 0xB7:
                setReg8(op & 7, fetch8());
                return;
            case 0xB8: case 0xB9: case 0xBA: case 0xBB: case 0xBC: case 0xBD: case 0xBE: case 0xBF:
                r[op & 7] = fetch16();
                return;
            case 0xC0: { // shift/rotate r/m8 by imm8 (80186)
                modrm();
                int cnt = fetch8();
                int v = shift(modReg, getRM8(), cnt, 1);
                setRM8(v);
                return;
            }
            case 0xC1: { // shift/rotate r/m16 by imm8 (80186)
                modrm();
                int cnt = fetch8();
                int v = shift(modReg, getRM16(), cnt, 2);
                setRM16(v);
                return;
            }
            case 0xC8: { // ENTER size, level (80186)
                int size = fetch16();
                int level = fetch8() & 0x1F;
                push(r[BP]);
                int frame = r[SP];
                for (int i = 1; i < level; i++) {
                    r[BP] = (r[BP] - 2) & 0xFFFF;
                    push(rd16(SS, r[BP]));
                }
                if (level > 0) push(frame);
                r[BP] = frame;
                r[SP] = (r[SP] - size) & 0xFFFF;
                return;
            }
            case 0xC9: { // LEAVE (80186)
                r[SP] = r[BP];
                r[BP] = pop();
                return;
            }
            case 0xC2: { int n = fetch16(); ip = pop(); r[SP] = (r[SP] + n) & 0xFFFF; return; }
            case 0xC3: { ip = pop(); return; }
            case 0xC4: case 0xC5: { // LES / LDS
                modrm();
                if (modRegOp) throw unsupported(op);
                int off = rd16(eaSeg, ea);
                int seg = rd16(eaSeg, (ea + 2) & 0xFFFF);
                r[modReg] = off;
                s[op == 0xC4 ? ES : DS] = seg;
                return;
            }
            case 0xC6: { modrm(); int imm = fetch8(); setRM8(imm); return; }
            case 0xC7: { modrm(); int imm = fetch16(); setRM16(imm); return; }
            case 0xCA: { int n = fetch16(); ip = pop(); s[CS] = pop(); r[SP] = (r[SP] + n) & 0xFFFF; return; }
            case 0xCB: { ip = pop(); s[CS] = pop(); return; }
            case 0xCC: interrupt(3); return;
            case 0xCD: interrupt(fetch8()); return;
            case 0xCE: if (flag(OF)) interrupt(4); return;
            case 0xCF: { // IRET
                ip = pop();
                s[CS] = pop();
                flags = (pop() & 0x0FFF) | 0x0002;
                return;
            }
            case 0xD0: { modrm(); int v = shift(modReg, getRM8(), 1, 1); setRM8(v); return; }
            case 0xD1: { modrm(); int v = shift(modReg, getRM16(), 1, 2); setRM16(v); return; }
            case 0xD2: { modrm(); int v = shift(modReg, getRM8(), r[CX] & 0xFF, 1); setRM8(v); return; }
            case 0xD3: { modrm(); int v = shift(modReg, getRM16(), r[CX] & 0xFF, 2); setRM16(v); return; }
            case 0xD4: { int base = fetch8(); aam(base); return; }
            case 0xD5: { int base = fetch8(); aad(base); return; }
            case 0xD6: setReg8(0, flag(CF) ? 0xFF : 0); return; // SALC
            case 0xD7: { // XLAT
                int seg = segOverride >= 0 ? segOverride : DS;
                setReg8(0, rd8(seg, (r[BX] + (r[AX] & 0xFF)) & 0xFFFF));
                return;
            }
            case 0xD8: case 0xD9: case 0xDA: case 0xDB: case 0xDC: case 0xDD: case 0xDE: case 0xDF:
                modrm(); // no 8087 installed: ESC operands are consumed and ignored
                return;
            case 0xE0: { // LOOPNZ
                int rel = sext8(fetch8());
                r[CX] = (r[CX] - 1) & 0xFFFF;
                if (r[CX] != 0 && !flag(ZF)) ip = (ip + rel) & 0xFFFF;
                return;
            }
            case 0xE1: { // LOOPZ
                int rel = sext8(fetch8());
                r[CX] = (r[CX] - 1) & 0xFFFF;
                if (r[CX] != 0 && flag(ZF)) ip = (ip + rel) & 0xFFFF;
                return;
            }
            case 0xE2: { // LOOP
                int rel = sext8(fetch8());
                r[CX] = (r[CX] - 1) & 0xFFFF;
                if (r[CX] != 0) ip = (ip + rel) & 0xFFFF;
                return;
            }
            case 0xE3: { // JCXZ
                int rel = sext8(fetch8());
                if (r[CX] == 0) ip = (ip + rel) & 0xFFFF;
                return;
            }
            case 0xE4: { int port = fetch8(); setReg8(0, m.in(port, 1)); return; }
            case 0xE5: { int port = fetch8(); r[AX] = m.in(port, 2); return; }
            case 0xE6: { int port = fetch8(); m.out(port, r[AX] & 0xFF, 1); return; }
            case 0xE7: { int port = fetch8(); m.out(port, r[AX], 2); return; }
            case 0xE8: { // CALL rel16
                int rel = fetch16();
                push(ip);
                ip = (ip + rel) & 0xFFFF;
                return;
            }
            case 0xE9: { int rel = fetch16(); ip = (ip + rel) & 0xFFFF; return; }
            case 0xEA: { int off = fetch16(); int seg = fetch16(); ip = off; s[CS] = seg; return; }
            case 0xEB: { int rel = sext8(fetch8()); ip = (ip + rel) & 0xFFFF; return; }
            case 0xEC: setReg8(0, m.in(r[DX], 1)); return;
            case 0xED: r[AX] = m.in(r[DX], 2); return;
            case 0xEE: m.out(r[DX], r[AX] & 0xFF, 1); return;
            case 0xEF: m.out(r[DX], r[AX], 2); return;
            case 0xF1: { // private BIOS hook (only meaningful inside a vector stub)
                int at = (ip - 1) & 0xFFFF;
                if (s[CS] == STUB_SEG && at >= STUB_BASE && at < STUB_BASE + 1024) {
                    int vec = (at - STUB_BASE) >> 2;
                    if (m.hook(vec)) {
                        ip = at;   // BIOS wants to block: run this hook again later
                        yield = true;
                    }
                }
                return;
            }
            case 0xF4: yield = true; return; // HLT: hand control back to the UI loop
            case 0xF5: setFlag(CF, !flag(CF)); return;
            case 0xF6: case 0xF7: group3(op == 0xF6 ? 1 : 2); return;
            case 0xF8: setFlag(CF, false); return;
            case 0xF9: setFlag(CF, true); return;
            case 0xFA: setFlag(IF, false); return;
            case 0xFB: setFlag(IF, true); return;
            case 0xFC: setFlag(DF, false); return;
            case 0xFD: setFlag(DF, true); return;
            case 0xFE: {
                modrm();
                if (modReg == 0) setRM8(incdec(getRM8(), 1, false));
                else if (modReg == 1) setRM8(incdec(getRM8(), 1, true));
                else throw unsupported(op);
                return;
            }
            case 0xFF: group5(); return;
            default:
                throw unsupported(op);
        }
    }

    private void group3(int size) {
        modrm();
        int aop = modReg;
        int mask = size == 1 ? 0xFF : 0xFFFF;
        switch (aop) {
            case 0:
            case 1: {
                int imm = size == 1 ? fetch8() : fetch16();
                alu(4, size == 1 ? getRM8() : getRM16(), imm, size);
                return;
            }
            case 2: {
                int v = size == 1 ? getRM8() : getRM16();
                v = ~v & mask;
                if (size == 1) setRM8(v); else setRM16(v);
                return;
            }
            case 3: {
                int v = size == 1 ? getRM8() : getRM16();
                int res = alu(5, 0, v, size);
                if (size == 1) setRM8(res); else setRM16(res);
                return;
            }
            case 4: mul(size, false); return;
            case 5: mul(size, true); return;
            case 6: div(size, false); return;
            default: div(size, true); return;
        }
    }

    private void mul(int size, boolean signed) {
        int v = size == 1 ? getRM8() : getRM16();
        if (size == 1) {
            int a = r[AX] & 0xFF;
            int res;
            if (signed) {
                res = (byte) a * (byte) v;
                r[AX] = res & 0xFFFF;
                setFlag(CF, res != (byte) res);
            } else {
                res = a * v;
                r[AX] = res & 0xFFFF;
                setFlag(CF, (res >> 8) != 0);
            }
            setFlag(OF, flag(CF));
        } else {
            long res;
            if (signed) {
                res = (long) (short) r[AX] * (long) (short) v;
                setFlag(CF, res != (short) res);
            } else {
                res = (long) r[AX] * (long) v;
                setFlag(CF, (res >>> 16) != 0);
            }
            r[AX] = (int) (res & 0xFFFF);
            r[DX] = (int) ((res >>> 16) & 0xFFFF);
            setFlag(OF, flag(CF));
        }
    }

    private void div(int size, boolean signed) {
        int v = size == 1 ? getRM8() : getRM16();
        if (size == 1) {
            if ((v & 0xFF) == 0) { interrupt(0); return; }
            if (!signed) {
                int n = r[AX] & 0xFFFF;
                int q = n / v, rem = n % v;
                if (q > 0xFF) { interrupt(0); return; }
                r[AX] = ((rem & 0xFF) << 8) | (q & 0xFF);
            } else {
                int n = (short) r[AX];
                int d = (byte) v;
                int q = n / d, rem = n % d;
                if (q < -128 || q > 127) { interrupt(0); return; }
                r[AX] = ((rem & 0xFF) << 8) | (q & 0xFF);
            }
        } else {
            if ((v & 0xFFFF) == 0) { interrupt(0); return; }
            if (!signed) {
                long n = ((long) r[DX] << 16) | r[AX];
                long q = n / v, rem = n % v;
                if (q > 0xFFFF) { interrupt(0); return; }
                r[AX] = (int) q;
                r[DX] = (int) rem;
            } else {
                long n = (((long) r[DX] << 16) | r[AX]) & 0xFFFFFFFFL;
                long nn = (int) n; // signed 32-bit dividend
                long d = (short) v;
                long q = nn / d, rem = nn % d;
                if (q < -32768 || q > 32767) { interrupt(0); return; }
                r[AX] = (int) (q & 0xFFFF);
                r[DX] = (int) (rem & 0xFFFF);
            }
        }
    }

    private void group5() {
        modrm();
        switch (modReg) {
            case 0: setRM16(incdec(getRM16(), 2, false)); return;
            case 1: setRM16(incdec(getRM16(), 2, true)); return;
            case 2: { // CALL near indirect
                int target = getRM16();
                push(ip);
                ip = target;
                return;
            }
            case 3: { // CALL far indirect
                if (modRegOp) throw unsupported(0xFF);
                int off = rd16(eaSeg, ea);
                int seg = rd16(eaSeg, (ea + 2) & 0xFFFF);
                push(s[CS]);
                push(ip);
                ip = off;
                s[CS] = seg;
                return;
            }
            case 4: ip = getRM16(); return; // JMP near indirect
            case 5: { // JMP far indirect
                if (modRegOp) throw unsupported(0xFF);
                int off = rd16(eaSeg, ea);
                int seg = rd16(eaSeg, (ea + 2) & 0xFFFF);
                ip = off;
                s[CS] = seg;
                return;
            }
            case 6: push(getRM16()); return;
            default: throw unsupported(0xFF);
        }
    }

    private void daa() {
        int al = r[AX] & 0xFF;
        boolean oldCF = flag(CF), oldAF = flag(AF);
        boolean cfNew = false;
        if ((al & 0x0F) > 9 || oldAF) {
            cfNew = oldCF || (al + 6) > 0xFF;
            al = (al + 6) & 0xFF;
            setFlag(AF, true);
        } else {
            setFlag(AF, false);
        }
        if (oldCF || (r[AX] & 0xFF) > 0x99) {
            al = (al + 0x60) & 0xFF;
            cfNew = true;
        }
        setReg8(0, al);
        setFlag(CF, cfNew);
        szp(al, 1);
    }

    private void das() {
        int al = r[AX] & 0xFF;
        int oldAL = al;
        boolean oldCF = flag(CF), oldAF = flag(AF);
        boolean cfNew = false;
        if ((al & 0x0F) > 9 || oldAF) {
            cfNew = oldCF || oldAL < 6;
            al = (al - 6) & 0xFF;
            setFlag(AF, true);
        } else {
            setFlag(AF, false);
        }
        if (oldAL > 0x99 || oldCF) {
            al = (al - 0x60) & 0xFF;
            cfNew = true;
        }
        setReg8(0, al);
        setFlag(CF, cfNew);
        szp(al, 1);
    }

    private void aaa() {
        int al = r[AX] & 0xFF;
        if ((al & 0x0F) > 9 || flag(AF)) {
            setReg8(0, al + 6);
            setReg8(4, reg8(4) + 1);
            setFlag(AF, true);
            setFlag(CF, true);
        } else {
            setFlag(AF, false);
            setFlag(CF, false);
        }
        setReg8(0, reg8(0) & 0x0F);
    }

    private void aas() {
        int al = r[AX] & 0xFF;
        if ((al & 0x0F) > 9 || flag(AF)) {
            setReg8(0, al - 6);
            setReg8(4, reg8(4) - 1);
            setFlag(AF, true);
            setFlag(CF, true);
        } else {
            setFlag(AF, false);
            setFlag(CF, false);
        }
        setReg8(0, reg8(0) & 0x0F);
    }

    private void aam(int base) {
        if (base == 0) { interrupt(0); return; }
        int al = r[AX] & 0xFF;
        setReg8(4, al / base);
        setReg8(0, al % base);
        szp(reg8(0), 1);
    }

    private void aad(int base) {
        int res = (reg8(4) * base + reg8(0)) & 0xFF;
        setReg8(0, res);
        setReg8(4, 0);
        szp(res, 1);
    }

    private RuntimeException unsupported(int op) {
        return new IllegalStateException(String.format("Unsupported opcode %02X at %04X:%04X", op, s[CS], (ip - 1) & 0xFFFF));
    }
}
