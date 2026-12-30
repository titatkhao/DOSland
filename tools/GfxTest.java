package com.dosland.emu;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Checks graphics mode 13h, the VGA palette, the mouse driver (INT 33h) and the INT 16h
 * keystroke store, first through the ports and then through a DOS program.
 * Needs GFXTEST.COM (nasm -f bin -o GFXTEST.COM tools/GFXTEST.ASM) in the working directory.
 *   java -cp out com.dosland.emu.GfxTest app/src/main/assets/dos/dosland-boot.img app/src/main/assets/dos/dosland-c.img
 */
public class GfxTest {
    static int failures = 0;
    static int passes = 0;

    static void check(String name, boolean ok) {
        if (ok) passes++; else failures++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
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

    public static void main(String[] args) throws Exception {
        // 1. Mouse driver and palette, on a machine without DOS
        Machine m = new Machine(new byte[1474560]);
        m.out(0x3C8, 5, 1);
        m.out(0x3C9, 63, 1);
        m.out(0x3C9, 0, 1);
        m.out(0x3C9, 0, 1);
        m.out(0x3C7, 5, 1);
        m.setMouse(0, 0, 0);
        check("palette written through ports 3C8h/3C9h reads back through 3C7h/3C9h", m.in(0x3C9, 1) == 63 && m.in(0x3C9, 1) == 0 && m.in(0x3C9, 1) == 0);
        m.setMouse(100, 50, 1);
        check("mouse press counted when the button goes down", m.mouse.takeCount(true, 0) == 1);
        check("press position recorded", m.mouse.lastX(true, 0) == 100 && m.mouse.lastY(true, 0) == 50);
        m.setMouse(120, 60, 0);
        check("release counted when the button goes up", m.mouse.takeCount(false, 0) == 1);
        check("motion accumulates between calls: 319 to 0 (-319), 0 to 100 (+100), 100 to 120 (+20) = -199", m.mouse.takeMotionX() == -199);
        m.setMouse(1000, -5, 0);
        check("position is clamped to the screen", m.mouse.x() == 639 && m.mouse.y() == 0);
        check("mouse is hidden until shown", !m.mouse.visible());
        m.mouse.show();
        check("show makes the cursor visible", m.mouse.visible());
        check("mouse driver counts as used once a program calls it", m.mouse.used());

        // 2. DOS program: mode 13h, a drawn block, mouse and keystroke store
        File floppy = new File(args[0]);
        File hard = new File("gfx-c.img");
        Files.copy(new File(args[1]).toPath(), hard.toPath(), StandardCopyOption.REPLACE_EXISTING);
        DiskImage h = DiskImage.ofFile(hard);
        Fat16Volume.open(h).write("", "GFXTEST.COM", Files.readAllBytes(new File("GFXTEST.COM").toPath()));
        MouseDriver.install(h, Files.readAllBytes(new File("MOUSE.COM").toPath()));   // AUTOEXEC loads it
        h.close();
        Machine dm = new Machine(DiskImage.ofFile(floppy), DiskImage.ofFile(hard));
        for (long spent = 0; spent < 300_000_000L && !screen(dm).contains("C:\\>"); spent += 100_000) {
            dm.run(100_000);
        }
        check("DOS boots to C:\\>", screen(dm).contains("C:\\>"));
        for (char c : "GFXTEST\r".toCharArray()) {
            dm.pushKey(c, c == '\r' ? 0x1C : 0);
            dm.run(300_000);
        }
        for (long spent = 0; spent < 20_000_000L && !dm.waitingForInput(); spent += 100_000) {
            dm.run(100_000);
        }
        check("program waits for a key in mode 13h", dm.waitingForInput());
        check("mode 13h is the video mode (mode 12h was refused)", dm.videoMode() == 0x13);
        check("block drawn at (10,10) with colour 5", (dm.mem[0xA0000 + 10 * 320 + 10] & 0xFF) == 5);
        check("pixel outside the block is not colour 5", (dm.mem[0xA0000 + 9 * 320 + 9] & 0xFF) != 5);
        int[] argb = new int[64000];
        dm.renderMode13(argb);
        check("screen picture uses palette entry 5 (red)", argb[10 * 320 + 10] == 0xFFFF0000);
        dm.setMouse(100, 50, 1);
        dm.pushKey(' ', 0x39);
        boolean done = false;
        for (long spent = 0; spent < 400_000_000L && dm.fatalError() == null; spent += 100_000) {
            dm.run(100_000);
            if (screen(dm).contains("OK")) {
                done = true;
                break;
            }
        }
        String text = screen(dm);
        System.out.println(text.trim().isEmpty() ? "" : text.substring(0, Math.min(text.length(), 160)).trim());
        check("program finished and printed its results", done);
        check("mouse position read through INT 33h (X=0064 Y=0032)", text.contains("X=0064 Y=0032"));
        check("button state and left press count (B=0001 P=0001)", text.contains("B=0001 P=0001"));
        check("mode seen by the program is 13h (M=13)", text.contains("M=13"));
        check("keystroke stored and read back (K=2C7A)", text.contains("K=2C7A"));

        dm.close();
        hard.delete();
        System.out.println(failures == 0 ? "ALL PASSED (" + passes + ")" : failures + " FAILED, " + passes + " passed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
