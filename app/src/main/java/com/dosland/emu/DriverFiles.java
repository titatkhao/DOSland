package com.dosland.emu;

import java.io.IOException;
import java.util.Arrays;

/** Copies a resident driver to C:\DOS and starts it from AUTOEXEC.BAT, as a real PC does. */
public final class DriverFiles {

    private DriverFiles() {}

    /**
     * Writes C:\DOS\name (if missing or different) and adds its name, without the extension, to
     * AUTOEXEC.BAT. Returns true if the disk was changed.
     */
    public static boolean install(DiskImage hard, String name, byte[] com) throws IOException {
        Fat16Volume v = Fat16Volume.open(hard);
        boolean changed = false;
        byte[] current;
        try {
            current = v.read("DOS\\" + name);
        } catch (IOException notThere) {
            current = null;
        }
        if (current == null || !Arrays.equals(current, com)) {
            v.write("DOS", name, com);
            changed = true;
        }
        String stem = name.substring(0, name.indexOf('.'));
        return Autoexec.ensureLine(hard, stem, stem) || changed;
    }
}
