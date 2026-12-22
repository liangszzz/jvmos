#!/usr/bin/env python3
"""V15 results: per run, node (stall, cgroup), services (batches, cache hit ratio, DB load, cache size) and AI
(returning TTFT, turns, recompute, host tier, SSD) side by side: who gave memory back, and what it cost.
Usage: v15-table.py RESULTS_DIR TAG..."""
import csv, os, re, statistics as S, sys

d = sys.argv[1]
print("| run | stall s | cgroup mean / peak MiB | batches completed | hit ratio | DB req/s | cache MiB / svc | "
      "AI turns | AI returning TTFT p50 / p95 s | recomputed | SSD reads | AI host tier mean MiB | AI KV one-off ms/MiB | AI KV rate ms/s/MiB | cache rate ms/s/MiB | heap shrinks |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
for tag in sys.argv[2:]:
    if not (os.path.exists(f"{d}/{tag}.csv") and os.path.exists(f"{d}/{tag}.a.req.csv")):
        continue
    rows = list(csv.DictReader(open(f"{d}/{tag}.csv")))
    cg = [int(r["cg_current_mib"]) for r in rows]
    stall = int(rows[-1]["cg_stall_ms"]) / 1000
    ok = req = 0
    for r in csv.DictReader(open(f"{d}/{tag}.a.req.csv")):
        if r["kind"] == "batch":
            req += 1; ok += r["status"] == "200"
    hr, cm, cr = [], [], []
    for i in (1, 2, 3):
        p = f"{d}/{tag}.svc{i}.cache.csv"
        if os.path.exists(p):
            c = list(csv.DictReader(open(p)))[15:]
            hr += [float(r["hit_ratio"]) for r in c]; cm += [int(r["cache_mib"]) for r in c]; cr += [float(r["cost_ms_per_mib"]) for r in c if float(r["cost_ms_per_mib"]) >= 0]
    db = [int(r["requests_per_s"]) for r in csv.DictReader(open(f"{d}/{tag}.db.csv"))][30:]
    log = open(f"{d}/{tag}.ai.log").read()
    res = next((l for l in log.splitlines() if l.startswith("RESULT")), "")
    def g(k):
        m = re.search(rf"\b{k}=(-?[\d.]+)", res)
        return m.group(1) if m else "–"
    p95s = re.findall(r"\bp95=(\d+)", res)
    ret = f"{float(g('ttft_returning_p50')) / 1000:.2f} / {float(p95s[1]) / 1000:.2f}" if len(p95s) > 1 else "–"
    tp = f"{d}/{tag}.ai.timeline.csv"
    tl = list(csv.DictReader(open(tp))) if os.path.exists(tp) else []
    act = [r for r in tl if float(r["engine_util"]) > 0.02] or tl
    host = S.mean(int(r["kv_host_mib"]) for r in act) if act else float("nan")
    price = S.mean(float(r["cost_ms_per_mib"]) for r in act) if act else float("nan")
    rates = [float(r["rate_ms_per_s_per_mib"]) for r in act if r.get("rate_ms_per_s_per_mib") and float(r["rate_ms_per_s_per_mib"]) >= 0]
    rate = f"{S.mean(rates):.3f}" if rates else "–"
    crate = f"{S.mean(cr):.2f}" if cr else "–"
    ssdr = tl[-1].get("ssd_reads", "–") if tl else "–"
    ev = f"{d}/{tag}.events.csv"
    shrinks = sum(1 for l in open(ev) if ",heapshrink," in l) if os.path.exists(ev) else 0
    note = " (AI stopped)" if "did not finish" in log else ""
    print(f"| {tag}{note} | {stall:.1f} | {S.mean(cg):.0f} / {max(cg)} | {ok} / {req} | "
          f"{S.mean(hr) if hr else float('nan'):.3f} | {S.mean(db) if db else float('nan'):.0f} | {S.mean(cm) if cm else float('nan'):.0f} | "
          f"{g('turns')} | {ret} | {g('recomputed')} | {ssdr} | {host:.0f} | {price:.0f} | {rate} | {crate} | {shrinks} |")
