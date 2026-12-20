#!/usr/bin/env python3
"""
jvmos host memory broker (prototype).

Watches host memory pressure and asks the JVM inside a VM to give memory back (RECLAIM via the
jvmos-agent control port) only when the host actually needs it -- instead of every JVM collecting
on a timer.

Pressure signal (first that applies):
  --budget MiB   : sum of the VMs' QEMU RSS above this is "pressure" (reproducible, for experiments)
  --psi PCT      : /proc/pressure/memory "some avg10" above PCT (real host signal)
  --avail MiB    : host MemAvailable below this
With --cg DIR (a cgroup v2 directory holding the VMs, e.g. a systemd slice with MemoryHigh) the
signals are read from that cgroup instead of the whole host (E7):
  --psi PCT      : share of the last --psi-window seconds in which some task of the cgroup stalled on
                   memory (delta of memory.pressure "some total"; reacts in ~1 s, avg10 lags ~10 s)
  --headroom MiB : memory.current above memory.high minus this (predictive: before anyone stalls)

Victim choice: among VMs that are not in cool-down, not busy (RSS grew > --busy-mib within the last
--busy-s seconds: a load is still running, its memory is live) and that grew since their last
successful reclaim, the one with the largest RSS above its own idle baseline.
Feedback: the agent reports how much heap a RECLAIM freed. If it freed little (the live set is
really in use, e.g. mid-load), that VM is backed off for longer -- a full GC that frees nothing
is pure cost.

Usage: broker.py --vm name:pid:mport [--vm ...] (--budget 900 | --psi 10 | --avail 2048)
                 [--interval 0.5] [--log events.csv]
"""
import argparse, socket, subprocess, sys, time

def rss_mib(pid):
    with open(f"/proc/{pid}/status") as f:
        for l in f:
            if l.startswith("VmRSS:"):
                return int(l.split()[1]) // 1024
    return 0

def psi_some_avg10():
    with open("/proc/pressure/memory") as f:
        for l in f:
            if l.startswith("some"):
                return float(l.split()[1].split("=")[1])
    return 0.0

class CgPsi:
    """Stall share over a sliding window from memory.pressure 'some total=' (microseconds)."""
    def __init__(self, cg, window):
        self.f, self.window, self.hist = f"{cg}/memory.pressure", window, []
    def pct(self):
        with open(self.f) as f:
            total = int(f.readline().split("total=")[1])
        now = time.time()
        self.hist = [(t, v) for t, v in self.hist if now - t <= self.window] + [(now, total)]
        (t0, v0), (t1, v1) = self.hist[0], self.hist[-1]
        return 0.0 if t1 == t0 else round(100.0 * (v1 - v0) / 1e6 / (t1 - t0), 1)

def cg_read(cg, name):
    with open(f"{cg}/{name}") as f:
        v = f.read().strip()
    return 1 << 50 if v == "max" else int(v)

def mem_available_mib():
    with open("/proc/meminfo") as f:
        for l in f:
            if l.startswith("MemAvailable:"):
                return int(l.split()[1]) // 1024
    return 1 << 30

def agent(port, cmd, timeout=30):
    # port: an int (agent on this host, V9-V11) or (host, port) (k8s: the pod's IP)
    addr = port if isinstance(port, tuple) else ("127.0.0.1", port)
    with socket.create_connection(addr, timeout=timeout) as s:
        s.sendall((cmd + "\n").encode())
        return s.makefile().readline().strip()

def parse_reclaim(reply):
    # "ok gc_ms=11 used_mib=535->2 committed_mib=625->16"
    kv = dict(p.split("=", 1) for p in reply.split()[1:] if "=" in p)
    used = [int(x) for x in kv.get("used_mib", "0->0").split("->")]
    comm = [int(x) for x in kv.get("committed_mib", "0->0").split("->")]
    return int(kv.get("gc_ms", 0)), used[0] - used[1], comm[0] - comm[1], int(kv.get("pause_ms", kv.get("gc_ms", 0)))

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--vm", action="append", default=[], help="name:pid:mport")
    ap.add_argument("--discover-label",
                    help="V10 node agent: manage every running docker container with this label (value = agent port); "
                         "the set is refreshed every --discover-s seconds, so containers may come and go")
    ap.add_argument("--discover-k8s", metavar="ANNOTATION",
                    help="k8s DaemonSet: running pods on this node (env NODE_NAME) carrying the annotation (agent port), "
                         "via the API server with the pod's service account; pid from the pod's cgroup (needs hostPID)")
    ap.add_argument("--cgroot", default="/sys/fs/cgroup", help="host cgroup v2 root as mounted in this container")
    ap.add_argument("--discover-s", type=float, default=2.0)
    ap.add_argument("--admit-parallel", action="store_true",
                    help="V10: grant several heavy units at once; each grant reserves need x factor until its JVM has grown "
                         "by that much or its heavy unit has finished (instead of --admit-serial)")
    ap.add_argument("--budget", type=int)
    ap.add_argument("--psi", type=float)
    ap.add_argument("--avail", type=int)
    ap.add_argument("--cg", help="cgroup v2 dir of the VMs: --psi / --headroom read from it")
    ap.add_argument("--psi-window", type=float, default=1.0)
    ap.add_argument("--headroom", type=int)
    ap.add_argument("--interval", type=float, default=0.5)
    ap.add_argument("--cooldown", type=float, default=5.0, help="s between requests to one VM")
    ap.add_argument("--backoff", type=float, default=8.0, help="s after a request that freed little")
    ap.add_argument("--settle", type=float, default=3.0,
                    help="s to wait after any request: free page reporting needs ~2 s to show in RSS")
    ap.add_argument("--min-gain", type=int, default=64, help="MiB a RECLAIM must free to count")
    ap.add_argument("--busy-s", type=float, default=2.0)
    ap.add_argument("--busy-mib", type=int, default=32)
    ap.add_argument("--regrow-mib", type=int, default=64,
                    help="after a successful reclaim, skip the VM until its RSS grows this much")
    ap.add_argument("--hint", action="store_true",
                    help="ask each candidate's agent (STAT) and skip JVMs with work in flight (E6)")
    ap.add_argument("--idle-ms", type=int, default=300, help="with --hint: required idle time")
    ap.add_argument("--max-held", type=int,
                    help="with --hint: instead of 'fully idle', accept a JVM whose in-flight work has allocated at "
                         "most this many MiB (STAT inflight_alloc_mib): continuous traffic is never idle (E8)")
    ap.add_argument("--admit-free", type=int,
                    help="E10 (needs --cg): one heavy-work slot per this many MiB below memory.high; "
                         "each VM may run its current heavy units plus the slots it is given")
    ap.add_argument("--admit-mode", choices=["queue", "reject"], default="queue")
    ap.add_argument("--admit-need", action="store_true",
                    help="E11: size each grant by the need the guest reports for its head-of-queue unit "
                         "(heavy_head_need_mib) plus --admit-margin, instead of fixed --admit-free slots")
    ap.add_argument("--admit-margin", type=int, default=64)
    ap.add_argument("--admit-ramp", type=float, default=6.0,
                    help="s a granted unit's need stays reserved (it allocates gradually)")
    ap.add_argument("--admit-factor", type=float, default=1.0,
                    help="V9b: reserve need x this (G1 commits more than the unit holds live)")
    ap.add_argument("--admit-serial", action="store_true",
                    help="V9b: grant a heavy unit only when no heavy unit is running or ramping anywhere")
    ap.add_argument("--stall-guard", type=float,
                    help="V9b (needs --cg): after any stall in the cgroup, grant no new heavy unit for S seconds")
    ap.add_argument("--agent-timeout", type=float, default=2.0, help="s for STAT / ADMIT (a throttled JVM answers late)")
    ap.add_argument("--drop-caches", type=float,
                    help="E12: under pressure, ask each VM to drop its guest page cache at most every S seconds")
    ap.add_argument("--kv-budget", action="store_true",
                    help="V11: units that report kv_host_mib get a memory budget (MEMBUDGET): it shrinks first when "
                         "free memory under memory.high is short of --kv-free + the next queued heavy unit's need")
    ap.add_argument("--kv-free", type=int, default=300, help="V11: MiB to keep free under memory.high")
    ap.add_argument("--heap-wait", type=float, default=0,
                    help="V19: with --kv-prio cheap, a heavy unit held this many s by its own JVM's heap may take that heap's "
                         "cache beyond its cold tail (as much as the unit needs); 0 = never")
    ap.add_argument("--kv-ai-floor", action="store_true",
                    help="V21: with --kv-prio ai or cheap, the AI's cap stays at least at what it holds (and may grow) "
                         "while free memory is above --kv-free, whatever heavy units are queued")
    ap.add_argument("--kv-min", type=int, default=32, help="V11: MiB of host tier always left to a unit")
    ap.add_argument("--kv-max", type=int, default=4096, help="V11: largest budget (heap + host tier) given")
    ap.add_argument("--kv-step", type=int, default=64, help="V11: MiB a budget grows per tick when memory is free")
    ap.add_argument("--kv-hyst", type=int, default=200, help="V11: MiB of extra free memory before a budget grows")
    ap.add_argument("--kv-prio", choices=["services", "ai", "cheap"], default="services",
                    help="V12: services = take KV back as needed (V11); ai = take only what the unit reports as cheap "
                         "(kv_cheap_mib: droppable within its spare compute); the rest of the deficit waits (admission queues). "
                         "V13: cheap = ai for any elastic memory (elastic_cheap_mib: e.g. a cache's cold tail)")
    ap.add_argument("--price-unit", choices=["rate", "oneoff"], default="rate",
                    help="V15b: rate = every unit in ms/s/MiB (kv_rate_ms_per_s_per_mib); oneoff = the AI's one-off "
                         "kv_cost_ms_per_mib against the caches' rate, as V13-V15 (control)")
    ap.add_argument("--log", default="-")
    a = ap.parse_args()
    if a.price_unit == "oneoff":
        global PRICE_KEYS
        PRICE_KEYS = ("elastic_cost_ms_per_mib", "kv_cost_ms_per_mib")
    if not (a.budget or a.psi is not None or a.avail or a.headroom is not None):
        ap.error("need --budget, --psi, --avail or --headroom")
    if a.headroom is not None and not a.cg:
        ap.error("--headroom needs --cg")
    cgpsi = CgPsi(a.cg, a.psi_window) if a.cg and a.psi is not None else None

    if not a.vm and not a.discover_label and not a.discover_k8s:
        ap.error("need --vm, --discover-label or --discover-k8s")
    vms = []
    for spec in a.vm:
        name, pid, port = spec.split(":")
        vms.append({"name": name, "pid": int(pid), "port": int(port), "base": None, "until": 0.0,
                    "hist": [], "floor": None})
    out = sys.stdout if a.log == "-" else open(a.log, "w", buffering=1)
    out.write("t_s,event,vm,total_rss_mib,signal,gc_ms,freed_used_mib,uncommitted_mib,pause_ms\n")
    t0 = time.time()
    hold = 0.0

    next_disc = 0.0
    while True:
        now = time.time()
        if (a.discover_label or a.discover_k8s) and now >= next_disc:
            next_disc = now + a.discover_s
            found = discover_k8s(a.discover_k8s, a.cgroot, out, now - t0) if a.discover_k8s else discover(a.discover_label)
            for name, pid, port in found:
                if not any(v["name"] == name and v["pid"] == pid for v in vms):
                    vms.append({"name": name, "pid": pid, "port": port, "base": None, "until": 0.0, "hist": [], "floor": None})
                    addr = f"{port[0]}:{port[1]}" if isinstance(port, tuple) else port
                    out.write(f"{now - t0:.1f},discovered,{name},,,,,,{pid}@{addr}\n")
        alive = [v for v in vms if _alive(v["pid"])]
        if not alive:
            if a.discover_label or a.discover_k8s:
                time.sleep(a.interval); continue
            break
        for v in alive:
            v["rss"] = rss_mib(v["pid"])
            v["base"] = v["rss"] if v["base"] is None else min(v["base"], v["rss"])
            v["hist"] = [(t, r) for t, r in v["hist"] if now - t <= a.busy_s] + [(now, v["rss"])]
            if v["floor"] is not None:
                v["floor"] = min(v["floor"], v["rss"])   # lowest RSS since the last reclaim
        total = sum(v["rss"] for v in alive)
        if a.budget:
            signal, pressure = total, total > a.budget
        elif a.headroom is not None:
            cur = cg_read(a.cg, "memory.current") >> 20
            signal = cur; pressure = cur > (cg_read(a.cg, "memory.high") >> 20) - a.headroom
        elif a.psi is not None:
            signal = cgpsi.pct() if cgpsi else psi_some_avg10(); pressure = signal > a.psi
        else:
            signal = mem_available_mib(); pressure = signal < a.avail

        if pressure and now >= hold:
            def busy(v):
                return v["rss"] - min(r for _, r in v["hist"]) > a.busy_mib
            def regrown(v):
                ref = v["base"] if v["floor"] is None else v["floor"]
                return v["rss"] - ref > a.regrow_mib
            if a.hint:
                # the guest says whether memory is held by work in flight; no RSS-trend guessing
                cands = []
                for v in alive:
                    if now < v["until"] or not regrown(v):
                        continue
                    try:
                        st = dict(p.split("=") for p in agent(v["port"], "STAT", 2).split())
                    except (OSError, ValueError):
                        continue
                    if a.max_held is not None:
                        ok_now = int(st.get("inflight_alloc_mib", 1 << 30)) <= a.max_held
                    else:
                        ok_now = int(st.get("inflight", 0)) == 0 and int(st.get("idle_ms", 0)) >= a.idle_ms
                    if ok_now:
                        cands.append(v)
            else:
                cands = [v for v in alive if now >= v["until"] and not busy(v) and regrown(v)]
            if cands:
                v = max(cands, key=lambda v: v["rss"] - v["base"])
                try:
                    gc_ms, freed, uncommitted, pause_ms = parse_reclaim(agent(v["port"], "RECLAIM"))
                except (OSError, ValueError) as e:
                    gc_ms = freed = uncommitted = pause_ms = -1
                    out.write(f"{now - t0:.1f},error,{v['name']},{total},{signal},,,{e}\n")
                ok = uncommitted >= a.min_gain      # only memory actually handed back counts
                v["until"] = time.time() + (a.cooldown if ok else a.backoff)
                if ok:
                    v["floor"] = v["rss"]
                hold = time.time() + a.settle
                out.write(f"{now - t0:.1f},{'reclaim' if ok else 'reclaim-wasted'},{v['name']},"
                          f"{total},{signal},{gc_ms},{freed},{uncommitted},{pause_ms}\n")
        if a.drop_caches and pressure:
            for v in alive:
                if now >= v.get("drop_at", 0):
                    v["drop_at"] = now + a.drop_caches
                    try:
                        r = agent(v["port"], "DROPCACHES", 5)
                        cached = dict(p.split("=", 1) for p in r.split() if "=" in p).get("Cached_mib", "")
                    except OSError:
                        cached = ""
                    out.write(f"{now - t0:.1f},dropcaches,{v['name']},{total},{signal},,,,{cached}\n")
        if a.stall_guard and a.cg:   # V9b: memory.pressure "some total" grew since the last tick -> freeze admission
            with open(f"{a.cg}/memory.pressure") as f:
                st_total = int(f.readline().split("total=")[1])
            if STALL[0] is not None and st_total > STALL[0]:
                if STALL[1] < now:
                    out.write(f"{now - t0:.1f},stall-freeze,,{total},{signal},,,,{(st_total - STALL[0]) // 1000}\n")
                STALL[1] = now + a.stall_guard
            STALL[0] = st_total
        if (a.admit_free or a.admit_need) and a.cg:
            admit(a, alive, out, now - t0)
        time.sleep(a.interval)

def discover(label):
    """V10: running docker containers carrying the label -> (name, host pid, agent port)"""
    try:
        ids = subprocess.run(["docker", "ps", "-q", "--filter", f"label={label}"], capture_output=True, text=True, timeout=5).stdout.split()
        if not ids:
            return []
        fmt = '{{.Name}} {{.State.Pid}} {{index .Config.Labels "' + label + '"}}'
        r = subprocess.run(["docker", "inspect", "-f", fmt] + ids, capture_output=True, text=True, timeout=5).stdout
        return [(n.lstrip("/"), int(p), int(port)) for n, p, port in (l.split() for l in r.splitlines() if l.strip()) if int(p) > 0]
    except (OSError, ValueError, subprocess.SubprocessError):
        return []

SA = "/var/run/secrets/kubernetes.io/serviceaccount"
K8S_WARNED = set()
WATCH = None

class K8sWatch:
    """0.1: the running pods of this node, kept by list + watch on the API server (instead of listing every
    --discover-s). A background thread lists once, then follows the watch stream (ADDED / MODIFIED / DELETED, with
    bookmarks); on any error or an expired resourceVersion (410) it lists again after a short pause. A pod that stops
    matching the field selector (not Running any more) arrives as DELETED."""
    def __init__(self, out, t0):
        import os, ssl, threading
        self.out, self.t0, self.pods, self.lock = out, t0, {}, threading.Lock()
        self.node = os.environ["NODE_NAME"]
        self.base = f"https://{os.environ['KUBERNETES_SERVICE_HOST']}:{os.environ.get('KUBERNETES_SERVICE_PORT', '443')}"
        self.ctx = ssl.create_default_context(cafile=f"{SA}/ca.crt")
        self.lists = self.events = 0
        threading.Thread(target=self.run, name="k8s-watch", daemon=True).start()

    def _open(self, query, timeout):
        import urllib.request
        tok = open(f"{SA}/token").read().strip()          # projected tokens rotate: read it for every request
        url = f"{self.base}/api/v1/pods?fieldSelector=spec.nodeName%3D{self.node},status.phase%3DRunning{query}"
        return urllib.request.urlopen(urllib.request.Request(url, headers={"Authorization": f"Bearer {tok}"}),
                                      context=self.ctx, timeout=timeout)

    def run(self):
        import json
        while True:
            try:
                d = json.load(self._open("", 10))
                with self.lock:
                    self.pods = {p["metadata"]["uid"]: p for p in d["items"]}
                rv = d["metadata"]["resourceVersion"]; self.lists += 1
                self.out.write(f"{time.time() - self.t0:.1f},k8s-list,,,,,,,{len(d['items'])}\n")
                while True:
                    r = self._open(f"&watch=1&allowWatchBookmarks=true&timeoutSeconds=300&resourceVersion={rv}", 330)
                    for line in r:
                        ev = json.loads(line); typ, obj = ev["type"], ev["object"]
                        if typ == "ERROR":
                            raise ValueError(f"watch error {obj.get('code')} {obj.get('reason')}")
                        rv = obj["metadata"]["resourceVersion"]
                        if typ == "BOOKMARK":
                            continue
                        self.events += 1
                        with self.lock:
                            if typ == "DELETED":
                                self.pods.pop(obj["metadata"]["uid"], None)
                            else:
                                self.pods[obj["metadata"]["uid"]] = obj
            except Exception as e:   # network, 410 Gone, token: list again
                self.out.write(f"{time.time() - self.t0:.1f},k8s-relist,,,,,,,{str(e)[:80]}\n")
                time.sleep(1)

    def snapshot(self):
        with self.lock:
            return list(self.pods.values())

def discover_k8s(annotation, cgroot, out, t):
    """K1 (DaemonSet node agent): the pods of this node that carry `annotation` (value: the agent port; optional
    jvmos.io/container names the JVM's container, default the first) -> (namespace/pod, host pid, (pod IP, port)).
    The API server gives pod IP, uid and container id; the host pid is the first process of the container's
    cgroup (kubepods.slice/.../*pod<uid>.slice/*<container id>.scope), which needs hostPID and the host's
    cgroup tree mounted at `cgroot`."""
    import glob
    global WATCH
    if WATCH is None:
        WATCH = K8sWatch(out, time.time() - t)
    res = []
    for p in WATCH.snapshot():
        md, st = p["metadata"], p.get("status", {})
        ann = md.get("annotations", {})
        if annotation not in ann or not st.get("podIP") or md.get("deletionTimestamp"):
            continue
        want = ann.get("jvmos.io/container")
        cs = [c for c in st.get("containerStatuses", []) if c.get("ready") or c.get("state", {}).get("running")]
        c = next((c for c in cs if want is None or c["name"] == want), None)
        if c is None or "://" not in c.get("containerID", ""):
            continue
        cid = c["containerID"].split("://", 1)[1]
        uid = md["uid"].replace("-", "_")
        procs = glob.glob(f"{cgroot}/kubepods.slice/**/*pod{uid}.slice/*{cid}.scope/cgroup.procs", recursive=True)
        try:
            pid = int(open(procs[0]).read().split()[0])
        except (IndexError, OSError, ValueError):
            if cid not in K8S_WARNED:
                K8S_WARNED.add(cid); out.write(f"{t:.1f},discover-nocgroup,{md['namespace']}/{md['name']},,,,,,{cid[:12]}\n")
            continue
        res.append((f"{md['namespace']}/{md['name']}", pid, (st["podIP"], int(ann[annotation]))))
    return res

PAR = []   # V10 --admit-parallel: [vm name, rss at grant, reserved MiB]
RES = []   # E11: (expiry, MiB) reserved for granted units still allocating
STALL = [None, 0.0]   # V9b: last memory.pressure total (us), admission frozen until

def admit(a, alive, out, t):
    """Admission control (E10). Memory below memory.high is split into slots of --admit-free MiB (about
    what one heavy unit may need). Each VM may keep its running heavy units and gets new slots, VMs with
    queued work first. Reclaim cannot help when the memory is live; this keeps the sum of live work under
    the limit instead of letting every VM stall."""
    free = (cg_read(a.cg, "memory.high") - cg_read(a.cg, "memory.current")) >> 20
    slots = max(0, free // a.admit_free) if a.admit_free else 0
    st = {}
    for v in alive:
        try:
            r = agent(v["port"], "STAT", a.agent_timeout)
            d = dict(p.split("=", 1) for p in r.split() if "=" in p)
        except (OSError, ValueError):
            continue
        if "heavy_queued" in d and "heavy_running" in d:
            st[v["name"]] = d
        else:
            out.write(f"{t:.1f},admit-badstat,{v['name']},,,,,,{r[:80]!r}\n")
    if a.kv_budget:
        kv_budget(a, st, alive, out, t, free)
    order = sorted(st, key=lambda n: (-int(st[n]["heavy_queued"]), int(st[n]["heavy_running"])))
    if a.admit_need:   # E11: grant exactly what the head unit needs; reserve it while it ramps up
        now = time.time()
        RES[:] = [(e, m) for e, m in RES if e > now]
        budget = free - sum(m for _, m in RES)
        if a.admit_parallel:   # V10: a grant stays reserved (minus what its JVM has already grown) until its unit is done
            rss = {v["name"]: v["rss"] for v in alive}
            keep = []
            for name, rss0, mib in PAR:
                running = int(st.get(name, {}).get("heavy_running", 0))
                left = mib - max(0, rss.get(name, rss0) - rss0)
                if running > 0 and left > 0 and name in rss:
                    keep.append([name, rss0, mib])
                    budget -= left
            PAR[:] = keep
    for n in order:
        v = next(x for x in alive if x["name"] == n)
        if int(st[n]["heavy_queued"]) == 0:
            HELDAT.pop(n, None)       # V19: nothing waiting: the next hold starts a new wait
        if a.admit_need:
            need = int(int(st[n].get("heavy_head_need_mib", 0)) * a.admit_factor) + a.admit_margin
            give = 1 if int(st[n]["heavy_queued"]) > 0 and budget >= need else 0
            if give and a.admit_parallel and "heap_max_mib" in st[n]:
                # V10b: a grant must also fit the JVM's own heap: live data after the last GC + what this JVM was
                # already granted and is still allocating + the head unit's need, within 90 % of -Xmx. Otherwise
                # two heavy units in one small heap thrash in GC (V10: a 500 MiB container hung for 80 s).
                held = sum(m for x, _, m in PAR if x == n)
                raw = int(st[n].get("heavy_head_need_mib", 0))
                over = int(st[n]["live_after_gc_mib"]) + held + raw - 0.9 * int(st[n]["heap_max_mib"])
                if over > 0:
                    give = 0
                    out.write(f"{t:.1f},admit-heapfull,{n},,{st[n]['live_after_gc_mib']},{held},{raw},,{st[n]['heap_max_mib']}\n")
                    HELDAT.setdefault(n, time.time())
                    heap_shrink(a, n, st[n], int(over) + 32, alive, out, t, time.time() - HELDAT[n])
                else:
                    HELDAT.pop(n, None)
            if give and a.admit_serial and (RES or any(int(st[x]["heavy_running"]) > 0 for x in st)):
                give = 0      # V9b: one heavy unit in the whole cgroup at a time, until it has finished
            if give and time.time() < STALL[1]:
                give = 0
            if give:
                budget -= need
                if a.admit_parallel:
                    PAR.append([n, v["rss"], need])
                else:
                    RES.append((now + a.admit_ramp, need))
        else:
            give = 1 if slots > 0 else 0
            slots -= give
        limit = int(st[n]["heavy_running"]) + give
        if v.get("limit") != limit:
            try:
                agent(v["port"], f"ADMIT {limit} {a.admit_mode}", a.agent_timeout)
            except OSError as e:   # V9: a throttled JVM may not answer in time; retry on the next tick
                out.write(f"{t:.1f},admit-error,{n},,{free},{limit},,,{e}\n")
                continue
            v["limit"] = limit
            out.write(f"{t:.1f},admit,{n},,{free},{limit},{st[n]['heavy_queued']},,\n")

KVB = {}   # V11: unit name -> budget (MiB) last sent
PEND = {}  # V13: unit name -> (time, RSS at the cut, MiB ordered released): on-heap memory leaves RSS only after a GC

def kv_budget(a, st, alive, out, t, free):
    """V11: off-heap memory a unit can give back with a known cost (an AI service's KV host tier: a dropped
    conversation recomputes when its user returns) is the first thing the node takes back, before RECLAIM
    and before heavy units have to queue. The unit's budget covers its heap (committed) + host tier."""
    kv = [n for n in st if "kv_host_mib" in st[n] or "elastic_mib" in st[n]]
    if not kv:
        return
    rss = {v["name"]: v["rss"] for v in alive}
    held = sum(max(0, m - max(0, rss.get(x, r0) - r0)) for x, r0, m in PAR)   # grants still allocating (parallel mode)
    want = a.kv_free
    nxt = [int(int(st[n].get("heavy_head_need_mib", 0)) * a.admit_factor) + a.admit_margin
           for n in st if int(st[n].get("heavy_queued", 0)) > 0]
    if nxt:
        want += max(nxt)                                         # room for the next heavy unit to be admitted
    deficit = want - (free - held)
    # V13: what was ordered released but has not left the unit's RSS yet counts as coming (else the broker cuts again
    # while the GC is still running, and overshoots: the first V13 run took caches down to ~85 MiB)
    now = time.time()
    for n0 in list(PEND):
        t0, r0, mib = PEND[n0]
        left = mib - max(0, r0 - rss.get(n0, r0))
        if now - t0 > 15 or left <= 0:
            del PEND[n0]
        else:
            deficit -= left
    # V13: several elastic units: take from the cheapest first (price reported by each unit)
    kv.sort(key=lambda n: price(st[n]))
    plan = services_plan(a, st, kv, deficit) if a.kv_prio == "services" and deficit > 32 else None
    for n in kv:
        heap, host, cheap = elastic(st[n])
        cur = KVB.get(n, int(st[n].get("mem_budget_mib", 0)) or a.kv_max)
        before = min(cur, heap + host)
        if a.kv_prio in ("ai", "cheap") and cheap is not None:
            # V12: the AI's KV is protected except what it reports as cheap (droppable within its spare compute).
            # MEMBUDGET is a cap, so the cap follows the AI's current size: it is cut by the cheap part when the node
            # is short, and otherwise keeps --kv-step of room to grow (a cap left at an early, small size would
            # drop every conversation that goes idle later).
            # V12b: the protection ends when the slice stalls. The AI is in the slice too: once memory.high throttles
            # it, its turns slow, its spare compute (so its cheap part) goes to 0, and nothing is ever taken (the 7B
            # busy-GPU AI-first run thrashed for hours). Then the broker takes what is needed, as services first.
            stalling = STALL[1] > now
            if a.kv_ai_floor and not stalling and "kv_host_mib" in st[n]:   # the AI only; caches as before
                # V21: a queued heavy unit does not shrink or freeze the AI while the slice has headroom. Without
                # this the deficit (--kv-free + the next unit's need x admit-factor) stayed positive through the
                # batch window although 400-900 MiB were free; the AI's cap was cut to its cheap part or held a few
                # MiB above its use, and it dropped conversations (V19c kv-cheap: ~35 recomputes, AI p95 9.3 s vs
                # 1.4 s with a static 320 MiB bound). Here the AI's cap never goes below what it holds unless free
                # memory is under --kv-free, and it grows by up to --kv-step while free memory stays above it.
                # Admission still decides when the heavy unit runs; the services' caches still pay the deficit.
                short = a.kv_free - (free - held)
                take = min(short, cheap) if short > 32 else 0
                new = heap + host - take if take else heap + host + max(0, min(a.kv_step, -short))
                new = max(heap + a.kv_min, min(a.kv_max, new))
                deficit -= take
            else:
                lim = deficit if stalling else cheap
                take = min(max(deficit, 0), lim) if deficit > 32 else 0
                new = min(a.kv_max, heap + host - take if take else heap + host + a.kv_step)
                new = max(heap + a.kv_min, new)
                deficit -= take
        elif plan is not None:
            if plan.get(n, 0) < 16:
                continue
            # from what the unit holds now: under an older, lower cap a batch that grew this JVM's heap would be
            # charged to its cache a second time (its room was already in the deficit) - V17 run 2: caches at ~60 MiB
            new = max(heap + a.kv_min, heap + host - plan[n])
        elif deficit > 32:
            new = max(heap + a.kv_min, min(cur, heap + host) - deficit)
            deficit -= max(0, min(cur, heap + host) - new)
        elif deficit < -a.kv_hyst and cur < a.kv_max:
            # V17: grow from what the unit holds now, not from the last cap. The cap covers the heap too: a batch that
            # grows its JVM's heap under an old cap squeezes the cache in that JVM, though the node has room (V15b:
            # caches at 31 MiB with 650+ MiB free on the slice)
            new = min(a.kv_max, max(cur, heap + host) + min(a.kv_step, -deficit - a.kv_hyst))
        elif n not in KVB:
            new = cur
        else:
            continue
        if n in KVB and abs(new - KVB[n]) < 16:
            continue
        port = next(v["port"] for v in alive if v["name"] == n)
        try:
            agent(port, f"MEMBUDGET {new}", a.agent_timeout)
        except OSError as e:
            out.write(f"{t:.1f},kvbudget-error,{n},,{free},,,,{e}\n")
            continue
        KVB[n] = new
        if new < before - 16:
            PEND[n] = (time.time(), rss.get(n, 0), before - new)
        out.write(f"{t:.1f},kvbudget,{n},,{free},{new},{host},{heap},{want}\n")

def services_plan(a, st, kv, deficit):
    """V17: what services first takes from each unit (MiB), in three passes:
    1. every unit's cheap part (its cold tail, droppable KV), cheapest unit first;
    2. the rest from units with a known price, cheapest first;
    3. what is still missing from units whose price is unknown, in proportion to what each can give.
    Before V17 the whole deficit came from the first unit in price order. Early in a run every price is still
    unknown, so that was simply the first unit in the list: V17's first run cut one cache from 331 to 32 MiB at
    12 s, into its hot set, while the two others kept 399 MiB."""
    room, plan = {}, {}
    for n in kv:
        heap, host, _ = elastic(st[n])
        room[n] = max(0, host - a.kv_min)
        plan[n] = 0
    left = deficit
    for n in kv:
        c = elastic(st[n])[2] or 0
        t = min(left, c, room[n])
        plan[n] += t; left -= t
    known = [n for n in kv if price(st[n]) != float("inf")]
    for n in known:
        t = min(left, room[n] - plan[n])
        plan[n] += t; left -= t
    unk = [n for n in kv if n not in known]
    tot = sum(room[n] - plan[n] for n in unk)
    if left > 0 and tot > 0:
        share = min(1.0, left / tot)
        for n in unk:
            plan[n] += int((room[n] - plan[n]) * share)
    return plan

def elastic(d):
    """(fixed MiB, elastic MiB, cheap MiB or None) of a unit: V11-V12 report an AI's KV host tier (kv_*, its heap is
    the fixed part); V13 reports any elastic memory (elastic_*, e.g. an on-heap cache, with the heap minus the cache
    as fixed_mib)."""
    if "elastic_mib" in d:
        c = d.get("elastic_cheap_mib")
        return int(d.get("fixed_mib", 0)), int(d["elastic_mib"]), None if c is None else int(c)
    c = d.get("kv_cheap_mib")
    return int(d.get("heap_committed_mib", 0)), int(d["kv_host_mib"]), None if c is None else int(c)

PRICE_KEYS = ("elastic_cost_ms_per_mib", "kv_rate_ms_per_s_per_mib", "kv_cost_ms_per_mib")

def price(d):
    """V15b: one unit for every elastic unit, ms of extra work per second per MiB given back. A cache reports it
    (elastic_cost_ms_per_mib: hit ratio lost x requests/s x load ms); an AI reports it as kv_rate_ms_per_s_per_mib
    (one-off read or recompute cost / expected time to return). kv_cost_ms_per_mib (one-off, V12-V15) is only a
    fallback for an older engine: it is not in the same unit. --price-unit oneoff sorts as V13-V15 did (the AI's
    one-off cost against the caches' rate), for a control run (V16).
    V17: a negative price is unknown (a cache with too few samples for its miss curve, an AI that has seen too few
    returns): it sorts last, after every known price, instead of reading as free."""
    for k in PRICE_KEYS:
        if k in d:
            try:
                v = float(d[k])
            except ValueError:
                continue
            return float("inf") if v < 0 else v
    return float("inf")

HELDAT = {}   # V19: JVM -> when its head heavy unit was first held by its own heap (cleared once it fits)

def heap_shrink(a, n, d, over, alive, out, t, waited=0.0):
    """V13: a heavy unit does not fit the JVM's own heap, and part of that heap is an elastic cache: ask the JVM to
    give that part back (services first: all that is needed; cheap: only the cache's cold tail).
    V15b: services first also takes the cold tail first, and the rest only once the tail is gone and the batch still
    does not fit; never while the last cut is still leaving the heap (live_after_gc lags the cut by a GC, and V15
    took all that was needed several times over: caches at 67-84 of 399 MiB)."""
    if not a.kv_budget or int(d.get("elastic_onheap_mib", 0)) <= 0:
        return
    if n in PEND:
        return
    fixed, size, cheap = elastic(d)
    take = min(over, cheap or 0)
    if a.kv_prio == "services" and take < 16:
        take = min(over, size)
    kind = "heapshrink"
    if a.kv_prio == "cheap" and a.heap_wait > 0 and waited >= a.heap_wait and take < 16:
        take = min(over, size)        # V19: the unit has waited long enough: its wait outweighs the cache's misses
        kind = "heapshrink-wait"
    if take < 16:
        return
    new = max(fixed + a.kv_min, fixed + size - take)
    port = next(v["port"] for v in alive if v["name"] == n)
    try:
        agent(port, f"MEMBUDGET {new}", a.agent_timeout)
    except OSError as e:
        out.write(f"{t:.1f},heapshrink-error,{n},,,,,,{e}\n")
        return
    KVB[n] = new
    rss0 = next((v["rss"] for v in alive if v["name"] == n), 0)
    PEND[n] = (time.time(), rss0, fixed + size - new)
    out.write(f"{t:.1f},{kind},{n},,{over},{new},{size},{fixed},{take}\n")

def _alive(pid):
    try:
        with open(f"/proc/{pid}/stat"):
            return True
    except OSError:
        return False

if __name__ == "__main__":
    main()
