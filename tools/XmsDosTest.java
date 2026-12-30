package com.dosland.emu;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Checks extended memory from DOS: XMSDRV.COM is installed from AUTOEXEC.BAT, XMSTEST.COM calls it,
 * and MEM runs afterwards so its report can be read on the screen.
 *
 * Usage: XmsDosTest <MS-DOS floppy image> <C: image>   (needs XMSDRV.COM, XMSTEST.COM in the working directory)
 */
public final class XmsDosTest {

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
        File hard = new File("xmsdos-c.img");
        Files.copy(new File(args[1]).toPath(), hard.toPath(), StandardCopyOption.REPLACE_EXISTING);
        DiskImage h = DiskImage.ofFile(hard);
        DriverFiles.install(h, "XMSDRV.COM", Files.readAllBytes(new File("XMSDRV.COM").toPath()));
        Fat16Volume v = Fat16Volume.open(h);
        v.write("DOS", "XMSTEST.COM", Files.readAllBytes(new File("XMSTEST.COM").toPath()));
        String auto = new String(v.read("AUTOEXEC.BAT"), StandardCharsets.ISO_8859_1);
        v.write("", "AUTOEXEC.BAT", (auto + "XMSTEST\r\nMEM\r\n").getBytes(StandardCharsets.ISO_8859_1));
        h.close();

        Machine m = new Machine(DiskImage.ofFile(new File(args[0])), DiskImage.ofFile(hard));
        String s = "";
        for (long spent = 0; spent < 1_500_000_000L && m.fatalError() == null; spent += 100_000) {
            m.run(100_000);
            s = screen(m);
            if (s.contains("XMS OK") || s.contains("XMS FAIL")) break;
        }
        check("XMS: XMSTEST reports XMS OK", s.contains("XMS OK"));
        for (long spent = 0; spent < 1_500_000_000L && m.fatalError() == null && !s.contains("C:\\>"); spent += 100_000) {
            m.run(100_000);
            s = screen(m);
        }
        System.out.println(s.replaceAll(" +\n", "\n").replaceAll("\n+", "\n").trim());
        m.close();
        hard.delete();
        System.out.println(failures == 0 ? "ALL PASSED (" + passes + ")" : failures + " FAILED, " + passes + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
