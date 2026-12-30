package com.dosland;

import com.dosland.emu.DiskImage;
import com.dosland.emu.Fat16Volume;

import com.dosland.emu.Machine;
import java.io.File;
import java.nio.file.Files;

/**
 * Checks every key the soft keyboard sends, as DOS sees it through INT 16h.
 * Needs KEYTEST.COM (nasm -f bin -o KEYTEST.COM tools/KEYTEST.ASM) in the working directory.
 *   java -cp out KeyTest app/src/main/assets/dos/dosland-boot.img app/src/main/assets/dos/dosland-c.img
 */
public class KeyTest {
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

    static String lastLine(Machine m) {
        String last = "";
        for (String line : screen(m).split("\n")) {
            if (!line.trim().isEmpty()) last = line.trim();
        }
        return last;
    }

    /** Pushes one key, runs DOS until it has printed the result, returns the printed "SS AA". */
    static String press(Machine m, int ascii, int scan) {
        String before = screen(m);
        m.pushKey(ascii, scan);
        for (long spent = 0; spent < 5_000_000; spent += 10_000) {
            m.run(10_000);
            if (m.fatalError() != null) return "FATAL " + m.fatalError();
            if (m.waitingForInput() && !screen(m).equals(before)) break;
        }
        return lastLine(m);
    }

    static String hex2(int v) {
        return String.format("%02X", v & 0xFF);
    }

    public static void main(String[] args) throws Exception {
        File floppy = new File(args[0]);
        File hard = new File("keytest-c.img");
        Files.copy(new File(args[1]).toPath(), hard.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        byte[] prog = Files.readAllBytes(new File("KEYTEST.COM").toPath());
        DiskImage h = DiskImage.ofFile(hard);
        Fat16Volume.open(h).write("", "KEYTEST.COM", prog);
        h.close();

        Machine m = new Machine(DiskImage.ofFile(floppy), DiskImage.ofFile(hard));
        for (long spent = 0; spent < 300_000_000L && !screen(m).contains("C:\\>"); spent += 100_000) {
            m.run(100_000);
        }
        if (!screen(m).contains("C:\\>")) System.out.println(screen(m));
        check("boots to C:\\>", screen(m).contains("C:\\>"));
        for (char c : "KEYTEST\r".toCharArray()) {
            m.pushKey(c, c == '\r' ? 0x1C : 0);
            m.run(300_000);
        }
        for (long spent = 0; spent < 20_000_000 && !m.waitingForInput(); spent += 100_000) {
            m.run(100_000);
        }
        check("KEYTEST.COM is running and waiting for a key", m.waitingForInput());

        // The keys the soft keyboard sends (Termux row, DOS row, Ctrl/Alt variants), as deliver() builds them.
        Object[][] keys = {
            {"ESC", 27, Keys.SCAN_ESC},
            {"/", '/', Keys.scanOf('/')},
            {"\\", '\\', Keys.scanOf('\\')},
            {"-", '-', Keys.scanOf('-')},
            {"HOME", 0, Keys.SCAN_HOME},
            {"UP", 0, Keys.SCAN_UP},
            {"END", 0, Keys.SCAN_END},
            {"PGUP", 0, Keys.SCAN_PGUP},
            {"TAB", 9, Keys.SCAN_TAB},
            {"LEFT", 0, Keys.SCAN_LEFT},
            {"DOWN", 0, Keys.SCAN_DOWN},
            {"RIGHT", 0, Keys.SCAN_RIGHT},
            {"PGDN", 0, Keys.SCAN_PGDN},
            {"F1", 0, 0x3B}, {"F2", 0, 0x3C}, {"F3", 0, 0x3D}, {"F4", 0, 0x3E}, {"F5", 0, 0x3F},
            {"F6", 0, 0x40}, {"F7", 0, 0x41}, {"F8", 0, 0x42}, {"F9", 0, 0x43}, {"F10", 0, 0x44},
            {"INS", 0, Keys.SCAN_INS},
            {"DEL", 0, Keys.SCAN_DEL},
            {"BRK (Ctrl+C)", 3, Keys.letterScan('c')},
            {"ENTER", 13, Keys.SCAN_ENTER},
            {"BACKSPACE", 8, Keys.SCAN_BS},
            {"Ctrl+A", 1, Keys.letterScan('a')},
            {"Ctrl+Z", 26, Keys.letterScan('z')},
            {"Alt+X", 0, Keys.letterScan('x')},
            {"Ctrl+[", 0x1B, 0x1A},
        };
        for (Object[] k : keys) {
            String name = (String) k[0];
            int ascii = k[1] instanceof Character ? (Character) k[1] : (Integer) k[1];
            int scan = (Integer) k[2];
            String want = hex2(scan) + " " + hex2(ascii);
            String got = press(m, ascii, scan);
            check(name + " -> DOS reads " + want + " (got '" + got + "')", got.equals(want));
        }

        // Every printable character typed on the soft keyboard must have the scan code of its US key.
        String[] printable = {
            "a", "z", "A", "Z", "1", "9", "0", " ", "-", "_", "=", "+", "[", "{", "]", "}", "\\", "|",
            ";", ":", "'", "\"", "`", "~", ",", "<", ".", ">", "/", "?",
            "!", "@", "#", "$", "%", "^", "&", "*", "(", ")",
        };
        int[] scans = {
            0x1E, 0x2C, 0x1E, 0x2C, 0x02, 0x0A, 0x0B, 0x39, 0x0C, 0x0C, 0x0D, 0x0D, 0x1A, 0x1A, 0x1B, 0x1B,
            0x2B, 0x2B, 0x27, 0x27, 0x28, 0x28, 0x29, 0x29, 0x33, 0x33, 0x34, 0x34, 0x35, 0x35,
            0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
        };
        for (int i = 0; i < printable.length; i++) {
            char c = printable[i].charAt(0);
            int got = Keys.scanOf(c);
            check("scan code of '" + printable[i] + "' is " + hex2(scans[i]), got == scans[i]);
        }

        System.out.println(failures == 0 ? "ALL PASSED (" + passes + ")" : failures + " FAILED, " + passes + " passed");
        m.close();
        hard.delete();
        System.exit(failures == 0 ? 0 : 1);
    }
}
