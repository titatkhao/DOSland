package com.dosland.emu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Keeps lines in C:\AUTOEXEC.BAT that the emulated hardware needs, as a real setup would have them. */
public final class Autoexec {

    private Autoexec() {}

    /**
     * Adds the line at the end of AUTOEXEC.BAT unless a line containing marker is already there.
     * Returns true if the disk was changed.
     */
    public static boolean ensureLine(DiskImage hard, String line, String marker) throws IOException {
        Fat16Volume v = Fat16Volume.open(hard);
        String auto = new String(v.read("AUTOEXEC.BAT"), StandardCharsets.ISO_8859_1);
        if (auto.toUpperCase().contains(marker.toUpperCase())) return false;
        String next = auto.endsWith("\n") ? auto : auto + "\r\n";
        v.write("", "AUTOEXEC.BAT", (next + line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        return true;
    }
}
