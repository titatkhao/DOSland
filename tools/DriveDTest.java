import com.dosland.emu.DiskImage;
import com.dosland.emu.Fat16Volume;
import com.dosland.emu.Machine;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/** Checks the second hard disk: DOS sees D:, can write to it, and the file is there afterwards. */
public class DriveDTest {
    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        File c = File.createTempFile("dosc", ".img");
        File d = File.createTempFile("dosd", ".img");
        c.deleteOnExit();
        d.deleteOnExit();
        Files.copy(Paths.get(args[1]), c.toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.copy(Paths.get(args[2]), d.toPath(), StandardCopyOption.REPLACE_EXISTING);
        byte[] floppy = Files.readAllBytes(Paths.get(args[0]));

        Machine m = new Machine(DiskImage.ofBytes(floppy), DiskImage.ofFile(c), DiskImage.ofFile(d));
        check("boots to C:\\> with a second disk attached", waitFor(m, "C:\\>"));

        typeLine(m, "D:");
        check("D: becomes the current drive (D:\\>)", waitFor(m, "D:\\>"));

        typeLine(m, "ECHO ON DRIVE D > DTEST.TXT");
        typeLine(m, "TYPE DTEST.TXT");
        check("DOS writes and reads a file on D:", waitForLine(m, "ON DRIVE D"));

        typeLine(m, "C:");
        typeLine(m, "DIR");
        check("C: still works with D: attached", waitFor(m, "COMMAND  COM"));
        m.close();

        Fat16Volume v = Fat16Volume.open(DiskImage.ofFile(d));
        String got = new String(v.read("DTEST.TXT"), "US-ASCII").trim();
        check("the file DOS wrote to D: is on the D: image (" + got + ")", got.equals("ON DRIVE D"));

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static void typeLine(Machine m, String text) {
        for (int i = 0; i < text.length(); i++) {
            m.pushKey(text.charAt(i), 0);
            m.run(300000);
        }
        m.pushKey(13, 0x1C);
        m.run(300000);
    }

    static String screen(Machine m) {
        StringBuilder sb = new StringBuilder();
        int cols = m.columns(), rows = m.rows();
        for (int r = 0; r < rows; r++) {
            for (int col = 0; col < cols; col++) sb.append((char) m.textChar(r * cols + col));
            sb.append('\n');
        }
        return sb.toString();
    }

    static boolean waitFor(Machine m, String text) {
        for (int i = 0; i < 2000; i++) {
            m.run(300000);
            if (screen(m).contains(text)) return true;
        }
        return false;
    }

    static boolean waitForLine(Machine m, String line) {
        for (int i = 0; i < 2000; i++) {
            m.run(300000);
            for (String l : screen(m).split("\n")) if (l.trim().equals(line)) return true;
        }
        return false;
    }
}
