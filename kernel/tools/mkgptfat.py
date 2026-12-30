#!/usr/bin/env python3
"""mkgptfat.py OUT /PATH/IN/IMAGE=hostfile ... [+NAME=image ...]   A disk image with a GPT and one EFI system partition (FAT32)
holding the given files (8.3 names); each +NAME=image becomes a partition of its own after it. Needs no root and no mtools."""
import os, struct, sys, uuid, zlib

SEC, SPC, RESERVED, NFATS = 512, 8, 32, 2
CL = SEC * SPC

def short(name):
    base, _, ext = name.upper().partition(".")
    if not (0 < len(base) <= 8 and len(ext) <= 3):
        sys.exit("not an 8.3 name: " + name)
    return (base.ljust(8) + ext.ljust(3)).encode("ascii")

def entry(name11, attr, cluster, size):
    return struct.pack("<11sBBBHHHHHHHI", name11, attr, 0, 0, 0, 0x5821, 0x5821, cluster >> 16, 0, 0x5821, cluster & 0xffff, size)

def main():
    out, specs = sys.argv[1], [a.split("=", 1) for a in sys.argv[2:] if a[0] != "+"]
    parts = [a[1:].split("=", 1) for a in sys.argv[2:] if a[0] == "+"]
    tree = {}
    for dst, src in specs:
        *dirs, leaf = dst.strip("/").split("/")
        d = tree
        for x in dirs:
            d = d.setdefault(x, {})
        d[leaf] = src
    total = sum(os.path.getsize(s) for _, s in specs)
    part_sectors = max(total + (64 << 20), 300 << 20) // SEC   # FAT32 needs at least 65525 clusters
    fat_sectors = ((part_sectors // SPC + 2) * 4 + SEC - 1) // SEC
    data_start = RESERVED + NFATS * fat_sectors
    clusters = (part_sectors - data_start) // SPC
    part_lba = 2048
    end = part_lba + part_sectors
    placed = []                                                # name, first sector, length, file; on 1 MiB boundaries
    for name, src in parts:
        first, n = (end + 2047) // 2048 * 2048, (os.path.getsize(src) + 4095) // 4096 * 8
        placed.append((name, first, n, src))
        end = first + n
    disk_sectors = (end + 2048 + 2047) // 2048 * 2048
    fat = [0x0ffffff8, 0x0fffffff]

    f = open(out, "wb")
    f.truncate(disk_sectors * SEC)
    def at(sector, data):
        f.seek(sector * SEC)
        f.write(data)
    def alloc(n):
        first = len(fat)
        for i in range(n):
            fat.append(first + i + 1 if i < n - 1 else 0x0fffffff)
        if len(fat) > clusters + 2:
            sys.exit("partition too small")
        return first
    def cluster_sector(c):
        return part_lba + data_start + (c - 2) * SPC
    def put(data):
        c = alloc(max(1, (len(data) + CL - 1) // CL))
        at(cluster_sector(c), data)
        return c

    def directory(d, me, parent):
        ents = entry(b"JVMOS      ", 0x08, 0, 0) if me == 2 else entry(b".".ljust(11), 0x10, me, 0) + entry(b"..".ljust(11), 0x10, 0 if parent == 2 else parent, 0)
        for name, v in d.items():
            if isinstance(v, dict):
                c = alloc(1)
                directory(v, c, me)
                ents += entry(short(name), 0x10, c, 0)
            else:
                data = open(v, "rb").read()
                ents += entry(short(name), 0x20, put(data), len(data))
        assert len(ents) <= CL, "directory too big"
        at(cluster_sector(me), ents.ljust(CL, b"\0"))

    for _, first, _, src in placed:
        with open(src, "rb") as g:
            for i in range(0, os.path.getsize(src), 1 << 20):
                b = g.read(1 << 20)
                if b.count(0) != len(b):                       # holes stay holes
                    at(first + i // SEC, b)

    root = alloc(1)
    directory(tree, root, root)

    bpb = bytearray(SEC)
    bpb[:11] = b"\xeb\x58\x90MSWIN4.1"
    struct.pack_into("<HBHBHHBHHHII", bpb, 11, SEC, SPC, RESERVED, NFATS, 0, 0, 0xf8, 0, 63, 255, part_lba, part_sectors)
    struct.pack_into("<IHHIHH", bpb, 36, fat_sectors, 0, 0, root, 1, 6)
    struct.pack_into("<BBBI11s8s", bpb, 64, 0x80, 0, 0x29, 0x4a564d53, b"JVMOS      ", b"FAT32   ")
    bpb[510:] = b"\x55\xaa"
    info = bytearray(SEC)
    struct.pack_into("<I", info, 0, 0x41615252)
    struct.pack_into("<III", info, 484, 0x61417272, clusters + 2 - len(fat), len(fat))
    struct.pack_into("<I", info, 508, 0xaa550000)
    for base in (0, 6):
        at(part_lba + base, bpb)
        at(part_lba + base + 1, info)
    table = struct.pack("<%dI" % len(fat), *fat)
    for i in range(NFATS):
        at(part_lba + RESERVED + i * fat_sectors, table)

    esp = uuid.UUID("C12A7328-F81F-11D2-BA4B-00A0C93EC93B").bytes_le
    ents = struct.pack("<16s16sQQQ72s", esp, uuid.uuid4().bytes_le, part_lba, part_lba + part_sectors - 1, 0,
                       "jvmos".encode("utf-16-le"))
    linux = uuid.UUID("0FC63DAF-8483-4772-8E79-3D69D8477DE4").bytes_le
    for name, first, n, _ in placed:
        ents += struct.pack("<16s16sQQQ72s", linux, uuid.uuid4().bytes_le, first, first + n - 1, 0, name.encode("utf-16-le"))
    ents = ents.ljust(128 * 128, b"\0")
    disk_guid = uuid.uuid4().bytes_le
    def header(me, other, ents_lba):
        h = bytearray(struct.pack("<8sIIIIQQQQ16sQIII", b"EFI PART", 0x10000, 92, 0, 0, me, other, 34, disk_sectors - 34,
                                  disk_guid, ents_lba, 128, 128, zlib.crc32(ents)))
        struct.pack_into("<I", h, 16, zlib.crc32(bytes(h)))
        return h.ljust(SEC, b"\0")
    mbr = bytearray(SEC)
    struct.pack_into("<B3sB3sII", mbr, 446, 0, b"\x00\x02\x00", 0xee, b"\xff\xff\xff", 1, min(disk_sectors - 1, 0xffffffff))
    mbr[510:] = b"\x55\xaa"
    at(0, mbr)
    at(1, header(1, disk_sectors - 1, 2))
    at(2, ents)
    at(disk_sectors - 33, ents)
    at(disk_sectors - 1, header(disk_sectors - 1, 1, disk_sectors - 33))
    f.close()

main()
