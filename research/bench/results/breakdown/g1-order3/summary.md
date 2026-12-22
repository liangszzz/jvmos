# g1-order3  (MiB)

| item | idle | after reclaim | delta |
|---|---|---|---|
| host: QEMU RSS total | 190 | 216 | +26 |
| host: guest RAM resident | 145 | 172 | +26 |
| host: QEMU itself (rest) | 45 | 45 | +0 |
| guest: reserved before MemTotal (kernel image, memmap..) | 26 | 26 | +0 |
| guest: kernel (Slab+KernelStack+PageTables+Percpu) | 7 | 7 | +0 |
| guest: page cache (Cached) | 60 | 60 | +0 |
| guest: anon (AnonPages) | 32 | 48 | +16 |
| guest: MemFree | 865 | 851 | -13 |
| guest: free in blocks <2MiB (not reportable) | 3 | 234 | +231 |
| guest: free in blocks >=2MiB | 862 | 618 | -244 |
| => touched but free (host resident - guest used) | -14 | -1 | +13 |
| jvm: VmRSS | 61 | 79 | +18 |
| jvm: RssAnon | 32 | 48 | +16 |
| jvm: RssFile | 29 | 30 | +2 |
| jvm: NMT committed total | 90 | 84 | -6 |
| jvm:   NMT Java Heap | 17 | 16 | -1 |
| jvm:   NMT Thread | 1 | 1 | +0 |
| jvm:   NMT Code | 8 | 8 | +0 |
| jvm:   NMT GC | 37 | 37 | +0 |
| jvm:   NMT Symbol | 1 | 2 | +0 |
| jvm:   NMT Shared class space | 12 | 12 | +0 |
| jvm:   NMT Arena Chunk | 6 | 0 | -6 |
| jvm:   NMT Metaspace | 4 | 4 | +0 |

reclaim: ok gc_ms=15 used_mib=536->2 committed_mib=624->16
