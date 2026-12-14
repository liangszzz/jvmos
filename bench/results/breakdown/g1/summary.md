# g1  (MiB)

| item | idle | after reclaim | delta |
|---|---|---|---|
| host: QEMU RSS total | 189 | 347 | +158 |
| host: guest RAM resident | 144 | 302 | +158 |
| host: QEMU itself (rest) | 45 | 45 | +0 |
| guest: reserved before MemTotal (kernel image, memmap..) | 26 | 26 | +0 |
| guest: kernel (Slab+KernelStack+PageTables+Percpu) | 7 | 7 | +0 |
| guest: page cache (Cached) | 60 | 60 | +0 |
| guest: anon (AnonPages) | 33 | 48 | +15 |
| guest: MemFree | 868 | 853 | -15 |
| guest: free in blocks <2MiB (not reportable) | 2 | 139 | +137 |
| guest: free in blocks >=2MiB | 866 | 714 | -152 |
| => touched but free (host resident - guest used) | -12 | 131 | +143 |
| jvm: VmRSS | 61 | 78 | +16 |
| jvm: RssAnon | 33 | 48 | +15 |
| jvm: RssFile | 29 | 30 | +2 |
| jvm: NMT committed total | 90 | 84 | -7 |
| jvm:   NMT Java Heap | 17 | 16 | -1 |
| jvm:   NMT Thread | 1 | 2 | +0 |
| jvm:   NMT Code | 8 | 8 | +0 |
| jvm:   NMT GC | 37 | 37 | +0 |
| jvm:   NMT Symbol | 1 | 2 | +0 |
| jvm:   NMT Shared class space | 12 | 12 | +0 |
| jvm:   NMT Arena Chunk | 6 | 0 | -6 |
| jvm:   NMT Metaspace | 4 | 4 | +0 |

reclaim: ok gc_ms=15 used_mib=535->2 committed_mib=625->16
