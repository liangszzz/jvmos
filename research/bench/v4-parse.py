#!/usr/bin/env python3
"""V4: one bench/e8.sh run (GCLOG=1): GC pauses, safepoints (guest logs), request latency after warm-up,
host run-queue wait. Usage: v4-parse.py RESDIR TAG [warmup_s=20]"""
import csv, re, sys, glob
res, tag = sys.argv[1], sys.argv[2]
warm = float(sys.argv[3]) if len(sys.argv) > 3 else 20
pauses, ttsp, sp_total = [], [], []
for f in sorted(glob.glob(f"{res}/{tag}.vm?.log")):
    for l in open(f, errors="replace"):
        m = re.search(r"GC\(\d+\) Pause.* (\d+\.\d+)ms", l)
        if m: pauses.append(float(m.group(1)))
        m = re.search(r"Reaching safepoint: (\d+) ns.*Total: (\d+) ns", l)
        if m: ttsp.append(int(m.group(1)) / 1e6); sp_total.append(int(m.group(2)) / 1e6)
def pct(v, p):
    v = sorted(v); return v[min(len(v) - 1, int(len(v) * p / 100))] if v else float("nan")
out = {}
for name, v in (("gc_pause", pauses), ("ttsp", ttsp), ("safepoint", sp_total)):
    out[name] = v
    print(f"{tag} {name}_ms: n={len(v)} p50={pct(v,50):.2f} p99={pct(v,99):.2f} p999={pct(v,99.9):.2f} max={max(v) if v else float('nan'):.1f} sum={sum(v):.0f}")
lat = {}
err = 0
for r in csv.DictReader(open(f"{res}/{tag}.req.csv")):
    if float(r["t_s"]) < warm: continue
    if r["status"] != "200": err += 1; continue
    lat.setdefault(r["kind"], []).append(float(r["latency_ms"]))
for k, v in lat.items():
    print(f"{tag} {k}: n={len(v)} p50={pct(v,50):.1f} p99={pct(v,99):.1f} p999={pct(v,99.9):.1f} max={max(v):.0f} ms")
print(f"{tag} errors_after_warmup={err}")
try: print(tag, open(f"{res}/{tag}.rqwait").read().strip())
except OSError: pass
