# K3: jvmos 0.2.0 end to end on k8s (elastic caches through the starter)

**Question.** K2 checked the 0.1 packaging. 0.2.0 adds elastic memory as a product feature:
- the starter backs Spring Cache (`@Cacheable`) with jvmos elastic Caffeine caches (`jvmos.cache.enabled=true`);
- the node agent runs with `kvBudget=cheap` and `priceUnit=rate` from the Helm values.

Does it work end to end, on the release artifacts, next to everything K2 checked?

## Setup
- k3s single node, as K2 (the K1 server).
- `product/k8s/e2e.sh 2000M 180` (run as root, as K2). It builds the 0.2.0 images locally:
  `jvmos-nodeagent:0.2.0`, and `jvmos-example-sbapp:0.2.0` from the 0.2.0 jars.
- It installs the chart through k3s's helm-controller with `policy: {kvBudget: cheap, priceUnit: rate}`.
- 3 pods of `examples/sbapp-starter`. Each has `-Xmx600m`, limit 1500Mi, and `memory.high` 2000M on the burstable slice.
- 0.2 addition: the example's `/api/product?id=` goes through `@Cacheable("products")`, a jvmos elastic cache
  (150 MiB bound, 5 ms simulated database read per miss).
- Load for 180 s: items, report and batch (`JvmosGate`), as K2, plus product reads
  (`PRODUCT_RPS=60` per pod, Zipf 0.9 over 200 000 keys). e2e3 is deleted at 95 s and recreated.

## Results
| check | result |
|---|---|
| chart 0.2.0 installs, DaemonSet ready | yes |
| discovery | one `k8s-list` at 0.9 s, all 3 pods mapped at 10.1 s; the recreated e2e3 found from a watch event at 116.3 s |
| admission | 47 admits, 3 holds by the heap check (`admit-heapfull`) |
| elastic memory | 189 `kvbudget` decisions on the three pods' caches; 0 heap shrinks |
| caches report to the agent | `elastic_mib`, `elastic_cheap_mib`, a known price (4.9 and 9.5 ms/s/MiB) and `mem_budget_mib` in each pod's `STAT` |
| e2e1, e2e2 (not recreated) | items 14 492, product 21 663, report 1 832, batch 20: **0 errors** |
| e2e3 | errors only after it was deleted (the load generator keeps the old pod IP, as in K2) |
| latency | items p99 4 ms, product p99 9 ms, report p99 20 ms |
| node memory | cgroup mean 1 036, peak 1 530 MiB under `memory.high` 2 000 MiB; 0 stall |

## Findings
1. **0.2.0 does everything 0.1 did** (K2): watch-based discovery, admission with the heap check, 0 errors on the
   pods that stayed, and the node under its limit.
2. **A cache becomes elastic memory with one property.** `@Cacheable` plus `jvmos.cache.enabled=true` is enough:
   - each pod's cache registered with its agent and reported its size, cold tail and price;
   - the node agent sent it budgets (189 decisions), with no code beyond the annotation.

## Limits
- The caches stayed small here (~6 MiB per pod): 180 s of product reads at 60/s fill only a small part of a 150 MiB
  bound. The node never had to take much from them. How much to take, and from whom, is measured in V13–V17, not
  here. K3 checks the wiring.
- Single node, one run, one service type; the load generator's fixed target list, as in K2.
