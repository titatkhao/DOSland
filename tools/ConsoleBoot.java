import com.dosland.emu.Machine;
import java.nio.file.*;

/** Headless test driver: boots the floppy, optionally types keys, prints the text screen. */
public class ConsoleBoot {
    static String screen(Machine m) {
        StringBuilder sb = new StringBuilder();
        int cols = m.columns(), rows = m.rows();
        for (int r = 0; r < rows; r++) {
            StringBuilder line = new StringBuilder();
            for (int c = 0; c < cols; c++) {
                int ch = m.textChar(r * cols + c);
                line.append(ch == 0 ? ' ' : (char) (ch < 128 && ch >= 32 ? ch : '.'));
            }
            String s = line.toString().replaceAll("\\s+$", "");
            if (!s.isEmpty() || r < rows - 1) sb.append(s).append('\n');
        }
        return sb.toString().replaceAll("\n+$", "\n");
    }

    public static void main(String[] args) throws Exception {
        byte[] img = Files.readAllBytes(Paths.get(args[0]));
        long budget = Long.parseLong(args[1]);          // total instruction budget
        Machine m = new Machine(img);
        long spent = 0;
        String lastDump = "";
        // Keys are given as "text" or <enter>, <esc>, <bs>, <ctrlc> tokens separated by '|'
        String[] script = args.length > 2 ? args[2].split("\\|") : new String[0];
        int step = 0;
        while (spent < budget) {
            m.run(200_000);
            spent += 200_000;
            if (m.fatalError() != null) { System.out.println("FATAL: " + m.fatalError()); break; }
            if (step < script.length && spent > 40_000_000L * (step + 1)) {
                String tok = script[step++];
                if (tok.equals("<enter>")) m.pushKey(13, 0x1C);
                else if (tok.equals("<esc>")) m.pushKey(27, 0x01);
                else if (tok.equals("<bs>")) m.pushKey(8, 0x0E);
                else if (tok.equals("<ctrlc>")) m.pushKey(3, 0x2E);
                else for (char ch : tok.toCharArray()) m.pushKey(ch, 0);
            }
            if (step == script.length && spent > 40_000_000L * (step + 1) && args.length > 3) break;
        }
        System.out.println("---- after " + spent + " instructions, cursor " + m.cursorRow() + "," + m.cursorCol());
        System.out.print(screen(m));
    }
}
