# g1-order6  (MiB)

| item | idle | after reclaim | delta |
|---|---|---|---|
| host: QEMU RSS total | 189 | 262 | +73 |
| host: guest RAM resident | 144 | 217 | +73 |
| host: QEMU itself (rest) | 45 | 45 | +0 |
| guest: reserved before MemTotal (kernel image, memmap..) | 26 | 26 | +0 |
| guest: kernel (Slab+KernelStack+PageTables+Percpu) | 7 | 7 | +0 |
| guest: page cache (Cached) | 60 | 60 | +0 |
| guest: anon (AnonPages) | 33 | 49 | +15 |
| guest: MemFree | 866 | 851 | -15 |
| guest: free in blocks <2MiB (not reportable) | 2 | 211 | +209 |
| guest: free in blocks >=2MiB | 864 | 640 | -224 |
| => touched but free (host resident - guest used) | -14 | 44 | +58 |
| jvm: VmRSS | 62 | 79 | +17 |
| jvm: RssAnon | 34 | 49 | +15 |
| jvm: RssFile | 29 | 30 | +2 |
| jvm: NMT committed total | 91 | 83 | -8 |
| jvm:   NMT Java Heap | 17 | 16 | -1 |
| jvm:   NMT Thread | 1 | 2 | +0 |
| jvm:   NMT Code | 8 | 8 | +0 |
| jvm:   NMT GC | 37 | 37 | +0 |
| jvm:   NMT Compiler | 4 | 0 | -4 |
| jvm:   NMT Symbol | 1 | 1 | -0 |
| jvm:   NMT Shared class space | 12 | 12 | +0 |
| jvm:   NMT Arena Chunk | 4 | 0 | -4 |
| jvm:   NMT Metaspace | 4 | 4 | +0 |

reclaim: ok gc_ms=19 used_mib=569->2 committed_mib=652->16
