package com.dosland.emu;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Checks the Sound Blaster 16: the DSP and mixer through the ports, DMA playback (8-bit mono
 * and stereo, 16-bit signed, auto-init, pause, the BIOS bell), and then a DOS program that
 * takes its IRQs through the PIC and CPU.
 * Needs SBTEST.COM (nasm -f bin -o SBTEST.COM tools/SBTEST.ASM) in the working directory.
 *   java -cp out com.dosland.emu.SoundBlasterTest app/src/main/assets/dos/dosland-boot.img app/src/main/assets/dos/dosland-c.img
 */
public class SoundBlasterTest {
    static int failures = 0;
    static int passes = 0;

    static void check(String name, boolean ok) {
        if (ok) passes++; else failures++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }

    /** Renders frames stereo frames from the card, as the audio thread does. */
    static short[] render(SoundBlaster sb, int frames) {
        short[] b = new short[frames * 2];
        sb.fill(b, frames);
        return b;
    }

    static int maxOf(short[] b, int ch) {
        int max = Integer.MIN_VALUE;
        for (int i = ch; i < b.length; i += 2) max = Math.max(max, b[i]);
        return max;
    }

    static int minOf(short[] b, int ch) {
        int min = Integer.MAX_VALUE;
        for (int i = ch; i < b.length; i += 2) min = Math.min(min, b[i]);
        return min;
    }

    static int nonzeroFrames(short[] b) {
        int n = 0;
        for (int i = 0; i < b.length; i += 2) if (b[i] != 0 || b[i + 1] != 0) n++;
        return n;
    }

    static String screen(Machine m) {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < m.rows(); r++) {
            for (int c = 0; c < m.columns(); c++) {
                int ch = m.textChar(r * m.columns() + c);
                sb.append(ch == 0 ? ' ' : (ch >= 32 && ch < 127 ? (char) ch : '?'));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** Sets DMA channel 1 to a physical address (8-bit, page register 83h). */
    static void dma1(Machine m, int phys) {
        m.out(0x0C, 0, 1);
        m.out(0x02, phys & 0xFF, 1);
        m.out(0x02, (phys >> 8) & 0xFF, 1);
        m.out(0x83, (phys >> 16) & 0xFF, 1);
    }

    static void dsp(Machine m, int v) {
        m.out(0x22C, v, 1);
    }

    public static void main(String[] args) throws Exception {
        Machine m = new Machine(new byte[1474560]);   // ports only; the boot is not needed here
        SoundBlaster sb = m.sb;

        // 1. DSP reset, version, identification, status
        m.out(0x226, 1, 1);
        m.out(0x226, 0, 1);
        check("DSP reset answers AAh", m.in(0x22A, 1) == 0xAA);
        dsp(m, 0xE1);
        check("DSP version 4.05", m.in(0x22A, 1) == 4 && m.in(0x22A, 1) == 5);
        dsp(m, 0xE0);
        dsp(m, 0x55);
        check("identification returns the complement", m.in(0x22A, 1) == 0xAA);
        check("status is empty when nothing is queued", m.in(0x22E, 1) == 0);

        // 2. Mixer registers
        m.out(0x224, 0x30, 1);
        m.out(0x225, 0x55, 1);
        check("mixer register holds a written value", m.in(0x225, 1) == 0x55);
        m.out(0x224, 0x30, 1);
        m.out(0x225, 0x00, 1);
        m.out(0x224, 0x00, 1);
        m.out(0x225, 0x00, 1);                       // mixer reset
        m.out(0x224, 0x30, 1);
        check("mixer reset restores the default volume", m.in(0x225, 1) == 0xF8);
        m.out(0x224, 0x80, 1);
        check("IRQ select register reads IRQ 5 (02h)", m.in(0x225, 1) == 0x02);

        // 3. DMA channels programmed through the ports
        m.out(0x0C, 0, 1);
        m.out(0x02, 0x34, 1);
        m.out(0x02, 0x12, 1);
        m.out(0x83, 0x05, 1);
        check("8-bit DMA channel 1 address is 051234h", m.dma.address(1) == 0x051234);
        m.out(0xD8, 0, 1);
        m.out(0xC4, 0x00, 1);
        m.out(0xC4, 0x10, 1);
        m.out(0x8B, 0x00, 1);
        check("16-bit DMA channel 5 address is 1000h words, 2000h bytes", m.dma.address(5) == 0x2000);

        // 4. 8-bit single-cycle playback, mono: 16 bytes at 20000h (8 at FFh, then 8 at 00h)
        for (int i = 0; i < 16; i++) m.mem[0x20000 + i] = (byte) (i < 8 ? 0xFF : 0x00);
        dma1(m, 0x20000);
        dsp(m, 0x40);
        dsp(m, 165);                                 // about 11 kHz
        dsp(m, 0x14);
        dsp(m, 15);
        dsp(m, 0);                                   // 16 bytes
        short[] a = render(sb, 4000);
        check("8-bit mono: loud positive samples", maxOf(a, 0) > 20000);
        check("8-bit mono: loud negative samples", minOf(a, 0) < -20000);
        int busy = nonzeroFrames(a);
        check("8-bit mono: 16 samples at 11 kHz last about 64 output frames (got " + busy + ")", busy >= 56 && busy <= 72);
        check("8-bit single-cycle raises IRQ 5", sb.irqLine());
        check("reading 22Eh acknowledges the IRQ", m.in(0x22E, 1) >= 0 && !sb.irqLine());
        check("silence after a single-cycle block ends", a[a.length - 2] == 0 && a[a.length - 1] == 0);

        // 5. 16-bit signed mono: +full scale then -full scale
        m.mem[0x2000] = (byte) 0xFF;
        m.mem[0x2001] = (byte) 0x7F;
        m.mem[0x2002] = 0x00;
        m.mem[0x2003] = (byte) 0x80;
        dsp(m, 0xB0);
        dsp(m, 0x10);                                // signed, mono
        dsp(m, 1);
        dsp(m, 0);                                   // 2 samples
        short[] b = render(sb, 200);
        check("16-bit signed: positive full scale", maxOf(b, 0) > 20000);
        check("16-bit signed: negative full scale", minOf(b, 0) < -20000);
        check("16-bit raises IRQ 16, acknowledged by 22Fh", sb.irqLine());
        m.in(0x22F, 1);
        check("reading 22Fh acknowledges the 16-bit IRQ", !sb.irqLine());

        // 6. 8-bit stereo: left full scale, right at minimum
        for (int i = 0; i < 16; i += 2) {
            m.mem[0x30000 + i] = (byte) 0xFF;
            m.mem[0x30000 + i + 1] = 0x00;
        }
        dma1(m, 0x30000);
        dsp(m, 0xC0);
        dsp(m, 0x20);                                // mode: stereo, unsigned
        dsp(m, 15);
        dsp(m, 0);                                   // 16 bytes = 8 stereo frames
        short[] s = render(sb, 200);
        check("8-bit stereo: left channel positive", maxOf(s, 0) > 20000);
        check("8-bit stereo: right channel negative", minOf(s, 1) < -20000);
        m.in(0x22E, 1);

        // 7. Auto-init with 4-sample blocks: an IRQ per block, pause holds the level, exit stops it
        for (int i = 0; i < 8; i++) m.mem[0x40000 + i] = (byte) (i % 2 == 0 ? 0xC0 : 0x40);
        dma1(m, 0x40000);
        dsp(m, 0x48);
        dsp(m, 3);
        dsp(m, 0);                                   // block of 4 samples
        dsp(m, 0x1C);
        int irqs = 0;
        for (int i = 0; i < 400; i++) {
            render(sb, 1);
            if (sb.irqLine()) {
                irqs++;
                m.in(0x22E, 1);
            }
        }
        check("auto-init: an IRQ per block (got " + irqs + ")", irqs >= 10);
        dsp(m, 0xD0);
        short[] held1 = render(sb, 50);
        short[] held2 = render(sb, 50);
        check("pause: output holds one level", held1[held1.length - 2] == held2[0] && held2[0] == held2[held2.length - 2]);
        check("pause: no IRQ while paused", !sb.irqLine());
        dsp(m, 0xD4);
        dsp(m, 0xDA);                                // exit auto-init after this block
        render(sb, 400);
        short[] end = render(sb, 400);
        check("exit auto-init: silence once the block ends", nonzeroFrames(end) == 0 || end[end.length - 2] == 0);

        // 8. BIOS bell: a short tone, with the card otherwise idle
        m.sb.beep(880, 120);
        short[] bell = render(sb, 6000);
        check("bell: a tone is heard", maxOf(bell, 0) > 1000 && minOf(bell, 0) < -1000);
        short[] after = render(sb, 500);
        check("bell: stops after 120 ms", nonzeroFrames(after) == 0);

        // 9. A DOS program: IRQs through the PIC, the CPU and a real interrupt handler
        File floppy = new File(args[0]);
        File hard = new File("sbtest-c.img");
        Files.copy(new File(args[1]).toPath(), hard.toPath(), StandardCopyOption.REPLACE_EXISTING);
        DiskImage h = DiskImage.ofFile(hard);
        Fat16Volume.open(h).write("", "SBTEST.COM", Files.readAllBytes(new File("SBTEST.COM").toPath()));
        h.close();
        Machine dm = new Machine(DiskImage.ofFile(floppy), DiskImage.ofFile(hard));
        for (long spent = 0; spent < 300_000_000L && !screen(dm).contains("C:\\>"); spent += 100_000) {
            dm.run(100_000);
        }
        check("DOS boots to C:\\>", screen(dm).contains("C:\\>"));
        for (char c : "SBTEST\r".toCharArray()) {
            dm.pushKey(c, c == '\r' ? 0x1C : 0);
            dm.run(300_000);
        }
        boolean ok = false;
        for (long spent = 0; spent < 400_000_000L && dm.fatalError() == null; spent += 100_000) {
            dm.run(100_000);
            dm.sb.fill(new short[2 * 512], 512);      // the audio thread drains the card
            if (screen(dm).contains("SB OK")) {
                ok = true;
                break;
            }
        }
        check("DOS program takes its IRQs and finishes (SB OK)", ok);
        dm.close();
        hard.delete();

        System.out.println(failures == 0 ? "ALL PASSED (" + passes + ")" : failures + " FAILED, " + passes + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
