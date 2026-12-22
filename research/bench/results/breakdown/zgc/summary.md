# zgc  (MiB)

| item | idle | after reclaim | delta |
|---|---|---|---|
| host: QEMU RSS total | 197 | 275 | +78 |
| host: guest RAM resident | 152 | 230 | +78 |
| host: QEMU itself (rest) | 45 | 45 | +0 |
| guest: reserved before MemTotal (kernel image, memmap..) | 26 | 26 | +0 |
| guest: kernel (Slab+KernelStack+PageTables+Percpu) | 7 | 7 | +0 |
| guest: page cache (Cached) | 77 | 77 | +0 |
| guest: anon (AnonPages) | 30 | 42 | +12 |
| guest: MemFree | 853 | 855 | +3 |
| guest: free in blocks <2MiB (not reportable) | 1 | 61 | +61 |
| guest: free in blocks >=2MiB | 852 | 794 | -58 |
| => touched but free (host resident - guest used) | -19 | 61 | +81 |
| jvm: VmRSS | 64 | 87 | +23 |
| jvm: RssAnon | 30 | 42 | +12 |
| jvm: RssFile | 28 | 30 | +2 |
| jvm: NMT committed total | 60 | 50 | -11 |
| jvm:   NMT Java Heap | 18 | 16 | -2 |
| jvm:   NMT Thread | 1 | 2 | +0 |
| jvm:   NMT Code | 8 | 8 | +0 |
| jvm:   NMT Compiler | 7 | 0 | -7 |
| jvm:   NMT Internal | 1 | 1 | +0 |
| jvm:   NMT Symbol | 2 | 2 | +0 |
| jvm:   NMT Shared class space | 12 | 12 | +0 |
| jvm:   NMT Arena Chunk | 4 | 0 | -4 |
| jvm:   NMT Metaspace | 4 | 4 | +0 |
| jvm:   NMT GC | 0 | 1 | +1 |

reclaim: ok gc_ms=18 used_mib=454->6 committed_mib=478->478
