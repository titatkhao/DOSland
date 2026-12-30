package com.dosland.emu;

/**
 * The two 8237 DMA controllers of a PC: channels 0-3 (8-bit) and 4-7 (16-bit, channel 4 is
 * the cascade). Keeps each channel's address, page, mode and mask. The devices that use a
 * channel (the Sound Blaster) read the memory themselves.
 */
final class Dma {

    private final int[] addr = new int[8];
    private final int[] count = new int[8];
    private final int[] page = new int[8];
    private final int[] mode = new int[8];
    private final boolean[] masked = new boolean[8];
    private boolean ff8;   // flip-flop of the 8-bit controller: false = low byte next
    private boolean ff16;  // flip-flop of the 16-bit controller

    /** Page register ports (80h-8Fh), by low nibble. */
    private static final int[] PAGE_CHANNEL = {
        -1, 2, 3, 1, 4, -1, -1, 0,      // 80h-87h: 81h = ch 2, 82h = ch 3, 83h = ch 1, 87h = ch 0
        4, 6, 7, 5, -1, -1, -1, -1,     // 88h-8Fh: 89h = ch 6, 8Ah = ch 7, 8Bh = ch 5
    };

    Dma() {
        reset();
    }

    void reset() {
        java.util.Arrays.fill(addr, 0);
        java.util.Arrays.fill(count, 0);
        java.util.Arrays.fill(page, 0);
        java.util.Arrays.fill(mode, 0);
        java.util.Arrays.fill(masked, true);
        ff8 = false;
        ff16 = false;
    }

    /** True for the ports of the two DMA controllers and their page registers. */
    static boolean handles(int port) {
        return port <= 0x0F || (port >= 0x80 && port <= 0x8F) || (port >= 0xC0 && port <= 0xDF);
    }

    /** Physical address of the next byte of channel ch. */
    int address(int ch) {
        if (ch < 4) return ((page[ch] & 0xFF) << 16) | (addr[ch] & 0xFFFF);
        return ((page[ch] & 0xFE) << 16) | ((addr[ch] & 0xFFFF) << 1);   // 16-bit channels count words
    }

    boolean masked(int ch) {
        return masked[ch];
    }

    int in(int port) {
        if (port >= 0xC0) {
            if (port <= 0xCF) return wordIn(port, true);
            return 0;
        }
        if (port < 0x08) return wordIn(port, false);
        return 0;
    }

    void out(int port, int v) {
        v &= 0xFF;
        if (port >= 0xC0) {
            out16(port, v);
            return;
        }
        if (port < 0x08) {
            int ch = port >> 1;
            if ((port & 1) == 0) wordOut(addr, ch, v, false);
            else wordOut(count, ch, v, false);
            return;
        }
        if (port >= 0x80 && port <= 0x8F) {
            int ch = PAGE_CHANNEL[port & 0x0F];
            if (ch >= 0) page[ch] = v;
            return;
        }
        switch (port) {
            case 0x0A:                       // single channel mask
                masked[v & 3] = (v & 4) != 0;
                break;
            case 0x0B:                       // mode
                mode[v & 3] = v;
                break;
            case 0x0C:                       // clear flip-flop
                ff8 = false;
                break;
            case 0x0D:                       // master clear
                ff8 = false;
                for (int ch = 0; ch < 4; ch++) masked[ch] = true;
                break;
            case 0x0E:                       // clear mask register
                for (int ch = 0; ch < 4; ch++) masked[ch] = false;
                break;
            case 0x0F:                       // write all mask bits
                for (int ch = 0; ch < 4; ch++) masked[ch] = ((v >> ch) & 1) != 0;
                break;
            default:
                break;
        }
    }

    private void out16(int port, int v) {
        if (port <= 0xCF) {
            int off = port - 0xC0;
            int ch = 4 + (off >> 2);
            if ((off & 2) == 0) wordOut(addr, ch, v, true);
            else wordOut(count, ch, v, true);
            return;
        }
        switch (port) {
            case 0xD4:                       // single channel mask
                masked[4 + (v & 3)] = (v & 4) != 0;
                break;
            case 0xD6:                       // mode
                mode[4 + (v & 3)] = v;
                break;
            case 0xD8:                       // clear flip-flop
                ff16 = false;
                break;
            case 0xDA:                       // master clear
                ff16 = false;
                for (int ch = 4; ch < 8; ch++) masked[ch] = true;
                break;
            case 0xDC:                       // clear mask register
                for (int ch = 4; ch < 8; ch++) masked[ch] = false;
                break;
            case 0xDE:                       // write all mask bits
                for (int ch = 4; ch < 8; ch++) masked[ch] = ((v >> (ch - 4)) & 1) != 0;
                break;
            default:
                break;
        }
    }

    private int wordIn(int port, boolean is16) {
        int ch;
        boolean isCount;
        if (is16) {
            ch = 4 + ((port - 0xC0) >> 2);
            isCount = ((port - 0xC0) & 2) != 0;
        } else {
            ch = port >> 1;
            isCount = (port & 1) != 0;
        }
        int[] reg = isCount ? count : addr;
        boolean hi = is16 ? ff16 : ff8;
        if (is16) ff16 = !ff16; else ff8 = !ff8;
        return hi ? (reg[ch] >> 8) & 0xFF : reg[ch] & 0xFF;
    }

    private void wordOut(int[] reg, int ch, int v, boolean is16) {
        boolean hi = is16 ? ff16 : ff8;
        if (is16) ff16 = !ff16; else ff8 = !ff8;
        reg[ch] = hi ? ((reg[ch] & 0x00FF) | (v << 8)) & 0xFFFF : ((reg[ch] & 0xFF00) | v) & 0xFFFF;
    }
}
