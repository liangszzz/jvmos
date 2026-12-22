#!/usr/bin/env bash
# CPU quota of the whole application (jvmos.main.quota=cpu:N, percent of one CPU, shared by all its threads).
. "$(dirname "$(readlink -f "$0")")/abuse-lib.sh"
export SMP=4
run() { # run <label> <args...>: prints  single-spin ms, 4-parallel-spin ms (max), hello latency during the 4 spins (p50 / max ms)
  label=$1; shift
  boot -Djvmos.looplat=true "$@" || { bad "no boot ($label)"; return; }
  python3 - "$label" <<'PY'
import urllib.request, concurrent.futures as cf, time, sys, socket
def spin(n): return int(urllib.request.urlopen("http://127.0.0.1:18093/spin?iters=%d" % n, timeout=120).read().split()[0])
spin(20000000)  # warm up the JIT
import os
for _ in range(5): urllib.request.urlopen("http://127.0.0.1:18093/hello", timeout=60).read()   # warm: a first request links invokedynamic sites, which costs CPU of its own
if sys.argv[1] == "none":   # calibrate once, without a quota: about 300 ms of CPU work
    n = 100_000_000; t = spin(n); n = int(n * 300 / max(t, 1)); open("/tmp/cpu.n", "w").write(str(n))
n = int(open("/tmp/cpu.n").read()); t1 = spin(n)
with cf.ThreadPoolExecutor(8) as ex:
    futs = []
    for _ in range(4):
        futs.append(ex.submit(spin, n)); time.sleep(0.05)   # QEMU's user-mode forwarding drops SYNs that arrive in a burst
    lat = []
    t0 = time.time()
    while not all(f.done() for f in futs):
        s = time.time(); urllib.request.urlopen("http://127.0.0.1:18093/hello", timeout=30).read(); lat.append((time.time() - s) * 1000); time.sleep(0.05)
    t4 = max(f.result() for f in futs)
lat.sort()
print("RESULT %s single=%d ms, 4 parallel: slowest %d ms, wall %.0f ms; /hello (served by throttled app threads): p50 %.1f ms, max %.0f ms (%d samples)" % (sys.argv[1], t1, t4, (time.time() - t0) * 1000, lat[len(lat)//2], lat[-1], len(lat)))
open("/tmp/cpu.%s" % sys.argv[1], "w").write("%d %d %.1f" % (t1, t4, lat[-1]))
PY
  grep -E "cpu quota|app cpu group" $LOG | tail -2
  loop=$(grep "looplat" $LOG | sed -E "s/.*max ([0-9.]+) ms.*/\1/" | sort -n | tail -1); echo "$loop" > /tmp/cpu.loop.$label
  stop
}
run none
run c25 -Djvmos.main.quota=cpu:25 -Djvmos.stats=true
run c100 -Djvmos.main.quota=cpu:100
python3 - <<'PY'
none = list(map(float, open("/tmp/cpu.none").read().split())); c25 = list(map(float, open("/tmp/cpu.c25").read().split())); c100 = list(map(float, open("/tmp/cpu.c100").read().split()))
def chk(ok, msg):
    print(("  ok   " if ok else "  FAIL ") + msg); return 0 if ok else 1
f = 0
f += chk(none[1] < none[0] * 1.8, "no quota: 4 spins in parallel on 4 CPUs take about as long as one (%d vs %d ms)" % (none[1], none[0]))
f += chk(3.5 < c25[0] / none[0] < 8.0, "cpu:25: one spin takes 4x longer or a bit more, never less (%.1fx; interrupt time is charged too)" % (c25[0] / none[0]))
f += chk(3.2 < c100[1] / none[0] < 5.0, "cpu:100: four spins together get one CPU: slowest takes ~4x a single uncapped spin (%.1fx)" % (c100[1] / none[0]))
f += chk(c25[2] < 1000 and c100[2] < 1000, "fairness: a request is not starved by CPU hogs of the same application (/hello max %.0f ms with cpu:25, %.0f ms with cpu:100, 4 spinners running)" % (c25[2], c100[2]))
l25 = float(open("/tmp/cpu.loop.c25").read()); l100 = float(open("/tmp/cpu.loop.c100").read()); ln = float(open("/tmp/cpu.loop.none").read())
f += chk(l25 < 50 and l100 < 50, "the kernel packet loop stays responsive while the application is throttled (time to run a command: max %.1f ms with cpu:25, %.1f ms with cpu:100, %.1f ms with no quota)" % (l25, l100, ln))
open("/tmp/cpu.fails", "w").write(str(f))
PY
echo "FAILURES: $(cat /tmp/cpu.fails)"
