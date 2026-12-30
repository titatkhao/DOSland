import com.dosland.emu.DiskImage;
import com.dosland.emu.Fat16Volume;
import com.dosland.emu.Machine;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * Checks the two directions of file exchange with a real DOS session:
 *  - a file imported from outside (written with Fat16Volume) is readable by DOS;
 *  - a file written by DOS is readable from outside (exported with Fat16Volume).
 * Usage: DosBridgeTest <floppy.img> <c-drive.img>
 */
public class DosBridgeTest {
    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        File copy = File.createTempFile("bridge", ".img");
        copy.deleteOnExit();
        Files.copy(Paths.get(args[1]), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
        byte[] floppy = Files.readAllBytes(Paths.get(args[0]));

        // Import from outside, while the machine is off.
        Fat16Volume v = Fat16Volume.open(DiskImage.ofFile(copy));
        v.write("", "IMPORT.TXT", "IMPORTED LINE\r\n".getBytes("US-ASCII"));

        Machine m = new Machine(DiskImage.ofBytes(floppy), DiskImage.ofFile(copy));
        check("boots to C:\\> with the imported file on disk", waitFor(m, "C:\\>"));
        typeLine(m, "TYPE IMPORT.TXT");
        check("DOS reads an imported file", waitForLine(m, "IMPORTED LINE"));

        typeLine(m, "ECHO FROM DOS > EXPORT.TXT");
        typeLine(m, "CHKDSK");
        boolean summary = waitFor(m, "bytes total disk space");
        String scr = screen(m);
        check("CHKDSK runs and reports the disk", summary);
        check("CHKDSK reports no lost clusters or allocation errors",
                !scr.contains("lost") && !scr.contains("allocation error") && !scr.contains("Errors found"));
        System.out.println("--- CHKDSK screen (last lines) ---");
        System.out.print(lastLines(m, 8));
        System.out.println("---");
        m.close();

        // Export to outside: read the file DOS wrote.
        Fat16Volume after = Fat16Volume.open(DiskImage.ofFile(copy));
        String out = new String(after.read("EXPORT.TXT"), "US-ASCII").trim();
        check("a file written by DOS reads back outside (" + out + ")", out.equals("FROM DOS"));
        check("the imported file is still there", new String(after.read("IMPORT.TXT"), "US-ASCII").startsWith("IMPORTED"));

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
            for (int c = 0; c < cols; c++) sb.append((char) m.textChar(r * cols + c));
            sb.append('\n');
        }
        return sb.toString();
    }

    static String lastLines(Machine m, int n) {
        String[] lines = screen(m).split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = Math.max(0, lines.length - n); i < lines.length; i++) sb.append(lines[i].replaceAll("\\s+$", "")).append('\n');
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
