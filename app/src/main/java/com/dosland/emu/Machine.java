package com.dosland.emu;

/**
 * A PC: 1 MB of RAM, an 8086 CPU, a Java BIOS, and one floppy drive (A:).
 *
 * Boot: the BIOS loads the boot sector of the floppy to 0000:7C00 and jumps to it.
 * From there MS-DOS's own IO.SYS / MSDOS.SYS / COMMAND.COM run unchanged, calling
 * the BIOS services implemented in {@link Bios}.
 */
public final class Machine {

    public static final int RAM_SIZE = 1 << 20;
    static final int SECTOR = 512;

    public final byte[] mem = new byte[RAM_SIZE];
    /** The 8259 interrupt controller and the two 8237 DMA controllers. */
    final Pic pic = new Pic();
    final Dma dma = new Dma();
    /** Sound Blaster 16 at 220h, playing through DMA 1 and IRQ 5. */
    public final SoundBlaster sb = new SoundBlaster(mem, dma);
    /** The mouse driver (INT 33h) and the mouse, moved by the touch screen. */
    public final Mouse mouse = new Mouse();
    /** The virtual network card (IRQ 3), and the gateway it talks to on the host. */
    public final NetCard net = new NetCard();
    /** VGA palette: 256 entries of 6-bit red, green, blue (3 values each), changed through ports 3C8h/3C9h. */
    private final int[] dacRaw = new int[768];
    private int dacWriteIndex;
    private int dacReadIndex;
    private int dacComponent;
    final Cpu cpu;
    final Bios bios;
    Xms xms;
    final DiskImage floppy;
    /** The hard disk C: (BIOS drive 0x80), or null if there is none. */
    final DiskImage hard;
    /** The second hard disk D: (BIOS drive 0x81), or null if there is none. */
    final DiskImage hard2;

    /** Hard disk geometry reported to DOS: 16 heads, 63 sectors per track. */
    static final int HD_HEADS = 16;
    static final int HD_SPT = 63;

    /** The PC timer ticks 18.2065 times a second (IRQ0 in real hardware). */
    private static final long TICK_NANOS = 54_925_400L;

    private long pitCounter = 0xFFFF;
    // PC speaker: PIT channel 2 sets the pitch, port 61h bit 0 gates the timer and bit 1 turns
    // the speaker on. QBasic's BEEP and SOUND program these directly.
    private int pitCtrl;             // last control word for channel 2
    private int pitLoadLow = -1;     // low byte of a reload value waiting for its high byte
    private int pitReload = 0;       // current reload value (0 means 65536)
    private int pit0LoadLow = -1;    // channel 0 (IRQ 0 timer) reload, low byte waiting for high
    private long irqNanos = TICK_NANOS;   // IRQ 0 period: channel 0's reload divided by 1193182 Hz
    private long nextIrqAt;
    private boolean speakerGate;
    private boolean speakerData;
    private long nextTickAt;
    private int refreshToggle;
    private String fatal;

    /** A machine with only the floppy (A:). */
    public Machine(byte[] floppyImage) {
        this(DiskImage.ofBytes(floppyImage), null);
    }

    /**
     * A machine with a floppy (A:) and an optional hard disk (C:). If there is a hard
     * disk, the BIOS boots from its active partition; otherwise from the floppy.
     */
    public Machine(byte[] floppyImage, byte[] hardDiskImage) {
        this(DiskImage.ofBytes(floppyImage), hardDiskImage == null ? null : DiskImage.ofBytes(hardDiskImage));
    }

    /** The disks are used as they are: file-backed disks keep every write. */
    public Machine(DiskImage floppyDisk, DiskImage hardDisk) {
        this(floppyDisk, hardDisk, null);
    }

    /** A machine with a floppy (A:) and up to two hard disks (C: and D:). */
    public Machine(DiskImage floppyDisk, DiskImage hardDisk, DiskImage secondHardDisk) {
        this.floppy = floppyDisk;
        this.hard = hardDisk;
        this.hard2 = secondHardDisk;
        this.cpu = new Cpu(this);
        this.bios = new Bios(this);
        reset();
    }

    /**
     * Loads the boot sector of the boot drive to 0000:7C00 and returns its BIOS number
     * (0x80 for the hard disk, 0 for the floppy). Returns -1 if the disk has no bootable
     * partition, so the caller can report it.
     */
    int loadBootSector() {
        if (hard != null) {
            int part = activePartitionLba(hard);
            if (part < 0) return -1;
            if (!readSector(hard, part, 0x7C00)) return -1;
            return 0x80;
        }
        if (!readSector(floppy, 0, 0x7C00)) return -1;
        return 0;
    }

    /** LBA of the active partition's boot sector, or -1 if the MBR has none. */
    private int activePartitionLba(DiskImage disk) {
        byte[] mbr = new byte[SECTOR];
        if (!disk.read(0, mbr, SECTOR)) return -1;
        if ((mbr[510] & 0xFF) != 0x55 || (mbr[511] & 0xFF) != 0xAA) return -1;
        for (int e = 0x1BE; e <= 0x1EE; e += 16) {
            if ((mbr[e] & 0x80) != 0 && mbr[e + 4] != 0) {
                return readLe32(mbr, e + 8);
            }
        }
        return -1;
    }

    /** Copies one disk sector into RAM at the given linear address. */
    private boolean readSector(DiskImage disk, int lba, int addr) {
        byte[] buf = new byte[SECTOR];
        if (!disk.read((long) lba * SECTOR, buf, SECTOR)) return false;
        System.arraycopy(buf, 0, mem, addr, SECTOR);
        return true;
    }

    private static int readLe32(byte[] b, int off) {
        return (b[off] & 0xFF) | (b[off + 1] & 0xFF) << 8 | (b[off + 2] & 0xFF) << 16 | (b[off + 3] & 0xFF) << 24;
    }

    /** Cold boot: vectors, BIOS data area, text screen, then the boot sector. */
    public synchronized void reset() {
        fatal = null;
        timerPending = 0;
        speakerGate = false;
        speakerData = false;
        pitLoadLow = -1;
        pit0LoadLow = -1;
        setIrqRate(0);
        updateSpeaker();
        pic.reset();
        dma.reset();
        sb.reset();
        net.reset();
        initPalette();
        java.util.Arrays.fill(mem, (byte) 0);

        // Interrupt vector table: every vector points at its stub in ROM (F000:0100+4n).
        for (int n = 0; n < 256; n++) {
            int off = Cpu.STUB_BASE + n * 4;
            int base = n * 4;
            mem[base] = (byte) off;
            mem[base + 1] = (byte) (off >> 8);
            mem[base + 2] = (byte) Cpu.STUB_SEG;
            mem[base + 3] = (byte) (Cpu.STUB_SEG >> 8);
            int stub = (Cpu.STUB_SEG << 4) + off;
            mem[stub] = (byte) 0xF1;   // hook opcode
            mem[stub + 1] = (byte) (n == Xms.VECTOR ? 0xCB : 0xCF); // XMS entry returns far; others IRET
            mem[stub + 2] = (byte) 0x90;
            mem[stub + 3] = (byte) 0x90;
        }

        xms = new Xms(this);        // extended memory starts empty on every boot
        bios.initDataArea();
        bios.clearScreen();
        nextTickAt = System.nanoTime() + TICK_NANOS;
        nextIrqAt = nextTickAt;

        // Boot sector of the hard disk (C:) if there is one, else the floppy (A:).
        int drive = loadBootSector();
        cpu.s[Cpu.CS] = 0;
        cpu.s[Cpu.DS] = 0;
        cpu.s[Cpu.ES] = 0;
        cpu.s[Cpu.SS] = 0;
        cpu.r[Cpu.SP] = 0x7C00;
        cpu.r[Cpu.DX] = drive < 0 ? 0 : drive;   // DL = boot drive
        cpu.flags = 0x0202;                       // IF set, reserved bit 1
        cpu.ip = 0x7C00;
        if (drive < 0) {
            // Like a real BIOS with nothing bootable: stop here with a message.
            fatal = "No operating system found on drive C:";
        }
    }

    /** Runs up to maxSteps instructions, or until the BIOS hands control back. */
    public synchronized void run(int maxSteps) {
        if (fatal != null) return;
        advanceTimer();
        cpu.yield = false;
        boolean irqWaiting = (sb.irqLine() || net.irqLine()) && (cpu.flags & Cpu.IF) != 0;
        if (bios.isBlocked() && !irqWaiting) return;
        try {
            for (int i = 0; i < maxSteps && !cpu.yield; i++) {
                // The timer is checked inside the loop: at 582 Hz (QBasic's sound timer)
                // a whole slice can contain several ticks.
                if ((i & 127) == 0) advanceTimer();
                deliverIrq();
                cpu.step();
            }
        } catch (RuntimeException e) {
            fatal = e.getMessage();
        }
    }

    /** True while a program waits for a key (INT 16h with an empty buffer). */
    public boolean waitingForInput() {
        return bios.isBlocked();
    }

    /**
     * Advances the BIOS tick counter (0040:006C) in real time. DOS's startup wait and
     * its delays count these ticks; with no timer interrupt they would never end.
     */
    private void advanceTimer() {
        long now = System.nanoTime();
        while (now >= nextTickAt) {
            nextTickAt += TICK_NANOS;
            bios.tick();              // the BIOS clock always counts at 18.2 Hz
        }
        while (now >= nextIrqAt) {
            nextIrqAt += irqNanos;
            if (timerPending < 64) timerPending++;   // IRQ 0 fires at the rate channel 0 is programmed for; ticks queue up while masked
        }
    }

    /**
     * Sets the IRQ 0 rate from a PIT channel 0 reload value (0 means 65536, the BIOS rate).
     * QBasic reprograms channel 0 to run its sound timer about 32 times faster than the
     * clock, so sound durations only come out right when this follows the port writes.
     */
    private void setIrqRate(int reload) {
        int divisor = reload == 0 ? 65536 : Math.max(reload, 100);   // clamp absurd rates
        irqNanos = divisor * 1_000_000_000L / 1_193_182L;
        nextIrqAt = System.nanoTime() + irqNanos;
    }

    /** Non-null if the emulated CPU hit something it cannot run. */
    public String fatalError() {
        return fatal;
    }

    /** Releases the disk files. The machine must not be used afterwards. */
    public void close() {
        floppy.close();
        if (hard != null) hard.close();
        if (hard2 != null) hard2.close();
        net.close();
    }

    /** Stops the machine with a message, as an unrecoverable boot or BIOS failure. */
    void halt(String msg) {
        fatal = msg;
    }

    /** Called from the vector stub hook. Returns true if the BIOS must block (retry later). */
    boolean hook(int vec) {
        return bios.service(vec);
    }

    public void pushPasteKey(int ascii, int scan) {
        bios.pushPasteKey(ascii, scan);
    }

    public void pushKey(int ascii, int scan) {
        bios.pushKey(ascii, scan);
    }

    /** Keyboard shift flags seen by DOS (bit 2 Ctrl, bit 3 Alt, bits 0-1 Shift). */
    public void setShiftFlags(int flags) {
        bios.setShiftFlags(flags);
    }

    /** Moves the mouse: position in screen units (see mouseWidth), and the buttons held (bit 0 left). */
    public void setMouse(int x, int y, int buttons) {
        mouse.host(x, y, buttons);
    }

    /** Width of the screen in mouse units: 320 for graphics mode 13h and 40-column text, else 640. */
    public int mouseWidth() {
        if (videoMode() == 0x13) return 320;
        return textMode() && columns() <= 40 ? 320 : 640;
    }

    public int mouseHeight() {
        return 200;
    }

    /** True once a program has called the mouse driver. */
    public boolean mouseUsed() {
        return mouse.used();
    }

    /** True while the program has the mouse cursor shown. */
    public boolean mouseVisible() {
        return mouse.visible();
    }

    public int mouseX() {
        return mouse.x();
    }

    public int mouseY() {
        return mouse.y();
    }

    /** Sets one palette register (6-bit red, green and blue), as INT 10h AH=10h does. */
    synchronized void setDac(int index, int r, int g, int b) {
        int i = (index & 0xFF) * 3;
        dacRaw[i] = r & 0x3F;
        dacRaw[i + 1] = g & 0x3F;
        dacRaw[i + 2] = b & 0x3F;
    }

    /** One component (0 red, 1 green, 2 blue, 6-bit) of a palette register. */
    synchronized int dacValue(int index, int component) {
        return dacRaw[(index & 0xFF) * 3 + component];
    }

    /** Default VGA palette: the 16 CGA colours, a grey ramp, then a 6x6x6 colour cube. */
    private void initPalette() {
        int[] cga = {
            0x00, 0x00, 0x00,  0x00, 0x00, 0x2A,  0x00, 0x2A, 0x00,  0x00, 0x2A, 0x2A,
            0x2A, 0x00, 0x00,  0x2A, 0x00, 0x2A,  0x2A, 0x15, 0x00,  0x2A, 0x2A, 0x2A,
            0x15, 0x15, 0x15,  0x15, 0x15, 0x3F,  0x15, 0x3F, 0x15,  0x15, 0x3F, 0x3F,
            0x3F, 0x15, 0x15,  0x3F, 0x15, 0x3F,  0x3F, 0x3F, 0x15,  0x3F, 0x3F, 0x3F,
        };
        System.arraycopy(cga, 0, dacRaw, 0, cga.length);
        for (int i = 16; i < 32; i++) {          // grey ramp
            int g = (i - 16) * 63 / 15;
            dacRaw[i * 3] = g;
            dacRaw[i * 3 + 1] = g;
            dacRaw[i * 3 + 2] = g;
        }
        for (int j = 0; j < 216; j++) {          // 6x6x6 colour cube
            int i = 32 + j;
            dacRaw[i * 3] = (j / 36) * 63 / 5;
            dacRaw[i * 3 + 1] = ((j / 6) % 6) * 63 / 5;
            dacRaw[i * 3 + 2] = (j % 6) * 63 / 5;
        }
        for (int i = 248; i < 256; i++) {        // greys to finish
            int g = (i - 248) * 63 / 7;
            dacRaw[i * 3] = g;
            dacRaw[i * 3 + 1] = g;
            dacRaw[i * 3 + 2] = g;
        }
        dacWriteIndex = 0;
        dacReadIndex = 0;
        dacComponent = 0;
    }

    /**
     * Fills argb (64000 entries) with the mode 13h picture as ARGB pixels, 320 by 200.
     * Called by the screen while the emulator is in mode 13h.
     */
    public synchronized void renderMode13(int[] argb) {
        for (int i = 0; i < 64000; i++) {
            int idx = mem[0xA0000 + i] & 0xFF;
            int r = dacRaw[idx * 3] * 255 / 63;
            int g = dacRaw[idx * 3 + 1] * 255 / 63;
            int b = dacRaw[idx * 3 + 2] * 255 / 63;
            argb[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }
    // ---- I/O ports (only the handful that DOS and its boot code poll) -----

    int in(int port, int size) {
        if (Dma.handles(port)) return dma.in(port);
        if (port >= SoundBlaster.BASE && port < SoundBlaster.BASE + 0x10) return sb.in(port - SoundBlaster.BASE);
        int v;
        switch (port) {
            case 0x20: v = pic.readCommand(); break;
            case 0x21: v = pic.readMask(); break;
            case 0x40: case 0x41: case 0x42: // PIT channels: a counter that keeps moving
                pitCounter = (pitCounter - 7) & 0xFFFF;
                v = (int) pitCounter;
                break;
            case 0x43:
                v = 0;
                break;
            case 0x60: v = 0; break;                 // keyboard data
            case 0x61: v = (refreshToggle ^= 0x10) & 0x10; break; // system ctrl B: refresh bit toggles
            case 0x64: v = 0x14; break;              // keyboard status: idle, self-test passed
            case 0x3C9:                              // palette data, read back
                v = dacRaw[dacReadIndex * 3 + dacComponent] & 0x3F;
                if (++dacComponent == 3) {
                    dacComponent = 0;
                    dacReadIndex = (dacReadIndex + 1) & 0xFF;
                }
                break;
            case 0x3DA: v = (refreshToggle ^= 0x09) & 0x09; break; // VGA status: retrace toggles
            case 0x70: case 0x71: v = 0; break;      // CMOS / RTC (not used)
            default: v = size == 1 ? 0xFF : 0xFFFF; break;   // nothing else is present
        }
        return v;
    }

    void out(int port, int v, int size) {
        if (Dma.handles(port)) {
            dma.out(port, v);
            return;
        }
        if (port >= SoundBlaster.BASE && port < SoundBlaster.BASE + 0x10) {
            sb.out(port - SoundBlaster.BASE, v);
            return;
        }
        switch (port) {
            case 0x20: pic.writeCommand(v & 0xFF); break;
            case 0x21: pic.writeMask(v); break;
            case 0x3C7:                              // palette: index to read from
                dacReadIndex = v & 0xFF;
                dacComponent = 0;
                break;
            case 0x3C8:                              // palette: index to write to
                dacWriteIndex = v & 0xFF;
                dacComponent = 0;
                break;
            case 0x3C9:                              // palette: red, green, blue, 6 bits each
                dacRaw[dacWriteIndex * 3 + dacComponent] = v & 0x3F;
                if (++dacComponent == 3) {
                    dacComponent = 0;
                    dacWriteIndex = (dacWriteIndex + 1) & 0xFF;
                }
                break;
            case 0x40:                               // PIT channel 0 reload value (IRQ 0), low then high
                if (pit0LoadLow < 0) {
                    pit0LoadLow = v & 0xFF;
                } else {
                    setIrqRate(pit0LoadLow | ((v & 0xFF) << 8));
                    pit0LoadLow = -1;
                }
                break;
            case 0x43:                               // PIT control word
                if ((v >> 6) == 0) pit0LoadLow = -1; // channel 0 reload starts over
                if ((v >> 6) == 2) {                 // channel 2 only: the speaker's timer
                    pitCtrl = v & 0xFF;
                    pitLoadLow = -1;
                }
                break;
            case 0x42:                               // PIT channel 2 reload value, low then high
                if (pitLoadLow < 0) {
                    pitLoadLow = v & 0xFF;
                } else {
                    pitReload = pitLoadLow | ((v & 0xFF) << 8);
                    pitLoadLow = -1;
                    updateSpeaker();
                }
                break;
            case 0x61:                               // system control port B: speaker and timer gate
                speakerGate = (v & 0x01) != 0;
                speakerData = (v & 0x02) != 0;
                updateSpeaker();
                break;
            default: break;   // other devices need no programming for DOS to run
        }
    }

    /** Sends the speaker's pitch to the sound card's output while the speaker is on. */
    private void updateSpeaker() {
        boolean on = speakerGate && speakerData;
        int divisor = pitReload == 0 ? 65536 : pitReload;
        sb.setSpeaker(on, 1193182.0 / divisor);
    }

    /**
     * Delivers a hardware interrupt when the PIC has one due and the CPU allows it (IF set).
     * Runs before every instruction, so a program that waits with HLT gets its IRQ at once.
     */
    private void deliverIrq() {
        pic.setLine(0, timerPending > 0);
        pic.setLine(5, sb.irqLine());
        pic.setLine(NetCard.IRQ, net.irqLine());
        if ((cpu.flags & Cpu.IF) == 0) return;
        int vec = pic.acknowledge();
        if (vec == 8 && timerPending > 0) timerPending--;   // one tick is taken; the rest wait in the PIC
        if (vec >= 0) cpu.interrupt(vec);
    }

    /** Timer ticks (IRQ 0) waiting to be delivered. Counted, so none are lost while interrupts are off. */
    private int timerPending;

    // ---- text screen helpers for the UI ------------------------------------

    /** Current text grid size (80x25 in text modes). */
    public int columns() {
        int c = (mem[0x44A] & 0xFF) | ((mem[0x44B] & 0xFF) << 8);
        return (c >= 20 && c <= 132) ? c : 80;
    }

    public int rows() {
        int r = (mem[0x484] & 0xFF) + 1;
        return (r >= 10 && r <= 60) ? r : 25;
    }

    public int videoMode() {
        return mem[0x449] & 0xFF;
    }

    public boolean textMode() {
        int m = videoMode();
        return m <= 3 || m == 7;
    }

    /**
     * True when the cursor line, up to the cursor, is a DOS command prompt such as C:\>.
     * A paste at the prompt is one command line; anywhere else (the QBasic editor) it keeps its line breaks.
     */
    public boolean atDosPrompt() {
        if (!textMode()) return false;
        int row = cursorRow();
        int cols = columns();
        if (row >= rows()) return false;
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < cursorCol() && c < cols; c++) sb.append((char) textChar(row * cols + c));
        return sb.toString().matches("[A-Za-z]:\\\\.*>.*");
    }

    public int cursorRow() {
        return mem[0x451] & 0xFF;
    }

    public int cursorCol() {
        return mem[0x450] & 0xFF;
    }

    /** VGA text memory at B800:0000, character/attribute pairs. */
    public int textChar(int index) {
        return mem[0xB8000 + index * 2] & 0xFF;
    }

    public int textAttr(int index) {
        return mem[0xB8000 + index * 2 + 1] & 0xFF;
    }
}
