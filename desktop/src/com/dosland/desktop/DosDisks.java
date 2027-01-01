package com.dosland.desktop;

import com.dosland.emu.DiskImage;
import com.dosland.emu.DriverFiles;
import com.dosland.emu.Autoexec;
import com.dosland.emu.Fat16Entry;
import com.dosland.emu.Fat16Volume;
import com.dosland.emu.Machine;
import com.dosland.emu.MouseDriver;
import com.dosland.emu.NetDriver;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The disk files on the PC, and the file work done on them: copying the original disks into
 * the user's data folder, importing and exporting files, backups and restores. The disks are
 * kept in the data folder, so what DOS writes is still there the next time DOSland starts.
 */
final class DosDisks {

    static final String FLOPPY_NAME = "dosland-boot.img";
    static final String HARD_NAME = "dosland-c.img";   // C: with MS-DOS 6.22 installed
    static final String DATA_NAME = "dosland-d.img";   // D: an empty data disk
    static final String MOUSE_NAME = "MOUSE.COM";
    static final String XMS_NAME = "XMSDRV.COM";
    static final String NET_NAME = "NETDRV.COM";

    /** Drive names, and the disk file behind each one: index 0 is C:, 1 is D:. */
    static final String[] DRIVE_NAMES = {"C:", "D:"};
    static final String[] DRIVE_FILES = {HARD_NAME, DATA_NAME};

    private DosDisks() {}

    /** The folder for the saved disks. A test can set dosland.data to use another folder. */
    static File dataDir() {
        String override = System.getProperty("dosland.data");
        File dir;
        if (override != null) {
            dir = new File(override);
        } else {
            String local = System.getenv("LOCALAPPDATA");
            dir = local != null && !local.isEmpty()
                    ? new File(local, "DOSland")
                    : new File(System.getProperty("user.home"), ".dosland");
        }
        dir.mkdirs();
        return dir;
    }

    static File diskFile(String name) {
        return new File(dataDir(), name);
    }

    /**
     * The folder with the original disks and driver programs. The folder is found in this order:
     * the dosland.assets property, a folder named dos next to the program, and the repository's
     * assets folder when running from source. Returns null if none of them has the files.
     */
    static File assetsDir() {
        List<File> candidates = new ArrayList<>();
        String prop = System.getProperty("dosland.assets");
        if (prop != null) candidates.add(new File(prop));
        File jar = programFolder();
        if (jar != null) {
            candidates.add(new File(jar, "dos"));
            candidates.add(new File(jar.getParentFile(), "dos"));
        }
        candidates.add(new File("dos"));
        candidates.add(new File("app/src/main/assets/dos"));
        for (File dir : candidates) {
            if (new File(dir, FLOPPY_NAME).isFile()) return dir;
        }
        return null;
    }

    /** The folder that holds the running DOSland.jar or the class files. */
    private static File programFolder() {
        try {
            File where = new File(DosDisks.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            return where.isDirectory() ? where : where.getParentFile();
        } catch (Exception e) {
            return null;
        }
    }

    /** Reads an original file from the assets folder, or fails with a message that says where to put it. */
    static byte[] readOriginal(String name) throws IOException {
        File dir = assetsDir();
        if (dir == null) {
            throw new IOException("The disk images were not found. Put the files from the "
                    + "assets folder next to DOSland (see the README).");
        }
        File f = new File(dir, name);
        if (!f.isFile()) throw new IOException("Missing " + name + " in " + dir);
        return Files.readAllBytes(f.toPath());
    }

    /** Copies the original disks into the data folder the first time, and whenever one is missing. */
    static void prepare() throws IOException {
        for (String name : new String[] {FLOPPY_NAME, HARD_NAME, DATA_NAME}) {
            File dest = diskFile(name);
            if (dest.exists()) continue;
            File tmp = new File(dest.getPath() + ".part");
            File dir = assetsDir();
            File src = dir == null ? null : new File(dir, name);
            if (src == null || !src.isFile()) {
                throw new IOException("The disk image " + name + " was not found. Put the files from the "
                        + "assets folder next to DOSland (see the README).");
            }
            Files.copy(src.toPath(), tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            if (!tmp.renameTo(dest)) throw new IOException("could not save " + dest);
        }
    }

    /** Deletes the saved disks, so the next boot starts from the originals. */
    static void deleteSaved() {
        for (String name : new String[] {FLOPPY_NAME, HARD_NAME, DATA_NAME}) {
            diskFile(name).delete();
        }
    }

    /** Writes the drivers and the SB16 setting into the C: disk's AUTOEXEC.BAT and folders. */
    static void installDrivers() throws IOException {
        DiskImage driverDisk = DiskImage.ofFile(diskFile(HARD_NAME));
        try {
            MouseDriver.install(driverDisk, readOriginal(MOUSE_NAME));
            NetDriver.install(driverDisk, readOriginal(NET_NAME));
            DriverFiles.install(driverDisk, XMS_NAME, readOriginal(XMS_NAME));
            // Sound Blaster programs find the card through this variable: A220 port, IRQ 5, DMA 1 and 5, SB16.
            Autoexec.ensureLine(driverDisk, "SET BLASTER=A220 I5 D1 H5 T6", "BLASTER=");
        } finally {
            driverDisk.close();
        }
    }

    /** Opens the saved disks and starts a machine on them. */
    static Machine openMachine() throws IOException {
        return new Machine(DiskImage.ofFile(diskFile(FLOPPY_NAME)), DiskImage.ofFile(diskFile(HARD_NAME)),
                DiskImage.ofFile(diskFile(DATA_NAME)));
    }

    /** Every folder on a drive, up to three levels deep, root first ("" is the root). */
    static List<String> folders(int drive) throws IOException {
        DiskImage d = DiskImage.ofFile(diskFile(DRIVE_FILES[drive]));
        try {
            return Fat16Volume.open(d).directories(3);
        } finally {
            d.close();
        }
    }

    /** Every file on a drive as {path, label}. The path uses DOS backslashes. */
    static List<String[]> files(int drive) throws IOException {
        List<String[]> out = new ArrayList<>();
        DiskImage d = DiskImage.ofFile(diskFile(DRIVE_FILES[drive]));
        try {
            Fat16Volume v = Fat16Volume.open(d);
            for (String dir : v.directories(3)) {
                for (Fat16Entry entry : v.list(dir)) {
                    if (entry.directory) continue;
                    String path = dir.isEmpty() ? entry.name : dir + "\\" + entry.name;
                    out.add(new String[] {path, DRIVE_NAMES[drive] + "\\" + path + "  (" + entry.size + " bytes)"});
                }
            }
        } finally {
            d.close();
        }
        return out;
    }

    /** Copies a file from the computer into a folder on the drive. Returns the DOS name used. */
    static String importFile(File source, int drive, String folder) throws IOException {
        String dosName = Fat16Volume.suggestDosName(source.getName());
        byte[] data = Files.readAllBytes(source.toPath());
        DiskImage d = DiskImage.ofFile(diskFile(DRIVE_FILES[drive]));
        try {
            Fat16Volume.open(d).write(folder, dosName, data);
        } finally {
            d.close();
        }
        return dosName;
    }

    /** Copies a file from the drive to the computer. */
    static void exportFile(int drive, String path, File dest) throws IOException {
        DiskImage d = DiskImage.ofFile(diskFile(DRIVE_FILES[drive]));
        try {
            byte[] data = Fat16Volume.open(d).read(path);
            Files.write(dest.toPath(), data);
        } finally {
            d.close();
        }
    }

    /** Saves a copy of the C: disk. */
    static void backup(File dest) throws IOException {
        Files.copy(diskFile(HARD_NAME).toPath(), dest.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    /**
     * Replaces the C: disk with a backup. The backup is checked first: it must be a FAT16 disk,
     * or the current disk is kept.
     */
    static void restore(File backup) throws IOException {
        File hard = diskFile(HARD_NAME);
        File tmp = new File(hard.getPath() + ".part");
        Files.copy(backup.toPath(), tmp.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        DiskImage check = null;
        try {
            check = DiskImage.ofFile(tmp);
            Fat16Volume.open(check);
        } catch (IOException e) {
            tmp.delete();
            throw new IOException("That file is not a DOSland disk backup.", e);
        } finally {
            if (check != null) check.close();
        }
        if (hard.exists() && !hard.delete()) {
            tmp.delete();
            throw new IOException("cannot replace the C: disk while it is in use");
        }
        if (!tmp.renameTo(hard)) throw new IOException("cannot replace the C: disk");
    }
}
