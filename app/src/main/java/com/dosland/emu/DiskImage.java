package com.dosland.emu;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/**
 * A disk: either a file on the phone (the app's disks, so writes are kept), or bytes in
 * memory (tests and tools). Reads and writes are synchronized because the emulator thread
 * and the UI thread can both reach the disk.
 */
public final class DiskImage {

    private final byte[] memory;          // in-memory disk, or null
    private final RandomAccessFile file;  // file-backed disk, or null
    private final long length;

    private DiskImage(byte[] memory, RandomAccessFile file, long length) {
        this.memory = memory;
        this.file = file;
        this.length = length;
    }

    /** An in-memory copy of the bytes: writes are lost when the machine is discarded. */
    public static DiskImage ofBytes(byte[] data) {
        return new DiskImage(data.clone(), null, data.length);
    }

    /** A disk backed by a file: every write goes to that file. */
    public static DiskImage ofFile(File f) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(f, "rw");
        return new DiskImage(null, raf, raf.length());
    }

    public long length() {
        return length;
    }

    /** Reads n bytes at off. Returns false if the range is outside the disk or I/O fails. */
    public synchronized boolean read(long off, byte[] buf, int n) {
        if (off < 0 || off + n > length) return false;
        if (memory != null) {
            System.arraycopy(memory, (int) off, buf, 0, n);
            return true;
        }
        try {
            file.seek(off);
            file.readFully(buf, 0, n);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Writes n bytes at off. Returns false if the range is outside the disk or I/O fails. */
    public synchronized boolean write(long off, byte[] buf, int n) {
        if (off < 0 || off + n > length) return false;
        if (memory != null) {
            System.arraycopy(buf, 0, memory, (int) off, n);
            return true;
        }
        try {
            file.seek(off);
            file.write(buf, 0, n);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** Closes the file, if this disk has one. */
    public synchronized void close() {
        if (file != null) {
            try {
                file.close();
            } catch (IOException ignored) {
            }
        }
    }
}
