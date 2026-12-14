#!/usr/bin/env python3
"""V17: per cell, mean +- sd over the repetitions (OUT/r1, r2, ...) of the V15 table's main columns.
Usage: v17-table.py OUT TAG..."""
import glob, os, re, statistics as S, subprocess, sys

out, tags = sys.argv[1], sys.argv[2:]
here = os.path.dirname(os.path.abspath(__file__))
t15 = os.path.join(here, "..", "v15", "v15-table.py")
COLS = [("batches completed", lambda v: float(v.split("/")[0])), ("hit ratio", float), ("DB req/s", float),
        ("cache MiB / svc", float), ("AI returning TTFT p50 / p95 s", lambda v: float(v.split("/")[1])),
        ("recomputed", float), ("AI host tier mean MiB", float), ("AI KV rate ms/s/MiB", float),
        ("cache rate ms/s/MiB", float), ("heap shrinks", float), ("stall s", float)]
NAMES = ["batches", "hit ratio", "DB req/s", "cache MiB", "AI p95 s", "recomputed", "AI host MiB", "AI rate",
         "cache rate", "heap shrinks", "stall s"]
vals = {t: {c: [] for c, _ in COLS} for t in tags}
reps = sorted(glob.glob(f"{out}/r*"))
for rd in reps:
    md = subprocess.run([sys.executable, t15, rd] + tags, capture_output=True, text=True).stdout.splitlines()
    head = [h.strip() for h in md[0].strip("|").split("|")]
    for line in md[2:]:
        cells = [x.strip() for x in line.strip("|").split("|")]
        tag = cells[0].split(" ")[0]
        if tag not in vals:
            continue
        for c, f in COLS:
            try:
                vals[tag][c].append(f(cells[head.index(c)]))
            except (ValueError, IndexError):
                pass

def fmt(x):
    x = [v for v in x if v == v]        # V18: drop NaN (a column a run did not report)
    if not x:
        return "–"
    m = S.mean(x); d = S.stdev(x) if len(x) > 1 else 0.0
    p = 3 if abs(m) < 1 else 2 if abs(m) < 10 else 1 if abs(m) < 100 else 0
    return f"{m:.{p}f} ± {d:.{p}f}"

print(f"repetitions: {len(reps)} ({', '.join(os.path.basename(r) for r in reps)})\n")
print("| run | n | " + " | ".join(NAMES) + " |")
print("|---|---|" + "---|" * len(NAMES))
for t in tags:
    n = len(vals[t]["hit ratio"])
    print(f"| {t} | {n} | " + " | ".join(fmt(vals[t][c]) for c, _ in COLS) + " |")
