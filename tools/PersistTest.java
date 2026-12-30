import com.dosland.emu.DiskImage;
import com.dosland.emu.Machine;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Checks that a file written on drive C: survives a restart when the disk is a file.
 * Usage: PersistTest <floppy.img> <c-drive.img>   (the C: image is copied first)
 */
public class PersistTest {
    static final long BUDGET = 300_000_000L; // steps per wait, as a time budget

    public static void main(String[] args) throws Exception {
        byte[] floppy = Files.readAllBytes(Paths.get(args[0]));
        File copy = File.createTempFile("persist", ".img");
        copy.deleteOnExit();
        Files.copy(Paths.get(args[1]), copy.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        Machine m = boot(floppy, copy);
        check("boots to C:\\> from a file-backed disk", waitFor(m, "C:\\>"));
        typeLine(m, "ECHO KEPT > TEST.TXT");
        typeLine(m, "TYPE TEST.TXT");
        check("file written on C: reads back in the same session", waitForLine(m, "KEPT"));

        // Restart from the same file, as the app does after it is closed.
        Machine again = boot(floppy, copy);
        check("boots again from the same file", waitFor(again, "C:\\>"));
        typeLine(again, "TYPE TEST.TXT");
        check("file survives a restart", waitForLine(again, "KEPT"));

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }

    static Machine boot(byte[] floppy, File hard) throws Exception {
        return new Machine(DiskImage.ofBytes(floppy), DiskImage.ofFile(hard));
    }

    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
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
            for (int c = 0; c < cols; c++) sb.append((char) m.textChar(r * cols + c));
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
            for (String l : screen(m).split("\n")) {
                if (l.trim().equals(line)) return true;
            }
        }
        return false;
    }
}
