package com.dosland.emu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Installs the mouse driver (MOUSE.COM) on a C: disk and starts it from AUTOEXEC.BAT, as a
 * real PC does. Without it, INT 33h is DOS's empty default and programs see no mouse.
 */
public final class MouseDriver {

    private MouseDriver() {}

    /**
     * Copies the driver to C:\DOS and adds it to AUTOEXEC.BAT, unless already there.
     * Returns true if the disk was changed.
     */
    public static boolean install(DiskImage hard, byte[] mouseCom) throws IOException {
        Fat16Volume v = Fat16Volume.open(hard);
        boolean changed = false;
        byte[] current = null;
        try {
            current = v.read("DOS\\MOUSE.COM");
        } catch (IOException notThere) {
            current = null;
        }
        if (current == null || !Arrays.equals(current, mouseCom)) {
            v.write("DOS", "MOUSE.COM", mouseCom);
            changed = true;
        }
        // CONFIG.SYS may still load a MOUSE.SYS from an older disk; this app ships MOUSE.COM instead,
        // so that line would fail on every boot. Remove it.
        try {
            String config = new String(v.read("CONFIG.SYS"), StandardCharsets.ISO_8859_1);
            StringBuilder kept = new StringBuilder();
            boolean removed = false;
            for (String line : config.split("(?<=\n)")) {
                if (line.toUpperCase().contains("MOUSE.SYS")) {
                    removed = true;
                } else {
                    kept.append(line);
                }
            }
            if (removed) {
                v.write("", "CONFIG.SYS", kept.toString().getBytes(StandardCharsets.ISO_8859_1));
                changed = true;
            }
        } catch (IOException noConfig) {
            // No CONFIG.SYS on this disk: nothing to clean up.
        }
        String auto = new String(v.read("AUTOEXEC.BAT"), StandardCharsets.ISO_8859_1);
        if (!auto.toUpperCase().contains("MOUSE")) {
            String next = auto.endsWith("\n") ? auto : auto + "\r\n";
            v.write("", "AUTOEXEC.BAT", (next + "MOUSE\r\n").getBytes(StandardCharsets.ISO_8859_1));
            changed = true;
        }
        return changed;
    }
}
