# jvmos 0.2.1 (2026-12-10)

A fix release, plus what V18 measured about 0.2 against external baselines. Read the maturity section before
adopting the elastic part.

## Maturity
jvmos is an **experimental research prototype**. Every result so far comes from:
- one node (a 16-thread CPU server, and one GPU workstation);
- synthetic load from our own load generator;
- a handful of services.

There are no external users yet.

**V18 compared jvmos against setups without it.** The load shifts between cache-heavy and batch-heavy phases;
each cell ran 5 times.
- **Admission (0.1) is what makes the node safe.**
  - Without it, a static cache of 200 MiB or more overflowed the JVM heap when batches overlapped, and batches
    were lost.
  - At 300 MiB, one run stalled the node for half an hour.
  - With admission, the same sizes ran every batch.
- **Elastic memory (0.2) did not beat a well-tuned static cache.**
  - Admission plus a hand-tuned 250 MiB cache: hit ratio 0.791 ± 0.000, every batch.
  - `kvBudget: cheap`, which needs no tuning: 0.771 ± 0.004, between the 200 and 250 MiB settings, every batch.
  - `services`: 0.559 ± 0.014, below a static 100 MiB cache (0.643).
- Its value today is that nobody has to pick the cache size; it does not use memory better. A load where the right
  size changes much more than here (or many more services per node) may change this; it is not shown yet.

Recommendation:
- Use admission (`policy.admission`, on by default) with sized caches; keep `kvBudget: "off"` (the default).
- Treat `kvBudget: cheap` as an alternative to tuning cache sizes by hand.
- Do not use `services`.

## Fixes
- **Spring Cache timing.** In 0.2.0, a miss of `@Cacheable` without `sync` was measured from the lookup to the
  `put` on the same thread. A miss with no `put` (an exception in the method, a `null` not cached, `unless`) left its
  record on the thread. A later `put` of the same key could then be timed from that old lookup.
  Now the record is dropped:
  - on the next hit;
  - on any `put`;
  - when the `put` comes more than 60 s later.
- **e2e (K3b).** The load goes through one Service per pod. A deleted and recreated pod gets its traffic back.
  K2 and K3 kept sending to the old pod IP: every error was on the deleted pod.
- The example's product value size is configurable (`jvmos.example.value-chars`). K3b uses 4 KiB values, so the
  caches fill and the node's shrink path runs on k8s.

## K3b (k3s, 0.2.1)
- Traffic goes through Services: errors only while e2e3 was gone (110–140 s, 1 069 of 141 159 requests), then 21 143
  requests to the recreated pod, all 200; 0 errors on the other pods.
- Caches of 47–59 MiB with known prices; 226 budget decisions; 23 holds by the heap check; 1 cache shrink to admit a
  batch: the 0.2 shrink path runs on k8s.
- Node peak 1 570 / 2 000 MiB. Details: `bench/results/k3b/README.md`; V18: `bench/results/v18/README.md`.

## Upgrading
Images, chart and Maven artifacts are 0.2.1; no configuration changes.
