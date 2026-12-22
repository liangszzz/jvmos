# Experiment E3: where does the residual memory sit?

`bench/mem-breakdown.sh NAME JOPTS` snapshots three layers at idle and ~20 s after load (400 MiB) + host RECLAIM:
host (QEMU `/proc/pid/smaps`: guest-RAM mapping vs the rest), guest kernel (`/proc/meminfo`, `/proc/buddyinfo`
read through the app's `/cat`), JVM (`/proc/self/status`, NMT summary through the agent's new `DCMD` command —
the jcmd-equivalent channel). Per-run tables: `*/summary.md`.

## Idle footprint (~190 MiB QEMU RSS)
| part | MiB | note |
|---|---|---|
| QEMU itself | 45 | binary, libs, slirp, device state |
| guest reserved (kernel image, struct page) | 26 | 1 GiB guest; scales with RAM size |
| guest kernel slab/stacks/page tables | 7 | |
| guest page cache | 60–77 | JRE files read from erofs: libjvm.so, CDS archive, modules |
| JVM anonymous | ~30 | heap 16 MiB + GC structures, code cache, metaspace (NMT committed 60–90) |

## Residual after reclaim (default reporting order 9 = 2 MiB)
| | G1 | ZGC |
|---|---|---|
| QEMU RSS, idle → after | 189 → 347 (+158) | 197 → 275 (+78) |
| guest free memory in blocks < 2 MiB | +137 | +61 |
| touched-but-free (host resident − guest used) | +143 | +81 |
| JVM anon growth | +15 | +12 |

**~90% of the residual is free guest memory fragmented below 2 MiB.** The guest has it free, the host still
backs it, and free page reporting ignores blocks smaller than its order (default `pageblock_order` = 9).
G1 fragments more than ZGC (G1 regions are 1 MiB here; ZGC uses 2 MiB pages).

## Fix: lower the reporting order (guest kernel arg `page_reporting.page_reporting_order=N`)
Breakdown runs, G1 (QEMU RSS idle → after):
| order | block | after | residual |
|---|---|---|---|
| 9 (default) | 2 MiB | 347 | +158 |
| 6 | 256 KiB | 262 | +73 |
| 3 | 32 KiB | 216 | **+26** |
| 0 | 4 KiB | 213 | +26 |

120 s on-demand runs (`bench/results/mem/e3-*`), end RSS / QEMU CPU:
| | order 9 | order 3 |
|---|---|---|
| G1 | 371 MiB / 2270 ms | **232 MiB** / 2240 ms |
| ZGC | 257 MiB / 3270 ms | **223 MiB** / 3140 ms |

No measurable CPU cost at this scale. **`run.sh` now defaults to order 3** (`PR_ORDER` to override).

## Caveats / not measured
- Host side: discarding 32 KiB pieces splits host transparent huge pages backing guest RAM; that can cost guest
  TLB/EPT performance under load. Not measured yet — needs a throughput benchmark, not an idle one.
- Single runs. Page cache (60–77 MiB of JRE files) is the next largest item: candidates are a smaller JRE, or
  sharing it across VMs (virtiofs DAX / shared read-only backing), which is the design's shared-JDK idea.
