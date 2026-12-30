package com.dosland.emu;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Sound Blaster 16 at the default base port 220h, with DSP version 4.05, its mixer, DMA
 * playback (8-bit and 16-bit, mono and stereo, single-cycle and auto-init) and IRQ.
 * Wiring, as in the default BLASTER setting "A220 I5 D1 H5": IRQ 5, 8-bit DMA channel 1,
 * 16-bit DMA channel 5.
 *
 * Not included: FM synthesis (the OPL chip at 388h), recording, MIDI and the speaker relay.
 * Port 388h reads as empty, so programs that look for FM music find none and skip it.
 */
public final class SoundBlaster {

    /** Port base (220h) and the offsets used inside it. */
    public static final int BASE = 0x220;

    /** Rate of the stereo samples that fill() produces. */
    public static final int OUT_RATE = 44100;

    static final int DMA8 = 1;
    static final int DMA16 = 5;

    private static final int MIN_RATE = 4000;
    private static final int MAX_RATE = 44100;

    private final byte[] mem;
    private final Dma dma;

    // DSP command interface
    private final ArrayDeque<Integer> queue = new ArrayDeque<>();   // bytes the DSP sends to the program
    private int cmd = -1;                                           // command waiting for parameters
    private final int[] params = new int[3];
    private int nparams;
    private boolean resetPending;
    private int testReg;
    private boolean speakerOn;
    private int rate = 11025;
    private int blockSamples = 4096;                                // block size set by command 48h

    // mixer
    private final int[] mixer = new int[256];
    private int mixerIndex;

    // playback
    private boolean active;
    private boolean paused;
    private boolean autoInit;
    private boolean bits16;
    private boolean stereo;
    private boolean signed;
    private int pos;          // physical address of the next sample
    private int start;        // where auto-init blocks start again
    private int remaining;    // bytes left in the current block
    private int blockBytes;
    private double lastL;     // the sample currently held by the output
    private double lastR;
    private double acc;       // resampling accumulator
    private int holdFrames;   // output frames the last sample is still held after a block ends

    // interrupts: set by the playback thread, read by the CPU thread
    private volatile boolean irq8;
    private volatile boolean irq16;

    // BIOS bell
    private int beepHz;
    private int beepLeft;
    private double beepPhase;
    private boolean spkOn;
    private double spkHz;
    private double spkPhase;

    /** The PC speaker's tone (from PIT channel 2 and port 61h), mixed into the output. */
    public synchronized void setSpeaker(boolean on, double hz) {
        spkOn = on && hz > 20 && hz < 20000;
        spkHz = hz;
    }

    public SoundBlaster(byte[] mem, Dma dma) {
        this.mem = mem;
        this.dma = dma;
        resetMixer();
        reset();
    }

    /** DSP reset (not the mixer, which keeps its settings, as on the real card). */
    public synchronized void reset() {
        queue.clear();
        cmd = -1;
        nparams = 0;
        resetPending = false;
        testReg = 0;
        speakerOn = false;
        rate = 11025;
        blockSamples = 4096;
        active = false;
        paused = false;
        autoInit = false;
        bits16 = false;
        stereo = false;
        signed = false;
        lastL = 0;
        lastR = 0;
        acc = 0;
        holdFrames = 0;
        irq8 = false;
        irq16 = false;
        beepLeft = 0;
    }

    private void resetMixer() {
        Arrays.fill(mixer, 0);
        mixer[0x22] = 0xEE;     // master volume (older register)
        mixer[0x04] = 0xCC;     // voice volume (older register)
        mixer[0x30] = 0xF8;     // master volume, left
        mixer[0x31] = 0xF8;     // master volume, right
        mixer[0x32] = 0xF8;     // voice volume, left
        mixer[0x33] = 0xF8;     // voice volume, right
        mixer[0x80] = 0x02;     // IRQ 5
        mixer[0x81] = 0x22;     // DMA 1 and DMA 5
    }

    /** True while an interrupt is requested. The PIC keeps line 5 high until the program acknowledges it. */
    boolean irqLine() {
        return irq8 || irq16;
    }

    /** Reads port 220h + off. */
    public synchronized int in(int off) {
        switch (off) {
            case 0x04:
                return mixerIndex;
            case 0x05:
                if (mixerIndex == 0x82) return (irq8 ? 1 : 0) | (irq16 ? 2 : 0);
                return mixer[mixerIndex];
            case 0x0A:                          // read data
                return queue.isEmpty() ? 0xFF : queue.pollFirst();
            case 0x0C:                          // write buffer: bit 7 set when busy; never busy here
                return 0x00;
            case 0x0E:                          // read status: bit 7 = data ready; reading acknowledges 8-bit IRQ
                irq8 = false;
                return queue.isEmpty() ? 0x00 : 0x80;
            case 0x0F:                          // acknowledges 16-bit IRQ
                irq16 = false;
                return 0xFF;
            default:
                return 0xFF;
        }
    }

    /** Writes port 220h + off. */
    public synchronized void out(int off, int v) {
        v &= 0xFF;
        switch (off) {
            case 0x04:
                mixerIndex = v;
                break;
            case 0x05:
                if (mixerIndex == 0) resetMixer();
                else mixer[mixerIndex] = v;
                break;
            case 0x06:                          // reset: write 1, then 0
                if (v == 1) {
                    resetPending = true;
                } else if (v == 0 && resetPending) {
                    resetPending = false;
                    reset();
                    queue.add(0xAA);
                }
                break;
            case 0x0C:
                write(v);
                break;
            default:
                break;
        }
    }

    private void write(int v) {
        if (cmd < 0) {
            cmd = v;
            nparams = 0;
            if (paramCount(cmd) == 0) execute();
            return;
        }
        params[nparams++] = v;
        if (nparams == paramCount(cmd)) execute();
    }

    private static int paramCount(int c) {
        if (c >= 0xB0 && c <= 0xCF) return 3;       // mode, length low, length high
        switch (c) {
            case 0x10: case 0x40: case 0xE0: case 0xE2: case 0xE4:
                return 1;
            case 0x14: case 0x41: case 0x42: case 0x48:
                return 2;
            default:
                return 0;
        }
    }

    private void execute() {
        int c = cmd;
        cmd = -1;
        if (c >= 0xB0 && c <= 0xCF) {
            // 16-bit (B0-BF) or 8-bit (C0-CF) DMA playback; bit 2 = auto-init
            int mode = params[0];
            bits16 = c < 0xC0;
            stereo = (mode & 0x20) != 0;
            signed = (mode & 0x10) != 0;
            int samples = (params[1] | (params[2] << 8)) + 1;
            startPlayback((c & 4) != 0, samples);
            return;
        }
        switch (c) {
            case 0x10:                          // direct 8-bit sample
                if (!active) {
                    lastL = (params[0] - 128) / 128.0;
                    lastR = lastL;
                }
                break;
            case 0x14:                          // 8-bit single-cycle playback
                setMono8();
                startPlayback(false, (params[0] | (params[1] << 8)) + 1);
                break;
            case 0x1C:                          // 8-bit auto-init playback
            case 0x90:                          // 8-bit auto-init, high speed
                setMono8();
                startPlayback(true, blockSamples);
                break;
            case 0x91:                          // 8-bit single-cycle, high speed
                setMono8();
                startPlayback(false, blockSamples);
                break;
            case 0x40:                          // time constant: rate = 1000000 / (256 - tc)
                setRate(1000000 / (256 - params[0]));
                break;
            case 0x41:                          // sample rate, high byte first
                setRate((params[0] << 8) | params[1]);
                break;
            case 0x42:
                break;                          // input rate: no recording
            case 0x48:                          // block size for auto-init
                blockSamples = (params[0] | (params[1] << 8)) + 1;
                break;
            case 0xD0:                          // pause
                paused = true;
                break;
            case 0xD4:                          // continue
                paused = false;
                break;
            case 0xDA:                          // exit auto-init after the current block
                autoInit = false;
                break;
            case 0xD1:
                speakerOn = true;
                break;
            case 0xD3:
                speakerOn = false;
                break;
            case 0xD8:                          // speaker status
                queue.add(speakerOn ? 0xFF : 0x00);
                break;
            case 0xE0:                          // identification: returns the complement
                queue.add(~params[0] & 0xFF);
                break;
            case 0xE1:                          // DSP version 4.05
                queue.add(4);
                queue.add(5);
                break;
            case 0xE2:
                break;
            case 0xE4:
                testReg = params[0];
                break;
            case 0xE8:
                queue.add(testReg);
                break;
            case 0xF2:                          // request an 8-bit IRQ
                irq8 = true;
                break;
            case 0xF3:                          // request a 16-bit IRQ
                irq16 = true;
                break;
            default:
                break;
        }
    }

    private void setMono8() {
        bits16 = false;
        stereo = false;
        signed = false;
    }

    private void setRate(int hz) {
        rate = Math.max(MIN_RATE, Math.min(MAX_RATE, hz));
    }

    private void startPlayback(boolean auto, int samples) {
        int bytesPerSample = bits16 ? 2 : 1;
        blockBytes = samples * bytesPerSample;
        pos = dma.address(bits16 ? DMA16 : DMA8);
        start = pos;
        remaining = blockBytes;
        autoInit = auto;
        active = true;
        paused = false;
    }

    /** Plays a short tone on the output, as the BIOS does for the bell character (07h). */
    public synchronized void beep(int hz, int ms) {
        beepHz = hz;
        beepLeft = OUT_RATE * ms / 1000;
    }

    /** Fills dst with frames stereo frames (2 samples each) of output. Called by the audio thread. */
    public synchronized void fill(short[] dst, int frames) {
        double gainL = gain(0x30) * gain(0x32);
        double gainR = gain(0x31) * gain(0x33);
        for (int i = 0; i < frames; i++) {
            if (active && !paused) {
                acc += (double) rate / OUT_RATE;
                while (acc >= 1 && active && !paused) {
                    acc -= 1;
                    pullFrame();
                }
            } else if (holdFrames > 0 && --holdFrames == 0) {
                lastL = 0;                          // the last sample has been heard for one sample period
                lastR = 0;
            }
            double beep = 0;
            if (beepLeft > 0) {
                beepLeft--;
                beepPhase += beepHz / (double) OUT_RATE;
                if (beepPhase >= 1) beepPhase -= 1;
                beep = beepPhase < 0.5 ? 0.15 : -0.15;
            }
            if (spkOn) {
                spkPhase += spkHz / OUT_RATE;
                if (spkPhase >= 1) spkPhase -= 1;
                beep += spkPhase < 0.5 ? 0.15 : -0.15;
            }
            dst[2 * i] = clamp(lastL * gainL + beep);
            dst[2 * i + 1] = clamp(lastR * gainR + beep);
        }
    }

    /** A mixer volume register (5 bits in bits 7-3) as a fraction. */
    private double gain(int reg) {
        return ((mixer[reg] >> 3) & 0x1F) / 31.0;
    }

    private static short clamp(double x) {
        long v = Math.round(x * 26000);
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        return (short) v;
    }

    /** Takes the next frame from memory and raises the IRQ when a block is done. */
    private void pullFrame() {
        int bytes = bits16 ? 2 : 1;
        int frame = bytes * (stereo ? 2 : 1);
        lastL = sample(pos);
        lastR = stereo ? sample(pos + bytes) : lastL;
        pos += frame;
        remaining -= frame;
        if (remaining <= 0) {
            if (bits16) irq16 = true;
            else irq8 = true;
            if (autoInit) {
                pos = start;
                remaining = blockBytes;
            } else {
                active = false;
                holdFrames = (OUT_RATE + rate - 1) / rate;   // hold the last sample for one sample period
            }
        }
    }

    private double sample(int p) {
        if (bits16) {
            int v = (mem[p & 0xFFFFF] & 0xFF) | ((mem[(p + 1) & 0xFFFFF] & 0xFF) << 8);
            return signed ? (short) v / 32768.0 : (v - 32768) / 32768.0;
        }
        int b = mem[p & 0xFFFFF] & 0xFF;
        return signed ? (byte) b / 128.0 : (b - 128) / 128.0;
    }
}
