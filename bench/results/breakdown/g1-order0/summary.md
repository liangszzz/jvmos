# g1-order0  (MiB)

| item | idle | after reclaim | delta |
|---|---|---|---|
| host: QEMU RSS total | 186 | 213 | +26 |
| host: guest RAM resident | 141 | 168 | +26 |
| host: QEMU itself (rest) | 45 | 45 | +0 |
| guest: reserved before MemTotal (kernel image, memmap..) | 26 | 26 | +0 |
| guest: kernel (Slab+KernelStack+PageTables+Percpu) | 7 | 7 | +0 |
| guest: page cache (Cached) | 60 | 60 | +0 |
| guest: anon (AnonPages) | 32 | 48 | +16 |
| guest: MemFree | 866 | 852 | -15 |
| guest: free in blocks <2MiB (not reportable) | 2 | 102 | +99 |
| guest: free in blocks >=2MiB | 864 | 750 | -114 |
| => touched but free (host resident - guest used) | -16 | -5 | +11 |
| jvm: VmRSS | 61 | 78 | +17 |
| jvm: RssAnon | 32 | 48 | +16 |
| jvm: RssFile | 29 | 30 | +2 |
| jvm: NMT committed total | 91 | 83 | -8 |
| jvm:   NMT Java Heap | 17 | 16 | -1 |
| jvm:   NMT Thread | 1 | 2 | +0 |
| jvm:   NMT Code | 8 | 8 | +0 |
| jvm:   NMT GC | 37 | 37 | +0 |
| jvm:   NMT Compiler | 5 | 0 | -5 |
| jvm:   NMT Symbol | 1 | 2 | +0 |
| jvm:   NMT Shared class space | 12 | 12 | +0 |
| jvm:   NMT Arena Chunk | 3 | 0 | -3 |
| jvm:   NMT Metaspace | 4 | 4 | +0 |

reclaim: ok gc_ms=17 used_mib=536->2 committed_mib=596->16
