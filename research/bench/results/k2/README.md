# K2: jvmos 0.1 end to end on k8s (Helm chart, watch API, Spring Boot starter)

**Question.** K1 ran the node agent as a DaemonSet with plain manifests. Discovery listed pods every 2 s, and the
services were loaded with `-javaagent` and reflection. Does the 0.1 packaging do the same job? 0.1 adds:
- a Helm chart;
- list + watch with bookmarks and relist on error;
- the example service on the Spring Boot starter, with no `-javaagent`. Heavy work is declared with
  `@HeavyWork` / `JvmosGate`.

## Setup
- k3s v1.37.3 single node (the K1 server, Docker runtime).
- `product/k8s/e2e.sh 2000M 120` does the following:
  - builds the node-agent image (`jvmos-nodeagent:0.1.0`) and the example image (`jvmos-example-sbapp:0.1.0`)
    locally, with no download;
  - installs `product/k8s/helm/jvmos-nodeagent` through k3s's helm-controller (`HelmChart` with the chart
    inlined);
  - creates 3 pods of `examples/sbapp-starter`. Each has `-Xmx600m`, limit 1500Mi and annotation
    `jvmos.io/agent-port: "9100"`;
  - sets `kubepods-burstable.slice` `memory.high` to 2000M;
  - runs 120 s of load: items, report and batch (`/api/batch?mb=300`, admitted through `JvmosGate`);
  - deletes `e2e3` at 60 s and recreates it.
- Two runs, the second after a fix to the script's chart packaging (it now uses a private temp dir instead of
  `/tmp`).

## Results (second run; the first gave nearly the same numbers: 17 admits, 31 heap-check holds, peak 1 457 MiB)

| check | result |
|---|---|
| chart installs, DaemonSet ready | yes, rollout < 10 s |
| discovery | one `k8s-list` at 0.9 s (3 pods), all 3 mapped to PIDs and agent ports at 10.1 s; no relist |
| pod deleted and recreated | e2e3 recreated at 65 s; the new pod found **from a watch event** at 81.4 s (new PID and IP), without a relist |
| admission | 17 admits, 30 holds by the heap check (`admit-heapfull`), 1 reclaim |
| e2e1, e2e2 (not recreated) | items 9 709 requests, report 1 170, batch 7: **0 errors** |
| e2e3 | errors only after it was deleted: the load generator keeps the old pod IP (2 403 items, 374 reports, 3 batches) |
| items / report latency | p99 5 / 21 ms |
| node memory | cgroup mean 827, peak 1 424 MiB under `memory.high` 2 000 MiB; 0 stall |

## Findings
1. **The 0.1 packaging does the K1 job.** The chart, the watch-based discovery and the starter-based service
   behave like K1's manifests, polling and `-javaagent`:
   - discovered in the first cycle;
   - heavy work admitted by need, with the heap check holding work that would not fit the pod's own heap;
   - 0 errors on the pods that stayed;
   - the node under its limit.
2. **Watch replaces polling.** One list at start-up; a recreated pod is picked up from its watch event. K1 had a
   failed API call in its 2 s poll; here there were no relists.
3. **The starter is enough.** Requests are marked in flight by the starter's filter. Batch work goes through
   `JvmosGate.call(mb, …)` and is rejected with 503 when the node refuses it (`@HeavyWork` endpoints also get `Retry-After`). The service needs no
   agent flag and no reflection.
4. **The 16 s gap is the pod's start-up.** It runs from recreate (65 s) to discovery (81 s): a new JVM and the
   readiness probe. The agent found the pod within one event of its agent port opening.

## Limits
- Single node, one run per configuration, one service type.
- The load generator has a fixed target list. A production client would go through a Service, so the e2e3 errors
  measure the test, not the system.
- `kubectl logs` of the agent is empty because the agent writes its events to the `logDir` volume
  (`events.csv`). The chart should also log to stdout.
