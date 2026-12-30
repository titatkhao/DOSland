#!/usr/bin/env python3
"""
Builds dosland-c.img: a 20 MB hard disk with MS-DOS 6.22 installed, used as drive C:.

Usage: make-c-drive.py <MS-DOS_6.22.iso> <dosland-boot.img> <output.img>

Layout (16 heads, 63 sectors per track, 260 cylinders = 262080 sectors, about 128 MB):
  LBA 0       master boot record with one active FAT16 partition (type 04)
  LBA 63      FAT16 volume: boot sector, two FATs, 512 root entries, data
  Root        IO.SYS, MSDOS.SYS (hidden system files, contiguous, so the boot code can
              load them), COMMAND.COM, CONFIG.SYS, AUTOEXEC.BAT, and the DOS directory
  C:\\DOS     the rest of the MS-DOS 6.22 utilities from the ISO

The boot code comes from the floppy's boot sector, with its BIOS Parameter Block
changed to describe this FAT16 volume.
"""
import struct
import sys

SECTOR = 512
HEADS = 16
SPT = 63
CYLINDERS = 260
TOTAL = HEADS * SPT * CYLINDERS          # 262080 sectors = about 128 MB
PART_START = SPT                         # partition begins at LBA 63
PART_SECTORS = TOTAL - PART_START
RESERVED = 1
NFATS = 2
ROOT_ENTRIES = 512
ROOT_SECTORS = ROOT_ENTRIES * 32 // SECTOR

CONFIG_SYS = b"FILES=30\r\nBUFFERS=20\r\nLASTDRIVE=Z\r\n"
AUTOEXEC_BAT = b"@ECHO OFF\r\nPATH=C:\\DOS\r\nPROMPT $p$g\r\n"

# ISO root files we do not install (not needed, or not valid DOS names).
SKIP = {"MOUSE.@@@", "CONFIG.SYS", "AUTOEXEC.BAT", "CD1.SYS", "CD2.SYS", "CD3.SYS", "CD4.SYS"}
ROOT_SYSTEM = ["IO.SYS", "MSDOS.SYS"]     # first, contiguous, hidden+system
ROOT_PLAIN = ["COMMAND.COM"]


def read_iso_root(path):
    """Returns {name: bytes} for the files in the ISO root directory."""
    with open(path, "rb") as f:
        def sector(n):
            f.seek(n * 2048)
            return f.read(2048)

        pvd = sector(16)
        root = pvd[156:190]
        lba = struct.unpack("<I", root[2:6])[0]
        size = struct.unpack("<I", root[10:14])[0]
        f.seek(lba * 2048)
        data = f.read(size)
        files = {}
        i = 0
        while i < len(data):
            n = data[i]
            if n == 0:
                i = (i // 2048 + 1) * 2048
                continue
            e = data[i:i + n]
            name = e[33:33 + e[32]].decode("latin1")
            flags = e[25]
            elba = struct.unpack("<I", e[2:6])[0]
            esz = struct.unpack("<I", e[10:14])[0]
            if name not in ("\x00", "\x01") and not flags & 2:
                f.seek(elba * 2048)
                files[name] = f.read(esz)
            i += n
        return files


def dos_name(name):
    """8.3 directory name: 'IO.SYS' -> b'IO      SYS'."""
    base, _, ext = name.upper().partition(".")
    if len(base) > 8 or len(ext) > 3:
        raise ValueError("not an 8.3 name: " + name)
    return base.ljust(8).encode("ascii") + ext.ljust(3).encode("ascii")


def dos_date_time():
    date = ((1994 - 1980) << 9) | (6 << 5) | 22
    time = (12 << 11) | (0 << 5) | 0
    return time, date


def entry(name83, attr, cluster, size):
    t, d = dos_date_time()
    return (name83 + bytes([attr]) + b"\x00" * 10 +
            struct.pack("<HHHI", t, d, cluster, size))


def fat_layout(spc):
    """FAT size in sectors and cluster count, for a given sectors-per-cluster."""
    fat = 1
    while True:
        data = PART_SECTORS - RESERVED - NFATS * fat - ROOT_SECTORS
        clusters = data // spc
        need = ((clusters + 2) * 2 + SECTOR - 1) // SECTOR
        if need <= fat:
            return fat, clusters
        fat = need


def pick_cluster_size():
    """Smallest cluster size that keeps the volume a valid FAT16 (4085 to 65524 clusters)."""
    for spc in (2, 4, 8, 16, 32, 64):
        fat, clusters = fat_layout(spc)
        if 4085 <= clusters <= 65524:
            return spc, fat, clusters
    raise SystemExit("volume size does not suit FAT16")


def build(iso_path, boot_path, out_path, blank=False):
    """Writes a disk. blank=True makes an empty data disk (D:) with no DOS on it."""
    iso = {} if blank else read_iso_root(iso_path)
    with open(boot_path, "rb") as f:
        floppy = f.read(SECTOR)
    if floppy[510:512] != b"\x55\xaa":
        raise SystemExit("floppy boot sector has no 55AA signature")

    if not blank:
        for name in ROOT_SYSTEM + ROOT_PLAIN:
            if name not in iso:
                raise SystemExit("ISO is missing " + name)

    SPC, fat_sectors, data_clusters = pick_cluster_size()
    img = bytearray(TOTAL * SECTOR)

    # --- master boot record: one active FAT16 partition --------------------
    e = 0x1BE
    img[e] = 0x80                                  # active
    img[e + 1:e + 4] = bytes([1, 1, 0])            # start CHS: head 1, sector 1, cylinder 0
    img[e + 4] = 0x04 if PART_SECTORS * SECTOR < 32 * 1024 * 1024 else 0x06   # FAT16
    img[e + 5:e + 8] = bytes([HEADS - 1, SPT | ((CYLINDERS - 1) >> 8 & 3) << 6, (CYLINDERS - 1) & 0xFF])
    struct.pack_into("<II", img, e + 8, PART_START, PART_SECTORS)
    img[510:512] = b"\x55\xaa"

    # --- boot sector: the floppy's boot code, with a FAT16 BPB ------------
    base = PART_START * SECTOR
    boot = bytearray(floppy)
    struct.pack_into("<H", boot, 0x0B, SECTOR)
    boot[0x0D] = SPC
    struct.pack_into("<H", boot, 0x0E, RESERVED)
    boot[0x10] = NFATS
    struct.pack_into("<H", boot, 0x11, ROOT_ENTRIES)
    # Sectors: 16-bit field if it fits, else the 32-bit one at 0x20.
    struct.pack_into("<H", boot, 0x13, PART_SECTORS if PART_SECTORS <= 0xFFFF else 0)
    boot[0x15] = 0xF8
    struct.pack_into("<H", boot, 0x16, fat_sectors)
    struct.pack_into("<H", boot, 0x18, SPT)
    struct.pack_into("<H", boot, 0x1A, HEADS)
    struct.pack_into("<I", boot, 0x1C, PART_START)
    struct.pack_into("<I", boot, 0x20, PART_SECTORS if PART_SECTORS > 0xFFFF else 0)
    boot[0x24] = 0x80                              # drive: first hard disk
    boot[0x25] = 0
    boot[0x26] = 0x29                              # extended boot signature
    struct.pack_into("<I", boot, 0x27, 0x444C4E44)  # volume serial
    boot[0x2B:0x36] = b"DOSLAND    "
    boot[0x36:0x3E] = b"FAT16   "
    img[base:base + SECTOR] = boot

    # --- FAT and data -------------------------------------------------------
    fat = [0] * (data_clusters + 2)
    fat[0] = 0xFFF8
    fat[1] = 0xFFFF
    next_cluster = [2]
    data_start = RESERVED + NFATS * fat_sectors + ROOT_SECTORS  # relative to partition
    data_base = base + data_start * SECTOR

    def alloc(payload):
        """Stores payload in a new contiguous chain of clusters; returns the first cluster."""
        if not payload:
            return 0
        n = (len(payload) + SPC * SECTOR - 1) // (SPC * SECTOR)
        first = next_cluster[0]
        if first + n > len(fat):
            raise SystemExit("disk is full")
        for i in range(n):
            c = first + i
            fat[c] = c + 1 if i < n - 1 else 0xFFFF
        off = data_base + (first - 2) * SPC * SECTOR
        img[off:off + len(payload)] = payload
        next_cluster[0] = first + n
        return first

    root_entries = []

    # System files first, contiguous, so the boot code can find IO.SYS and MSDOS.SYS.
    for name in ([] if blank else ROOT_SYSTEM):
        data = iso[name]
        root_entries.append(entry(dos_name(name), 0x07, alloc(data), len(data)))  # hidden, system, read-only
    for name in ([] if blank else ROOT_PLAIN):
        data = iso[name]
        root_entries.append(entry(dos_name(name), 0x20, alloc(data), len(data)))
    for name, data in ([] if blank else (("CONFIG.SYS", CONFIG_SYS), ("AUTOEXEC.BAT", AUTOEXEC_BAT))):
        root_entries.append(entry(dos_name(name), 0x20, alloc(data), len(data)))

    # The DOS directory: "." and ".." then every other utility from the ISO.
    dos_files = [] if blank else sorted(n for n in iso if n not in SKIP and n not in ROOT_SYSTEM + ROOT_PLAIN)
    entries_needed = 2 + len(dos_files)
    dir_bytes = entries_needed * 32
    dir_clusters = (dir_bytes + SPC * SECTOR - 1) // (SPC * SECTOR)
    dir_cluster = next_cluster[0]
    for i in range(dir_clusters):
        c = dir_cluster + i
        fat[c] = c + 1 if i < dir_clusters - 1 else 0xFFFF
    next_cluster[0] = dir_cluster + dir_clusters
    dir_entries = [
        entry(b".       " + b"   ", 0x10, dir_cluster, 0),
        entry(b"..      " + b"   ", 0x10, 0, 0),
    ]
    for name in dos_files:
        data = iso[name]
        dir_entries.append(entry(dos_name(name), 0x20, alloc(data), len(data)))
    dir_blob = b"".join(dir_entries)
    dir_off = data_base + (dir_cluster - 2) * SPC * SECTOR
    img[dir_off:dir_off + len(dir_blob)] = dir_blob

    root_entries.append(entry(dos_name("DOS"), 0x10, dir_cluster, 0))
    root_blob = b"".join(root_entries)
    root_off = base + (RESERVED + NFATS * fat_sectors) * SECTOR
    if len(root_blob) > ROOT_SECTORS * SECTOR:
        raise SystemExit("root directory is full")
    img[root_off:root_off + len(root_blob)] = root_blob

    # Both FAT copies.
    fat_bytes = b"".join(struct.pack("<H", v) for v in fat)
    fat_bytes = fat_bytes.ljust(fat_sectors * SECTOR, b"\x00")
    for copy in range(NFATS):
        off = base + (RESERVED + copy * fat_sectors) * SECTOR
        img[off:off + len(fat_bytes)] = fat_bytes

    with open(out_path, "wb") as f:
        f.write(img)
    used = next_cluster[0] - 2
    print("wrote %s: %d bytes, %d of %d clusters used, FAT %d sectors"
          % (out_path, len(img), used, data_clusters, fat_sectors))
    print("installed:", ", ".join(ROOT_SYSTEM + ROOT_PLAIN + ["CONFIG.SYS", "AUTOEXEC.BAT"]),
          "and DOS\\ with", len(dos_files), "files")


if __name__ == "__main__":
    # Usage: make-c-drive.py <iso> <floppy.img> <out.img>                 the C: drive (about 128 MB)
    #        make-c-drive.py --blank <size-MB> <floppy.img> <out.img>     an empty data drive (D:)
    args = sys.argv[1:]
    blank = False
    if args and args[0] == "--blank":
        blank = True
        size_mb = int(args[1])
        args = ["-"] + args[2:]     # no ISO is read for a blank disk
        # Choose the cylinder count so the disk is at least size_mb megabytes.
        cylinders = -(-size_mb * 1024 * 1024 // (HEADS * SPT * SECTOR))
        CYLINDERS = cylinders
        TOTAL = HEADS * SPT * CYLINDERS
        PART_SECTORS = TOTAL - PART_START
    if len(args) != 3:
        raise SystemExit(__doc__)
    build(args[0], args[1], args[2], blank=blank)
