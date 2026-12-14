#!/usr/bin/env python3
"""V12 results table: per run, stall, service batches completed, AI returning TTFT, recompute, AI turns, KVCOST.
Usage: v12-table.py RESULTS_DIR TAG..."""
import csv, os, re, sys

d = sys.argv[1]
print("| run | stall s | batches completed | AI returning TTFT p50 / p95 s | recomputed | dropped | AI turns | host tier peak MiB | engine util | kv_cheap MiB | cost ms/MiB |")
print("|---|---|---|---|---|---|---|---|---|---|---|")
for tag in sys.argv[2:]:
    if not os.path.exists(f"{d}/{tag}.csv"):
        continue
    rows = list(csv.DictReader(open(f"{d}/{tag}.csv")))
    stall = int(rows[-1]["cg_stall_ms"]) / 1000
    ok = req = 0
    for r in csv.DictReader(open(f"{d}/{tag}.a.req.csv")):
        if r["kind"] == "batch":
            req += 1; ok += r["status"] == "200"
    res = next((l for l in open(f"{d}/{tag}.ai.log") if l.startswith("RESULT")), "")
    def g(k):
        m = re.search(rf"\b{k}=(-?[\d.]+)", res)
        return m.group(1) if m else "nan"
    ret50 = float(g("ttft_returning_p50")) / 1000
    p95s = re.findall(r"\bp95=(\d+)", res)                  # first: first-turn TTFT, second: returning
    ret95 = float(p95s[1]) / 1000 if len(p95s) > 1 else float("nan")
    tl = list(csv.DictReader(open(f"{d}/{tag}.ai.timeline.csv")))
    act = [r for r in tl if float(r["engine_util"]) > 0.02] or tl   # while the users were active
    mean = lambda k: sum(float(r[k]) for r in act) / len(act)
    cost = [float(r["cost_ms_per_mib"]) for r in act if float(r["cost_ms_per_mib"]) > 0]
    print(f"| {tag} | {stall:.1f} | {ok} / {req} | {ret50:.2f} / {ret95:.2f} | {g('recomputed')} | {g('host_dropped')} | "
          f"{g('turns')} | {max(int(r['kv_host_mib']) for r in tl)} | {mean('engine_util'):.2f} | {mean('kv_cheap_mib'):.0f} | "
          f"{(sum(cost) / len(cost)) if cost else float('nan'):.0f} |")
