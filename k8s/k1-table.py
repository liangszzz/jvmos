#!/usr/bin/env python3
"""K1 results table, same columns as V10: stall s | items/report errors | batches completed | batch p50 a / b | cgroup
mean / peak | events. Usage: k1-table.py RESULTS_DIR TAG..."""
import csv, os, sys
from collections import Counter

d = sys.argv[1]
print("| run | stall s | items/report errors | batches completed | batch p50 a / b (s) | items p99 a / b ms | cgroup mean / peak MiB | heap-check holds | pod restarts |")
print("|---|---|---|---|---|---|---|---|---|")
for tag in sys.argv[2:]:
    if not os.path.exists(f"{d}/{tag}.csv"):
        continue
    rows = list(csv.DictReader(open(f"{d}/{tag}.csv")))
    cg = [int(r["cg_current_mib"]) for r in rows]
    stall = int(rows[-1]["cg_stall_ms"]) / 1000
    err = Counter(); bt = {"a": [], "b": []}; ok = req = 0; p99 = {}
    for g in "ab":
        its = []
        for r in csv.DictReader(open(f"{d}/{tag}.{g}.req.csv")):
            good = r["status"] == "200"
            if r["kind"] == "batch":
                req += 1; ok += good
                if good: bt[g].append(float(r["latency_ms"]) / 1000)
            else:
                err[r["kind"]] += not good
                if r["kind"] == "items" and good: its.append(float(r["latency_ms"]))
        its.sort(); p99[g] = its[int(0.99 * (len(its) - 1))] if its else float("nan")
    med = lambda x: f"{sorted(x)[len(x) // 2]:.1f}" if x else "–"
    ev = Counter()
    if os.path.exists(f"{d}/{tag}.events.csv"):
        for r in csv.DictReader(open(f"{d}/{tag}.events.csv")):
            ev[r["event"]] += 1
    grants = None   # admit rows: signal = free MiB, gc_ms = new limit (running + granted); a grant raises the limit
    if os.path.exists(f"{d}/{tag}.events.csv"):
        grants, lim = 0, {}
        for r in csv.DictReader(open(f"{d}/{tag}.events.csv")):
            if r["event"] == "admit":
                n, l = r["vm"], int(r["gc_ms"])
                grants += l > lim.get(n, 0); lim[n] = l
    restarts = 0
    if os.path.exists(f"{d}/{tag}.pods.txt"):
        restarts = sum(int(l.split()[1]) for l in open(f"{d}/{tag}.pods.txt") if l.split()[1:2] and l.split()[1].isdigit())
    print(f"| {tag} | {stall:.1f} | {err['items']} / {err['report']} | {ok} / {req} | {med(bt['a'])} / {med(bt['b'])} | "
          f"{p99['a']:.0f} / {p99['b']:.0f} | {sum(cg) / len(cg):.0f} / {max(cg)} | "
          f"{ev['admit-heapfull'] if grants is not None else '–'} | {restarts} |")
