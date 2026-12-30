package com.dosland.emu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Installs the packet driver (NETDRV.COM) on a C: disk and starts it from AUTOEXEC.BAT, as a
 * real PC does. Programs that need a network (mTCP and other packet driver clients) find it at
 * INT 60h.
 */
public final class NetDriver {

    private NetDriver() {}

    /**
     * Copies the driver to C:\DOS and adds it to AUTOEXEC.BAT, unless already there.
     * Returns true if the disk was changed.
     */
    public static boolean install(DiskImage hard, byte[] netCom) throws IOException {
        Fat16Volume v = Fat16Volume.open(hard);
        boolean changed = false;
        byte[] current = null;
        try {
            current = v.read("DOS\\NETDRV.COM");
        } catch (IOException notThere) {
            current = null;
        }
        if (current == null || !Arrays.equals(current, netCom)) {
            v.write("DOS", "NETDRV.COM", netCom);
            changed = true;
        }
        String auto = new String(v.read("AUTOEXEC.BAT"), StandardCharsets.ISO_8859_1);
        if (!auto.toUpperCase().contains("NETDRV")) {
            String next = auto.endsWith("\n") ? auto : auto + "\r\n";
            v.write("", "AUTOEXEC.BAT", (next + "NETDRV\r\n").getBytes(StandardCharsets.ISO_8859_1));
            changed = true;
        }
        return changed;
    }
}
