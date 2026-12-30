package com.dosland.emu;

/**
 * The master 8259 interrupt controller. Only the 8 IRQ lines of the first controller are
 * modelled, with the fixed priority of a PC: IRQ 0 is highest, IRQ 7 lowest. Line n arrives
 * at interrupt vector 08h + n.
 */
final class Pic {

    private int irr;   // lines that are high (requested)
    private int imr;   // lines masked by the program (port 21h)
    private int isr;   // lines being served, until end of interrupt (port 20h)

    void reset() {
        irr = 0;
        imr = 0;
        isr = 0;
    }

    /** Sets a line high or low. A device keeps its line high until its request is acknowledged. */
    void setLine(int line, boolean high) {
        int bit = 1 << line;
        irr = high ? (irr | bit) : (irr & ~bit);
    }

    int readCommand() {
        return irr;
    }

    int readMask() {
        return imr;
    }

    /** Port 20h write. 20h is a non-specific end of interrupt: it clears the highest-priority line in service. */
    void writeCommand(int v) {
        if (v == 0x20) {
            int low = isr & -isr;
            isr &= ~low;
        }
    }

    void writeMask(int v) {
        imr = v & 0xFF;
    }

    /** Takes the next interrupt to deliver (its vector number), or -1 if none is due. */
    int acknowledge() {
        int ready = irr & ~imr & ~isr & 0xFF;
        if (ready == 0) return -1;
        int low = ready & -ready;
        isr |= low;
        return 8 + Integer.numberOfTrailingZeros(low);
    }
}
