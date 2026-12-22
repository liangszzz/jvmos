#!/usr/bin/env python3
"""V18: per phase (A1 0-120 s, B 120-240 s, A2 240-360 s), mean +- sd over the repetitions OUT/r*:
batches completed (B), product p50 / p95 ms, slow product reads (>= 5 ms: a database read, ~ the miss ratio), stall s.
Usage: v18-phase.py OUT TAG..."""
import csv, glob, os, statistics as S, sys

out, tags = sys.argv[1], sys.argv[2:]
PH = [(n, float(a), float(b)) for n, a, b in (x.split(":") for x in
      os.environ.get("PHASES", "A1:0:120,B:120:240,A2:240:360").split(","))]   # V19: PHASES=A1:0:200,B:200:400,A2:400:600

def pct(l, p):
    l = sorted(l); return l[min(len(l) - 1, max(0, int(-(-p * len(l) // 100)) - 1))] if l else float("nan")

def one(rd, t):
    p = f"{rd}/{t}.a.req.csv"
    if not os.path.exists(p):
        return None
    rows = list(csv.DictReader(open(p)))
    m = {}
    for name, a, b in PH:
        pr = [float(r["latency_ms"]) for r in rows if r["kind"] == "product" and a <= float(r["t_s"]) < b and r["status"] == "200"]
        bt = [r for r in rows if r["kind"] == "batch" and a <= float(r["t_s"]) < b]
        m[name] = dict(slow=sum(x >= 5 for x in pr) / len(pr) if pr else float("nan"), p50=pct(pr, 50), p95=pct(pr, 95),
                       bok=sum(r["status"] == "200" for r in bt), bn=len(bt))
    c = list(csv.DictReader(open(f"{rd}/{t}.csv")))
    m["stall"] = int(c[-1]["cg_stall_ms"]) / 1000 if c else float("nan")
    return m

def f(x, p=3):
    x = [v for v in x if v == v]
    if not x:
        return "–"
    return f"{S.mean(x):.{p}f} ± {(S.stdev(x) if len(x) > 1 else 0):.{p}f}"

reps = sorted(glob.glob(f"{out}/r*"))
print("\n### per phase (" + ", ".join(f"{n} {a:.0f}-{b:.0f} s" for n, a, b in PH) + ")\n")
print("| run | n | batches A1 | batches B | batches A2 | slow reads A1 | slow reads B | slow reads A2 | product p95 ms A1 / B / A2 | stall s |")
print("|---|---|---|---|---|---|---|---|---|---|")
for t in tags:
    ms = [m for m in (one(rd, t) for rd in reps) if m]
    if not ms:
        continue
    b = lambda ph: f"{S.mean(m[ph]['bok'] for m in ms):.1f} / {S.mean(m[ph]['bn'] for m in ms):.0f}"
    p95 = " / ".join(f"{S.mean(m[ph]['p95'] for m in ms):.0f}" for ph in ("A1", "B", "A2"))
    print(f"| {t} | {len(ms)} | {b('A1')} | {b('B')} | {b('A2')} | " + " | ".join(f([m[ph]['slow'] for m in ms]) for ph in ("A1", "B", "A2"))
          + f" | {p95} | {f([m['stall'] for m in ms], 1)} |")
