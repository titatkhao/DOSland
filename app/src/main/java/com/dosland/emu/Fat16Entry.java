package com.dosland.emu;

/** One directory entry of a FAT16 volume. A top-level class: d8 cannot dex nested classes. */
public final class Fat16Entry {
    /** The name as DOS shows it, for example "COMMAND.COM" or "DOS". */
    public final String name;
    public final boolean directory;
    public final long size;
    final int cluster;
    final long offset;   // byte offset of this 32-byte entry on the disk

    Fat16Entry(String name, boolean directory, long size, int cluster, long offset) {
        this.name = name;
        this.directory = directory;
        this.size = size;
        this.cluster = cluster;
        this.offset = offset;
    }
}
