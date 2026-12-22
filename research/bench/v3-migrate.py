#!/usr/bin/env python3
"""V3: live-migrate one jvmos VM (sbapp) to a second QEMU process on the same host, optionally under
traffic and with JVM cooperation, and record what QEMU reports.

Usage: v3-migrate.py TAG [--traffic S] [--at S] [--batch MB] [--pre reclaim|reclaim+drop|none]
                        [--fph] [--bw MBps] [--downtime MS] [--gc-before-switch]
  --traffic S : run LoadGen (E8 shape, 1 VM) for S seconds; migration starts at --at
  --batch MB  : start a /api/batch of MB MiB (held 20 s) just before the migration
  --pre       : before migrating, ask the guest agent to RECLAIM (and DROPCACHES), wait for reporting
  --fph       : virtio-balloon free-page-hint (QEMU skips pages the guest says are free)
  --gc-before-switch: when the migration is near its end (remaining < 64 MiB), ask the JVM for a young GC... (see code)
Output: one CSV line appended to results/v3/summary.csv + per-run log."""
import argparse, json, os, socket, subprocess, sys, time

J = str(__import__("pathlib").Path(__file__).resolve().parents[1])
RES = f"{J}/bench/results/v3"
os.makedirs(RES, exist_ok=True)
PORT, MPORT, DPORT, DMPORT, MIGPORT = 18099, 19199, 28099, 29199, 4444

class QMP:
    def __init__(self, path):
        for _ in range(200):
            try:
                self.s = socket.socket(socket.AF_UNIX); self.s.connect(path); break
            except OSError:
                time.sleep(0.05)
        self.f = self.s.makefile("rw")
        self.f.readline()
        self.cmd("qmp_capabilities")
    def cmd(self, name, **args):
        self.f.write(json.dumps({"execute": name, "arguments": args}) + "\n"); self.f.flush()
        while True:
            r = json.loads(self.f.readline())
            if "return" in r: return r["return"]
            if "error" in r: raise RuntimeError(f"{name}: {r['error']}")
    def hmp(self, line):
        return self.cmd("human-monitor-command", **{"command-line": line})

def agent(port, cmd, timeout=30):
    with socket.create_connection(("127.0.0.1", port), timeout=timeout) as s:
        s.sendall((cmd + "\n").encode()); return s.makefile().readline().strip()

def kv(reply):
    return dict(p.split("=", 1) for p in reply.split() if "=" in p)

def start(tag, role, port, mport, extra, env_extra):
    env = dict(os.environ, MEM="1G", PORT=str(port), MPORT=str(mport), SYSIMG=f"{J}/out/system-sb.erofs",
               JOPTS="-XX:+UseG1GC,-Xms16m,-Xmx700m,-XX:MinHeapFreeRatio=10,-XX:MaxHeapFreeRatio=20,"
                     "-javaagent:/app/jvmos-agent.jar,-XX:+ExplicitGCInvokesConcurrent", **env_extra)
    log = open(f"{RES}/{tag}.{role}.log", "w")
    return subprocess.Popen([f"{J}/run.sh"] + extra, env=env, stdout=log, stderr=subprocess.STDOUT,
                            stdin=subprocess.DEVNULL)

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("tag")
    ap.add_argument("--traffic", type=float, default=0)
    ap.add_argument("--at", type=float, default=20)
    ap.add_argument("--batch", type=int, default=0)
    ap.add_argument("--pre", default="none")
    ap.add_argument("--fph", action="store_true")
    ap.add_argument("--bw", type=int, default=125, help="MB/s (125 = 1 Gbit/s)")
    ap.add_argument("--downtime", type=int, default=300)
    ap.add_argument("--gc-before-switch", action="store_true")
    a = ap.parse_args()
    for p in ("src", "dst"):
        try: os.unlink(f"/tmp/v3-{p}.qmp")
        except OSError: pass
    glob = ["-object", "iothread,id=io0", "-global", "virtio-balloon-device.iothread=io0", "-global", "virtio-balloon-device.free-page-hint=on"] if a.fph else []
    src = start(a.tag, "src", PORT, MPORT, glob + ["-qmp", "unix:/tmp/v3-src.qmp,server=on,wait=off"], {})
    for _ in range(600):
        if b"JVMOS_APP_READY" in open(f"{RES}/{a.tag}.src.log", "rb").read(): break
        time.sleep(0.05)
    qs = QMP("/tmp/v3-src.qmp")
    lg = None
    t0 = time.time()
    if a.traffic:
        lg = subprocess.Popen(["java", f"{J}/bench/LoadGen.java", f"{RES}/{a.tag}", str(a.traffic), str(PORT)],
                              env=dict(os.environ, BATCH_GAP="100000"),
                              stdout=open(f"{RES}/{a.tag}.latency.txt", "w"), stderr=subprocess.STDOUT)
    time.sleep(max(0, a.at - (time.time() - t0)))
    if a.batch:
        subprocess.Popen(["curl", "-s", "-o", "/dev/null", "--max-time", "120",
                          f"http://127.0.0.1:{PORT}/api/batch?mb={a.batch}&secs=20"])
        time.sleep(4)          # batch has built (most of) its live set
    pre = ""
    if a.pre.startswith("reclaim"):
        pre = agent(MPORT, "RECLAIM")
        if "drop" in a.pre: agent(MPORT, "DROPCACHES")
        time.sleep(2)          # free page reporting hands the freed pages to the host
    st = kv(agent(MPORT, "STAT")); mem = kv(agent(MPORT, "MEM"))
    rss_before = int(open(f"/proc/{src.pid}/status").read().split("VmRSS:")[1].split()[0]) // 1024

    dst = start(a.tag, "dst", DPORT, DMPORT, glob + ["-qmp", "unix:/tmp/v3-dst.qmp,server=on,wait=off",
                                                    "-incoming", f"tcp:127.0.0.1:{MIGPORT}"], {})
    qd = QMP("/tmp/v3-dst.qmp")
    for q in (qs, qd):
        q.cmd("migrate-set-parameters", **{"max-bandwidth": a.bw * 1024 * 1024, "downtime-limit": a.downtime})
    tm = time.time()
    qs.cmd("migrate", uri=f"tcp:127.0.0.1:{MIGPORT}")
    gc_sent = False
    while True:
        m = qs.cmd("query-migrate")
        if m.get("status") in ("completed", "failed", "cancelled"): break
        ram = m.get("ram", {})
        if a.gc_before_switch and not gc_sent and ram.get("dirty-sync-count", 0) >= 2 and ram.get("remaining", 1 << 40) < 64 << 20:
            try: agent(MPORT, "DCMD gcRun", 5)   # with ExplicitGCInvokesConcurrent: young GC + concurrent cycle
            except OSError: pass
            gc_sent = True
        time.sleep(0.02)
    wall = time.time() - tm
    ram = m.get("ram", {})
    # switch traffic to the destination: free the ports on the source, forward them to the destination
    qs.cmd("quit"); src.wait(10)
    for p, gp in ((PORT, 8080), (MPORT, 9100)):
        qd.hmp(f"hostfwd_add n0 tcp:127.0.0.1:{p}-:{gp}")
    alive = "yes" if "heap_used_mib" in agent(MPORT, "STAT", 5) else "no"
    if lg: lg.wait()
    try: agent(MPORT, "DCMD gcRun", 2)
    except OSError: pass
    subprocess.run(["curl", "-s", "-o", "/dev/null", "--max-time", "2", f"http://127.0.0.1:{PORT}/api/exit"])
    try: dst.wait(10)
    except subprocess.TimeoutExpired: dst.kill()
    row = dict(tag=a.tag, status=m.get("status"), total_ms=m.get("total-time"), downtime_ms=m.get("downtime"),
               setup_ms=m.get("setup-time"), wall_s=round(wall, 2),
               transferred_mib=ram.get("transferred", 0) >> 20, normal_pages=ram.get("normal", 0),
               zero_pages=ram.get("duplicate", 0), dirty_syncs=ram.get("dirty-sync-count"),
               mbps=round(ram.get("mbps", 0), 0), src_rss_mib=rss_before,
               heap_used=st.get("heap_used_mib"), heap_committed=st.get("heap_committed_mib"),
               guest_free=mem.get("MemFree_mib"), guest_cached=mem.get("Cached_mib"),
               inflight_alloc=st.get("inflight_alloc_mib"), alive=alive, pre=pre.replace(",", ";"))
    path = f"{RES}/summary.csv"
    new = not os.path.exists(path)
    with open(path, "a") as f:
        if new: f.write(",".join(row) + "\n")
        f.write(",".join(str(v) for v in row.values()) + "\n")
    print(row)

if __name__ == "__main__":
    main()
