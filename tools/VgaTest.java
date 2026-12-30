package com.dosland.emu;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Checks the VGA BIOS calls a graphics program makes (VGATEST.COM): detection, mode 13h with the
 * keep-memory bit, palette registers and blocks, and the framebuffer. Then it checks the emulator's
 * state directly: the pixel and palette the program left behind.
 *
 * Usage: VgaTest <MS-DOS floppy image> <C: image>   (needs VGATEST.COM in the working directory)
 */
public final class VgaTest {

    static int passes;
    static int failures;

    static void check(String name, boolean ok) {
        if (ok) passes++;
        else failures++;
        System.out.println((ok ? "PASS  " : "FAIL  ") + name);
    }

    static String screen(Machine m) {
        StringBuilder sb = new StringBuilder();
        for (int c = 0; c < m.columns() * m.rows(); c++) sb.append((char) m.textChar(c));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        File hard = new File("vgatest-c.img");
        Files.copy(new File(args[1]).toPath(), hard.toPath(), StandardCopyOption.REPLACE_EXISTING);
        DiskImage h = DiskImage.ofFile(hard);
        Fat16Volume v = Fat16Volume.open(h);
        v.write("DOS", "VGATEST.COM", Files.readAllBytes(new File("VGATEST.COM").toPath()));
        String auto = new String(v.read("AUTOEXEC.BAT"), StandardCharsets.ISO_8859_1);
        v.write("", "AUTOEXEC.BAT", (auto + "VGATEST\r\n").getBytes(StandardCharsets.ISO_8859_1));
        h.close();

        Machine m = new Machine(DiskImage.ofFile(new File(args[0])), DiskImage.ofFile(hard));
        for (long spent = 0; spent < 1_500_000_000L && m.fatalError() == null; spent += 100_000) {
            m.run(100_000);
            String s = screen(m);
            if (s.contains("VGA OK") || s.contains("VGA FAIL")) break;
        }
        String s = screen(m);
        check("VGA: the program reports VGA OK", s.contains("VGA OK"));
        if (!s.contains("VGA OK")) System.out.println(s.trim());
        check("VGA: the framebuffer keeps the pixel written in mode 13h", (m.mem[0xA0000] & 0xFF) == 5);
        check("VGA: palette register 5 holds (10, 20, 30)",
                m.dacValue(5, 0) == 10 && m.dacValue(5, 1) == 20 && m.dacValue(5, 2) == 30);
        check("VGA: block registers 7 and 8 hold the table", m.dacValue(7, 0) == 10 && m.dacValue(8, 2) == 15);
        check("VGA: back in text mode at the end", m.textMode());
        m.close();
        hard.delete();
        System.out.println(failures == 0 ? "ALL PASSED (" + passes + ")" : failures + " FAILED, " + passes + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
