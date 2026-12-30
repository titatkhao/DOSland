import com.dosland.emu.Machine;
import java.nio.file.*;

/**
 * Regression test for the emulator core, runs on any JVM (no Android needed).
 * Boots the DOS floppy, types commands one key at a time like a person, and checks the screen.
 *   javac -d out app/src/main/java/com/dosland/emu/*.java tools/SelfTest.java && java -cp out SelfTest app/src/main/assets/dos/dosland-boot.img
 */
public class SelfTest {
    static Machine m;
    static int failures = 0;

    static String screen() {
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

    /** Runs the machine for up to maxSteps, until the screen contains text. */
    static boolean waitFor(String text, long maxSteps) {
        long spent = 0;
        while (spent < maxSteps) {
            m.run(100_000);
            spent += 100_000;
            if (m.fatalError() != null) return false;
            if (screen().contains(text)) return true;
        }
        return false;
    }

    /** True when some screen line, trimmed, is exactly text (so the typed command line does not count). */
    static boolean waitForLine(String text, long maxSteps) {
        long spent = 0;
        while (spent < maxSteps) {
            m.run(100_000);
            spent += 100_000;
            if (m.fatalError() != null) return false;
            for (String line : screen().split("\n")) {
                if (line.trim().equals(text)) return true;
            }
        }
        return false;
    }

    static void typeLine(String s) {
        for (char c : s.toCharArray()) {
            m.pushKey(c, 0);
            m.run(300_000);
        }
        m.pushKey(13, 0x1C);
    }

    static void check(String name, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        // Optional second argument: a hard disk image. With it, DOS boots from C:.
        byte[] floppy = Files.readAllBytes(Paths.get(args[0]));
        boolean hard = args.length > 1;
        m = hard ? new Machine(floppy, Files.readAllBytes(Paths.get(args[1]))) : new Machine(floppy);
        String prompt = hard ? "C:\\>" : "A:\\>";
        check("boots to the " + prompt + " prompt", waitFor(prompt, 2_000_000_000L));

        typeLine("VER");
        check("VER prints MS-DOS Version 6.22", waitFor("MS-DOS Version 6.22", 300_000_000L));

        typeLine("ECHO HELLO 8086");
        check("ECHO prints its argument", waitForLine("HELLO 8086", 300_000_000L));

        typeLine("MEM");
        check("MEM reports conventional memory", waitFor("Conventional", 500_000_000L));

        typeLine("DIR");
        check("DIR lists files", waitFor("file(s)", 500_000_000L));

        typeLine("EDIT");
        check("EDIT opens its full-screen editor (80186 code)", waitFor("File  Edit", 1_000_000_000L));

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
