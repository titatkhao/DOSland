package com.dosland.emu;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads and writes the files on the FAT16 partition of a disk image, so files can be moved
 * in and out of the emulated C: drive. Names are 8.3, as DOS sees them. Long file names are
 * not supported.
 *
 * Changes go straight to the disk image. The emulated DOS keeps copies of the directory and
 * FAT in its buffers, so restart DOS after any change, or it may overwrite what was written.
 */
public final class Fat16Volume {

    private static final int SECTOR = 512;
    private static final int ATTR_DIR = 0x10;
    private static final int ATTR_VOLUME = 0x08;
    private static final String ALLOWED = "!#$%&'()-@^_`{}~";

    private final DiskImage disk;
    private final long partition;    // byte offset of the FAT16 volume
    private final int spc;           // sectors per cluster
    private final int reserved;      // reserved sectors (the boot sector)
    private final int fatCopies;
    private final int fatSectors;
    private final int rootEntries;
    private final int dataStart;     // first data sector, relative to the volume
    private final int clusters;      // number of data clusters
    private final int[] fat;         // FAT entries, cached

    private Fat16Volume(DiskImage disk, long partition, byte[] bpb) throws IOException {
        this.disk = disk;
        this.partition = partition;
        if (u16(bpb, 0x0B) != SECTOR) throw new IOException("unsupported sector size");
        this.spc = bpb[0x0D] & 0xFF;
        this.reserved = u16(bpb, 0x0E);
        this.fatCopies = bpb[0x10] & 0xFF;
        this.rootEntries = u16(bpb, 0x11);
        int total = u16(bpb, 0x13);
        if (total == 0) total = (int) u32(bpb, 0x20);
        this.fatSectors = u16(bpb, 0x16);
        int rootSectors = (rootEntries * 32 + SECTOR - 1) / SECTOR;
        this.dataStart = reserved + fatCopies * fatSectors + rootSectors;
        this.clusters = (total - dataStart) / spc;
        if (spc == 0 || fatSectors == 0 || clusters < 4085) throw new IOException("not a FAT16 volume");
        this.fat = new int[clusters + 2];
        byte[] raw = new byte[fatSectors * SECTOR];
        if (!disk.read(partition + (long) reserved * SECTOR, raw, raw.length)) {
            throw new IOException("cannot read the FAT");
        }
        for (int i = 0; i < fat.length; i++) fat[i] = u16(raw, i * 2);
    }

    /** Opens the FAT16 partition (type 04 or 06) of a disk image. */
    public static Fat16Volume open(DiskImage disk) throws IOException {
        byte[] mbr = new byte[SECTOR];
        if (!disk.read(0, mbr, SECTOR)) throw new IOException("cannot read the disk");
        if ((mbr[510] & 0xFF) != 0x55 || (mbr[511] & 0xFF) != 0xAA) throw new IOException("no partition table");
        for (int e = 0x1BE; e <= 0x1EE; e += 16) {
            int type = mbr[e + 4] & 0xFF;
            if (type == 0x04 || type == 0x06) {
                long start = u32(mbr, e + 8);
                byte[] bpb = new byte[SECTOR];
                if (!disk.read(start * SECTOR, bpb, SECTOR)) throw new IOException("cannot read the boot sector");
                return new Fat16Volume(disk, start * SECTOR, bpb);
            }
        }
        throw new IOException("no FAT16 partition");
    }

    /** Free space on the volume, in bytes. */
    public long freeBytes() {
        long free = 0;
        for (int c = 2; c < clusters + 2; c++) if (fat[c] == 0) free++;
        return free * clusterBytes();
    }

    // ---- reading ----------------------------------------------------------------

    /** Lists a directory: "" for the root, or a path such as "DOS". */
    public List<Fat16Entry> list(String dir) throws IOException {
        return readDirectory(directoryCluster(dir), directoryOffsets(directoryCluster(dir)));
    }

    /**
     * Every directory down to maxDepth levels, as paths: "" (the root), "DOS", "DOS\\SUB" and so on.
     */
    public List<String> directories(int maxDepth) throws IOException {
        List<String> out = new ArrayList<>();
        out.add("");
        collectDirectories("", 1, maxDepth, out);
        return out;
    }

    private void collectDirectories(String dir, int depth, int maxDepth, List<String> out) throws IOException {
        if (depth > maxDepth) return;
        for (Fat16Entry e : list(dir)) {
            if (!e.directory) continue;
            String path = join(dir, e.name);
            out.add(path);
            collectDirectories(path, depth + 1, maxDepth, out);
        }
    }

    /** Reads a file, for example "DOS\\EDIT.HLP". */
    public byte[] read(String path) throws IOException {
        Fat16Entry e = find(path);
        if (e == null) throw new IOException("no such file: " + path);
        if (e.directory) throw new IOException("is a directory: " + path);
        byte[] out = new byte[(int) e.size];
        int pos = 0;
        int cb = clusterBytes();
        for (int c : chain(e.cluster)) {
            int n = Math.min(cb, out.length - pos);
            if (n <= 0) break;
            byte[] buf = new byte[n];
            if (!disk.read(clusterOffset(c), buf, n)) throw new IOException("read error");
            System.arraycopy(buf, 0, out, pos, n);
            pos += n;
        }
        return out;
    }

    // ---- writing ----------------------------------------------------------------

    /** Creates or replaces a file in a directory. The name must be 8.3, for example "HELLO.TXT". */
    public void write(String dir, String name, byte[] data) throws IOException {
        String dosName = toDosName(name);
        if (findEntryIn(directoryCluster(dir), dosName) != null) delete(join(dir, dosName));

        int cb = clusterBytes();
        int need = (data.length + cb - 1) / cb;
        if (need > freeClusterCount()) throw new IOException("the disk is full");

        // Allocate and fill the clusters for the data.
        int first = 0;
        int prev = 0;
        for (int i = 0; i < need; i++) {
            int c = nextFree(prev == 0 ? 2 : prev + 1);
            fat[c] = 0xFFFF;                       // mark as used at once, so it is not handed out again
            if (prev == 0) first = c; else fat[prev] = c;
            byte[] buf = new byte[cb];
            System.arraycopy(data, i * cb, buf, 0, Math.min(cb, data.length - i * cb));
            if (!disk.write(clusterOffset(c), buf, cb)) throw new IOException("write error");
            prev = c;
        }

        // Put a directory entry in the first free slot, growing a subdirectory if needed.
        int dirCluster = directoryCluster(dir);
        long slot = freeSlot(dirCluster);
        byte[] entry = new byte[32];
        System.arraycopy(dosName83(dosName), 0, entry, 0, 11);
        entry[11] = 0x20;                          // archive
        put16(entry, 22, 0x6000);                  // time 12:00:00
        put16(entry, 24, ((1994 - 1980) << 9) | (6 << 5) | 22);   // date 1994-06-22
        put16(entry, 26, first);
        put32(entry, 28, data.length);
        if (!disk.write(slot, entry, 32)) throw new IOException("write error");
        flushFat();
    }

    /** Deletes a file. Directories are not removed. */
    public void delete(String path) throws IOException {
        Fat16Entry e = find(path);
        if (e == null) throw new IOException("no such file: " + path);
        if (e.directory) throw new IOException("is a directory: " + path);
        for (int c : chain(e.cluster)) fat[c] = 0;
        byte[] first = {(byte) 0xE5};
        if (!disk.write(e.offset, first, 1)) throw new IOException("write error");
        flushFat();
    }

    // ---- helpers ----------------------------------------------------------------

    private int clusterBytes() {
        return spc * SECTOR;
    }

    private long clusterOffset(int c) {
        return partition + (long) (dataStart + (c - 2) * spc) * SECTOR;
    }

    private int freeClusterCount() {
        int n = 0;
        for (int c = 2; c < clusters + 2; c++) if (fat[c] == 0) n++;
        return n;
    }

    private int nextFree(int from) throws IOException {
        for (int c = from; c < clusters + 2; c++) if (fat[c] == 0) return c;
        for (int c = 2; c < from && c < clusters + 2; c++) if (fat[c] == 0) return c;
        throw new IOException("the disk is full");
    }

    /** The clusters of a file or directory, following the FAT chain. */
    private List<Integer> chain(int start) {
        List<Integer> out = new ArrayList<>();
        int c = start;
        while (c >= 2 && c < clusters + 2 && out.size() <= clusters) {
            out.add(c);
            c = fat[c];
            if (c >= 0xFFF8) break;
        }
        return out;
    }

    /** Byte offsets of every 32-byte entry in a directory (cluster 0 is the root). */
    private List<Long> directoryOffsets(int cluster) {
        List<Long> offs = new ArrayList<>();
        if (cluster == 0) {
            long root = partition + (long) (reserved + fatCopies * fatSectors) * SECTOR;
            for (int i = 0; i < rootEntries; i++) offs.add(root + i * 32L);
        } else {
            for (int c : chain(cluster)) {
                for (int i = 0; i < clusterBytes(); i += 32) offs.add(clusterOffset(c) + i);
            }
        }
        return offs;
    }

    private long freeSlot(int dirCluster) throws IOException {
        byte[] first = new byte[1];
        for (long off : directoryOffsets(dirCluster)) {
            if (!disk.read(off, first, 1)) throw new IOException("read error");
            if (first[0] == 0 || first[0] == (byte) 0xE5) return off;
        }
        if (dirCluster == 0) throw new IOException("the root directory is full");
        // Grow the subdirectory by one cluster, cleared so its entries read as free.
        List<Integer> chain = chain(dirCluster);
        int last = chain.get(chain.size() - 1);
        int added = nextFree(2);
        fat[last] = added;
        fat[added] = 0xFFFF;
        if (!disk.write(clusterOffset(added), new byte[clusterBytes()], clusterBytes())) {
            throw new IOException("write error");
        }
        return clusterOffset(added);
    }

    private void flushFat() throws IOException {
        byte[] raw = new byte[fatSectors * SECTOR];
        for (int i = 0; i < fat.length && i * 2 + 1 < raw.length; i++) put16(raw, i * 2, fat[i]);
        for (int copy = 0; copy < fatCopies; copy++) {
            long off = partition + (long) (reserved + copy * fatSectors) * SECTOR;
            if (!disk.write(off, raw, raw.length)) throw new IOException("write error");
        }
    }

    /** The first cluster of a directory given by path. Cluster 0 is the root. */
    private int directoryCluster(String dir) throws IOException {
        int cur = 0;
        for (String part : splitPath(dir)) {
            Fat16Entry e = findEntryIn(cur, part);
            if (e == null || !e.directory) throw new IOException("no such directory: " + dir);
            cur = e.cluster;
        }
        return cur;
    }

    private Fat16Entry find(String path) throws IOException {
        List<String> parts = splitPath(path);
        if (parts.isEmpty()) return null;
        String last = parts.remove(parts.size() - 1);
        int dir = 0;
        for (String part : parts) {
            Fat16Entry e = findEntryIn(dir, part);
            if (e == null || !e.directory) return null;
            dir = e.cluster;
        }
        return findEntryIn(dir, last);
    }

    private Fat16Entry findEntryIn(int dirCluster, String dosName) throws IOException {
        for (Fat16Entry e : readDirectory(dirCluster, directoryOffsets(dirCluster))) {
            if (e.name.equalsIgnoreCase(dosName)) return e;
        }
        return null;
    }

    private List<Fat16Entry> readDirectory(int dirCluster, List<Long> offsets) throws IOException {
        List<Fat16Entry> out = new ArrayList<>();
        byte[] raw = new byte[32];
        for (long off : offsets) {
            if (!disk.read(off, raw, 32)) throw new IOException("read error");
            int first = raw[0] & 0xFF;
            if (first == 0x00) break;                       // end of directory
            if (first == 0xE5) continue;                    // deleted
            int attr = raw[11] & 0xFF;
            if ((attr & ATTR_VOLUME) != 0) continue;
            String name = dosNameOf(raw);
            if (name.equals(".") || name.equals("..")) continue;
            out.add(new Fat16Entry(name, (attr & ATTR_DIR) != 0, u32(raw, 28), u16(raw, 26), off));
        }
        return out;
    }

    private static List<String> splitPath(String path) {
        List<String> parts = new ArrayList<>();
        for (String p : path.split("[\\\\/]")) {
            if (!p.isEmpty()) parts.add(p);
        }
        return parts;
    }

    private static String join(String dir, String name) {
        return dir.isEmpty() ? name : dir + "\\" + name;
    }

    /** Checks a name and returns it in upper case, as DOS stores it. */
    static String toDosName(String name) throws IOException {
        String n = name.toUpperCase();
        int dot = n.lastIndexOf('.');
        String base = dot < 0 ? n : n.substring(0, dot);
        String ext = dot < 0 ? "" : n.substring(dot + 1);
        if (base.isEmpty() || base.length() > 8 || ext.length() > 3) {
            throw new IOException("not an 8.3 name: " + name);
        }
        for (char c : (base + ext).toCharArray()) {
            if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || ALLOWED.indexOf(c) >= 0)) {
                throw new IOException("character not allowed in a DOS name: " + name);
            }
        }
        return ext.isEmpty() ? base : base + "." + ext;
    }

    /**
     * A valid 8.3 name made from any file name: upper case, invalid characters removed,
     * and cut down to 8 + 3 characters. Throws if nothing is left.
     */
    public static String suggestDosName(String displayName) throws IOException {
        String n = displayName == null ? "" : displayName.toUpperCase();
        int dot = n.lastIndexOf('.');
        String base = dot <= 0 ? n : n.substring(0, dot);
        String ext = dot <= 0 ? "" : n.substring(dot + 1);
        base = keepAllowed(base);
        ext = keepAllowed(ext);
        if (base.length() > 8) base = base.substring(0, 8);
        if (ext.length() > 3) ext = ext.substring(0, 3);
        if (base.isEmpty()) throw new IOException("cannot make a DOS name from " + displayName);
        return ext.isEmpty() ? base : base + "." + ext;
    }

    private static String keepAllowed(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            if ((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || ALLOWED.indexOf(c) >= 0) sb.append(c);
        }
        return sb.toString();
    }

    private static byte[] dosName83(String dosName) {
        int dot = dosName.lastIndexOf('.');
        String base = dot < 0 ? dosName : dosName.substring(0, dot);
        String ext = dot < 0 ? "" : dosName.substring(dot + 1);
        byte[] out = new byte[11];
        java.util.Arrays.fill(out, (byte) ' ');
        for (int i = 0; i < base.length(); i++) out[i] = (byte) base.charAt(i);
        for (int i = 0; i < ext.length(); i++) out[8 + i] = (byte) ext.charAt(i);
        return out;
    }

    private static String dosNameOf(byte[] raw) {
        String base = new String(raw, 0, 8, java.nio.charset.StandardCharsets.ISO_8859_1).trim();
        String ext = new String(raw, 8, 3, java.nio.charset.StandardCharsets.ISO_8859_1).trim();
        return ext.isEmpty() ? base : base + "." + ext;
    }

    private static int u16(byte[] b, int off) {
        return (b[off] & 0xFF) | (b[off + 1] & 0xFF) << 8;
    }

    private static long u32(byte[] b, int off) {
        return (u16(b, off) & 0xFFFFL) | ((long) u16(b, off + 2) << 16);
    }

    private static void put16(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >> 8);
    }

    private static void put32(byte[] b, int off, long v) {
        put16(b, off, (int) (v & 0xFFFF));
        put16(b, off + 2, (int) ((v >>> 16) & 0xFFFF));
    }
}
