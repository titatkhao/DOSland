package com.dosland.emu;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;

/** Checks the FAT16 reader and writer on a copy of the C: drive. Usage: Fat16Test <c-drive.img> */
public class Fat16Test {
    static int failures = 0;

    static void check(String what, boolean ok) {
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failures++;
    }

    public static void main(String[] args) throws Exception {
        File copy = File.createTempFile("fat16", ".img");
        copy.deleteOnExit();
        Files.copy(Paths.get(args[0]), copy.toPath(), StandardCopyOption.REPLACE_EXISTING);
        DiskImage disk = DiskImage.ofFile(copy);
        Fat16Volume v = Fat16Volume.open(disk);

        List<Fat16Entry> root = v.list("");
        boolean hasDos = false, hasCommand = false;
        for (Fat16Entry e : root) {
            if (e.name.equals("DOS") && e.directory) hasDos = true;
            if (e.name.equals("COMMAND.COM")) hasCommand = true;
        }
        check("root lists DOS\\ and COMMAND.COM", hasDos && hasCommand);

        List<String> dirs = v.directories(3);
        check("lists the directories, root first", dirs.get(0).isEmpty() && dirs.contains("DOS"));

        byte[] help = v.read("DOS\\EDIT.HLP");
        check("reads DOS\\EDIT.HLP at its full size (17898 bytes)", help.length == 17898);

        byte[] io = v.read("IO.SYS");
        check("reads IO.SYS at its full size (40774 bytes)", io.length == 40774);

        long free = v.freeBytes();

        byte[] small = "HELLO FROM ANDROID\r\n".getBytes("US-ASCII");
        v.write("", "HELLO.TXT", small);
        check("writes a small file to the root", Arrays.equals(v.read("HELLO.TXT"), small));

        byte[] big = new byte[300_000];
        for (int i = 0; i < big.length; i++) big[i] = (byte) (i * 7 + 3);
        v.write("DOS", "BIG.BIN", big);
        check("writes a 300 KB file into the DOS directory and reads it back", Arrays.equals(v.read("DOS\\BIG.BIN"), big));

        byte[] empty = new byte[0];
        v.write("", "EMPTY.DAT", empty);
        check("writes an empty file", v.read("EMPTY.DAT").length == 0);

        v.write("", "HELLO.TXT", "REPLACED".getBytes("US-ASCII"));
        check("overwriting a file replaces its contents", new String(v.read("HELLO.TXT"), "US-ASCII").equals("REPLACED"));

        v.delete("DOS\\BIG.BIN");
        v.delete("EMPTY.DAT");
        v.delete("HELLO.TXT");
        check("deleted files are gone", v.list("DOS").stream().noneMatch(e -> e.name.equals("BIG.BIN")));
        check("free space returns to where it was", v.freeBytes() == free);

        // Written data must still be there after reopening the image from the file.
        v.write("", "KEEP.TXT", "persisted".getBytes("US-ASCII"));
        disk.close();
        Fat16Volume again = Fat16Volume.open(DiskImage.ofFile(copy));
        check("a file written to the image is there after reopening it",
                new String(again.read("KEEP.TXT"), "US-ASCII").equals("persisted"));

        try {
            again.write("", "toolongname.txt", new byte[1]);
            check("rejects a name longer than 8 characters", false);
        } catch (java.io.IOException expected) {
            check("rejects a name longer than 8 characters", true);
        }

        System.out.println(failures == 0 ? "ALL PASSED" : failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
