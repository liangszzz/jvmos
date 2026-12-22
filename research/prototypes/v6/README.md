# V6: form B (JVM + in-process Linux kernel) vs form A (jvmos microvm) vs host

**Question (design doc §11, V6):** what does form B cost and gain for a real (small) TCP service, compared
with the form A baseline?

**Service** (`V6Server.java`): HTTP/1.1 keep-alive, `GET /item?id=N` → ~45-byte JSON from an in-memory
catalogue, one platform thread per connection. The same code on two socket backends:
- `jdk`: java.net sockets of the kernel the JVM runs on;
- `lkl`: sockets of LKL inside the JVM, through FFM (V5), on host TAP `lkltap0`.

**Configurations** (`bench.sh`; server pinned to host CPUs 2–3, load generator `V6Load.java` on CPUs 8–15,
closed loop, 15 s after 3 s warm-up, 2 runs each):
- **form B**: host JVM + LKL (`mem=64M`, no offloads) on a TAP;
- **form A**: jvmos microvm, 2 vCPUs, 512 MiB, JDK server, TAP + vhost-net (`run.sh TAP=vmtap0`);
- **host**: the JDK server directly on the host (no isolation, upper bound, loopback).

| | host | form A (microvm) | **form B (LKL)** |
|---|---|---|---|
| launch → first response | 84–90 ms | 235–243 ms | 244 ms (1 run 1247 ms) |
| idle RSS (whole server: JVM, or QEMU incl. guest) | 52 MiB | 170–172 MiB | **80 MiB** |
| 1 connection: rps / p50 / p99 | 31–38 k / 25–30 / 36–50 µs | 9.0–9.1 k / 110–111 / 133–146 µs | **14.1–14.2 k / 71–72 / 96–98 µs** |
| 8 connections: rps / p99 | 125–127 k / 101–104 µs | 42.8–43.2 k / 283–285 µs | **13.4–13.5 k / 1.05 ms** |
| 32 connections: rps / p99 | 116–117 k / 401–404 µs | 76.9–77.2 k / 746–753 µs | **13.3–13.6 k / 4.2–4.3 ms** |
| RSS after load | 283–285 MiB | 201–204 MiB | 294–295 MiB |

## Findings
1. **Per request, form B is cheaper than a VM:** at one connection it serves 1.55× the requests of the microvm,
   at 35 % lower p50 (71 vs 110 µs), because there is no VM exit or vhost wakeup per packet.
   It also needs less memory when idle (80 vs 170 MiB) and starts as fast.
2. **But it does not scale:** form B stays at ~13.5 k rps from 1 to 32 connections, while the microvm scales
   to 77 k and the host to 117–127 k. LKL is a **uniprocessor kernel**: all syscalls from all Java threads are
   serialised through its single CPU, so the service gets about one core of kernel work, whatever the number
   of threads. Latency then grows linearly with the queue (p99 4.3 ms at 32 connections).
3. Memory after load is not comparable as measured: the form B and host JVMs grew their heap on the 16-CPU
   host (default ergonomics), while the guest JVM sized its heap for a 512 MiB VM.

## Consequence for the design (decision point of §11)
Form B is **feasible and attractive per request** (latency, idle memory) but **blocked on scalability**: with
LKL as it is (no SMP), it is limited to about one core of networking. Before form B is worth pursuing:
- LKL with SMP, or one LKL instance per core with connections sharded across them (each an independent
  kernel: no shared socket table);
- or a syscall path that bypasses the kernel lock for the hot path (io_uring-like batching).
Until then, form A (microvm) remains the practical form; form B fits single-threaded, latency-sensitive services.

## Limits
2 runs; one tiny service; closed loop; no network offloads on either TAP side for LKL (they hang, V5); the host
configuration uses loopback, not a TAP. The one slow form B start (1.2 s) was not investigated.

## V6b: LKL sharded per core (`K` kernels in one JVM)

Each shard is a separate copy of liblkl.so loaded into the same JVM. It has its own kernel, its own TAP (lkltap{i}), and its own address (10.99.i.2). The client shards connections by address. Script: `prototypes/v6/shard-matrix.sh`, 2 runs per config:

| config | server CPUs | 1 conn | 8 conns | 32 conns | idle RSS | start |
|---|---|---|---|---|---|---|
| lkl K=1 | 2 | 13.8k | 13.4k | 13.3k | 80 MiB | 0.24–1.3 s |
| lkl K=2 | 2 | 14.1k | 22.5k | 18.2k | 97 MiB | 0.56 s |
| lkl K=4 | 2 | 13.6k | 20.9k | 21.1k | 131 MiB | 0.96 s |
| lkl K=4 | 4 | 14.3k | 33.8–37.5k | 33.0k | 131 MiB | 1.0 s |
| lkl K=8 | 4 | 14.4k | 35.6k | 36.1k | 198 MiB | 1.9 s |
| microvm 4 vCPU | 4 | 10.5k | 40.8–45.0k | 89.7–92.0k | 173 MiB | 0.25 s |
| host | 4 | 31.3k | 214k | 214k | 53 MiB | 0.09 s |

Conclusions:
- Sharding works, and nothing else in the server had to change. On 2 CPUs it gives x1.6–1.7; on 4 CPUs it gives x2.5–2.7 (~35k). Single-connection latency stays ahead of the VM (70 µs vs 95 µs).
- But with 4 CPUs and K>=4 it tops out at ~36k, which is 40% of the microvm's ~90k, and going from K=4 to K=8 gains almost nothing. So the bottleneck is no longer "one kernel = one CPU". It is now per-packet CPU cost: LKL's TAP path does user-space read/write plus a thread switch for every packet, which costs far more than vhost-net with virtio batching.
- Each shard costs ~17 MiB of RSS and ~0.24 s of startup (the kernels boot serially).
- Decision: sharding fixes form B's "flat at 1 CPU" problem but cannot catch the VM at high concurrency. The next lever is the packet path, not more shards: batch the LKL netdev (multi-packet read/write, or an AF_XDP/vhost-user backend), plus the offloads (currently hang). Form B fits low-concurrency, latency-sensitive, small-footprint services.

## V6c: packet-path attempts (negative results)

perf with K=4 on 4 CPUs at 32 connections: ~280k context switches/s at ~37k rps, i.e. **~23–28 host thread switches per request**. The hotspots are futex_wait and sem_post. LKL runs each kernel task (IRQ/softirq, the netdev poll thread, the woken user task) as a host thread, and every handoff of its single CPU is a semaphore sleep and wake.

| attempt (K=4, 4 CPUs) | 1 conn | 8 conns | 32 conns |
|---|---|---|---|
| baseline: one Java thread per connection, blocking syscalls | 14.7k | 42.0k | 34.8k |
| `lkl-ev`: one epoll event loop per shard, non-blocking accept4/recv/send | 9.7k | 23.2k | 27.8k |
| baseline + LKL_SPIN=200 (sem_trywait spin before sleeping) | 14.4k | 34.4k | 31.8k |
| baseline + LKL_SPIN=2000 | 14.6k | 28.6k | 29.0k |
| baseline + LKL_SPIN=20000 | 17.2k (p50 48 µs) | 11.4k | 11.0k |

- Event loop: still ~28 switches per request, which shows the switches come from LKL's internal handoffs, not from the Java threads. Syscalls per request go from 2 to 4 (epoll_pwait, recv, a recv returning EAGAIN, send), so it gets slower.
- Spinning: only helps the single connection (a huge spin gets p50 down to 48 µs). Under concurrency the spinning threads eat the CPU that the other shards need.
- Conclusion: you can't fix the packet path from outside LKL. You'd have to change LKL's own execution model: run the IRQ/softirq on the thread that already holds the CPU (direct run), or switch tasks by user-mode handoff instead of host threads, or busy-poll NAPI so the poll thread doesn't trigger an IRQ for every packet. That is changing a kernel port's scheduler, and it's a big job. `LKL_SPIN` (default 0, no behaviour change) and the `lkl-ev` mode are kept for reproducibility.
