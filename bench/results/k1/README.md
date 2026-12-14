# K1: the node agent as a Kubernetes DaemonSet (V10 on k8s)

**Question.** V10 ran the node agent next to `docker run` containers in a systemd slice. Does the same agent,
unchanged in its rules, work as a DaemonSet on a Kubernetes node: finding JVM pods through the API server, mapping
them to their cgroups, and enforcing a node-level limit on the pods' QoS slice?

## What was built
- **Cluster.** k3s v1.37.3 single node on the test host (16 threads, 24 GB), `--docker` (cri-dockerd, so the
  local images are used as they are), traefik / servicelb / metrics-server disabled. Not a systemd service.
- **Discovery (`broker.py --discover-k8s ANNOTATION`).**
  - Every `--discover-s` the agent lists the running pods of its node (`spec.nodeName` = env `NODE_NAME`, downward
    API) through the API server with its service account (RBAC: pods get / list).
  - A pod is managed if it carries `jvmos.io/agent-port: "<port>"`; `jvmos.io/container` optionally names the JVM's
    container.
  - Host pid: the first process of `kubepods.slice/**/*pod<uid>.slice/*<container id>.scope`. The host's cgroup
    tree is mounted read-only at `/host/cgroup`; the pod has `hostPID`, so `/proc/<pid>` gives RSS.
  - The agent is reached on the pod IP (`agent()` takes `(host, port)`), not on 127.0.0.1.
  - Nothing else in the broker changed: the same `--hint`, `--admit-need`, serial / parallel, heap check.
- **DaemonSet** (`k8s/nodeagent.yaml`): image `jvmos-nodeagent:k1` (78.8 MB: the host's Python 3.12 on the local
  Ubuntu 24.04 run image, no download), `hostPID`, `system-node-critical`. The agent pod is **Guaranteed**
  (requests = limits = 64 MiB, 200m CPU), so it sits under `kubepods.slice` itself and not in the burstable slice it
  manages.
- **Services** (`k8s/workload.yaml`): V10 profile ab as 6 pods, image `jvmos-sbapp:v10` unchanged, pod network,
  app on 8080 and agent on 9100 of the pod IP.
  - 3 × E8 service `-Xmx700m`, 3 × report-heavy `-Xmx500m`.
  - Burstable QoS: request 256 Mi, limit 1 500 / 1 200 Mi, well above the heap, so per-pod limits never bind (0
    restarts in every run).
- **Node limit.** `memory.high` of `kubepods-burstable.slice`, set as a systemd runtime property (`MemoryHigh`,
  `MemoryMax=6000M`, `MemorySwapMax=0`). The slice is a systemd unit, so kubelet's periodic QoS update cannot reset
  the property. It was logged every 0.5 s and held in all runs. The slice also holds coredns (≈ 20 MiB).
- **Load.** LoadGen of V10 unchanged except that a target may be `host:port` (the pod IPs).
- Scripts: `k8s/build.sh`, `k8s/k1.sh POLICY [dur]` (env `MEMHIGH`, `TAG`), `k8s/k1-all.sh`, `k8s/k1-table.py`.

## Limits under test
Calibration with no limit: cgroup mean 1 944 MiB (from row 20), peak 2 706 MiB. V10: 2 021 / 2 883.
- moderate = (mean + peak) / 2 = **2 325 MiB** (V10: 2 452)
- tight = mean + 100 = **2 044 MiB** (V10: 2 121)

## Results (180 s each; batches completed = successful batches out of those requested, a + b)

| run | stall s | items / report errors | batches completed | batch p50 a / b (s) | items p99 a / b ms | cgroup mean / peak MiB | heap-check holds |
|---|---|---|---|---|---|---|---|
| calibration, no limit, no agent | 0 | 1 905 / 1 359 | 41 / 49 | 6.0 / 7.0 | 18 / 169 | 1 926 / 2 706 | – |
| moderate, none | 176.6 | 27 859 / 9 269 | 6 / 49 | – | 36 968 / 1 666 | 2 387 / 2 479 | – |
| moderate, serial | 0 | 0 / 0 | 30 / 49 | 28.2 / 23.6 | 18 / 86 | 1 713 / 1 912 | 0 |
| moderate, serial (repeat) | 0 | 0 / 0 | 31 / 49 | 34.0 / 25.2 | 6 / 118 | 1 712 / 1 897 | 0 |
| moderate, parallel + heap check | 0.1 | 0 / 0 | **41 / 49** | 28.0 / 24.3 | 10 / 96 | 1 791 / 2 188 | 57 |
| moderate, parallel + heap check (repeat) | 0 | 0 / 0 | **39 / 49** | 24.2 / 22.9 | 8 / 447 | 1 774 / 2 140 | 32 |
| tight, none | 190.1 | 30 391 / 10 210 | 0 / 49 | – | 51 281 / 34 470 | 2 138 / 2 209 | – |
| tight, serial | 0 | 0 / 0 | 30 / 49 | 26.5 / 25.7 | 8 / 181 | 1 686 / 1 896 | 0 |
| tight, parallel + heap check | 0.1 | 0 / 0 | 30 / 49 | 30.5 / 24.3 | 6 / 44 | 1 678 / 2 070 | 0 |

No pod restarted or was OOM-killed in any run.

## Findings
1. **The node agent works as a DaemonSet with its rules unchanged.** It found the 6 pods through the API server and
   mapped each to its host pid through the pod cgroup at its first discovery tick. It then applied V10b's rules to
   the pods' QoS slice.
   - With no policy, both limits collapse: 177 / 190 s of stall, 6 / 0 of 49 batches.
   - With a policy: ≤ 0.1 s of stall and 0 interactive errors at both limits.
2. **The V10 results reproduce on k8s.**
   - Moderate limit: parallel + heap check completes 39–41 of 49 batches vs 30–31 for serial (+30 %). V10 / V10b:
     44–47 vs 31 at a limit 127 MiB higher.
   - Tight limit: parallel = serial = 30 / 49. The reservation serialises by itself, as in V10.
   - The heap check held back 32–57 grants per run at the moderate limit.
3. **k8s per-pod limits do not see the second budget.** In the calibration run (no node limit, no agent), one
   report-heavy pod (`-Xmx500m`, limit 1 200 Mi) ran several heavy units at once in its own heap. From t = 70 s it
   stopped answering: almost all of the 3 264 failed requests are its timeouts. Its cgroup stayed far under its pod
   limit, so kubelet saw nothing: no OOM kill, no restart, and the pod stayed Running. This is V10b's failure, now under k8s. Requests / limits
   and the kubelet act on cgroup memory; only the in-JVM agent sees the heap.
   - With the agent, the same pod got at most what its heap could hold: 0 errors.
4. **The pod network is part of the control path.** In one run, one API list call failed (`Network is
   unreachable`, t = 133 s). The agent kept the pods it had and went on; the next tick succeeded. Agent calls to
   pod IPs never failed. A production agent should watch pods (`?watch=1`) instead of listing them every 2 s, and
   should reach the JVM agent over a local path (a Unix socket in a shared `emptyDir`, or `hostNetwork`).

## Limits
- One node (k3s, Docker runtime), 6 pods, 2 services, 180 s per run, 1–2 runs per cell.
- The node limit is `memory.high` on `kubepods-burstable.slice`, set from outside. Kubernetes has no node-level
  `memory.high` of its own; kubelet sets `memory.max` on `kubepods.slice` (allocatable). A product would either
  manage the burstable slice as here, or set `memory.high` per pod from the agent.
- The agent has `hostPID` and a read-only mount of the host cgroup tree: it needs no write access to cgroups,
  because it acts through the JVMs' agents (STAT / ADMIT / RECLAIM), not through cgroup knobs.
- The pods' readiness was not tied to the agent's admission: a queued heavy unit leaves the pod Ready.

## Next
- Watch API instead of polling; a Unix socket for the agent channel.
- Several nodes: the agent is per node, so nothing is shared; the scheduler and descheduler stay as they are.
- Expose the agent's queue (heavy units waiting) as a pod condition or metric, so the scheduler or HPA can see it.
