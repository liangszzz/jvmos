#!/usr/bin/env python3
"""V13 table from the raw files of each run (bench/results/v13/TAG.*).
Usage: v13-table.py RESDIR TAG..."""
import csv, statistics as S, sys

def pct(v, p):
    v = sorted(v)
    return v[min(len(v) - 1, max(0, int(round(p / 100 * len(v))) - 1))] if v else float("nan")

res = sys.argv[1]
print("| run | stall s | batches completed | product p50 / p99 ms | items p99 ms | DB requests/s mean / p95 | hit ratio | cache MiB / service | cheap MiB / service | cgroup peak MiB | heap holds | cache shrinks (heap) |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|")
for tag in sys.argv[2:]:
    p = f"{res}/{tag}"
    lat = {}; ok = {}; n = {}
    for r in csv.DictReader(open(p + ".a.req.csv")):
        k = r["kind"]; n[k] = n.get(k, 0) + 1
        if r["status"] == "200":
            ok[k] = ok.get(k, 0) + 1; lat.setdefault(k, []).append(float(r["latency_ms"]))
    cg = list(csv.DictReader(open(p + ".csv")))
    db = [int(r["requests_per_s"]) for r in csv.DictReader(open(p + ".db.csv"))][30:]
    hr, cm, ch = [], [], []
    for i in (1, 2, 3):
        c = list(csv.DictReader(open(f"{p}.svc{i}.cache.csv")))[15:]
        hr += [float(r["hit_ratio"]) for r in c]; cm += [int(r["cache_mib"]) for r in c]; ch += [int(r["cheap_mib"]) for r in c]
    ev = {}
    try:
        for line in open(p + ".events.csv"):
            f = line.split(",")
            if len(f) > 1: ev[f[1]] = ev.get(f[1], 0) + 1
    except FileNotFoundError:
        pass
    print(f"| {tag} | {int(cg[-1]['cg_stall_ms'])/1000:.1f} | {ok.get('batch',0)} / {n.get('batch',0)} | "
          f"{pct(lat['product'],50):.0f} / {pct(lat['product'],99):.0f} | {pct(lat['items'],99):.0f} | "
          f"{S.mean(db):.0f} / {pct(db,95)} | {S.mean(hr):.3f} | {S.mean(cm):.0f} | {S.mean(ch):.0f} | "
          f"{max(int(r['cg_current_mib']) for r in cg)} | {ev.get('admit-heapfull',0)} | {ev.get('heapshrink',0)} |")
