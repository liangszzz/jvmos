#!/usr/bin/env python3
"""V14 results table: per run, stall, batches, AI returning TTFT, turns, recompute vs SSD read-back, the SSD tier's
size and price, and how much of the AI's cgroup is page cache (O_DIRECT should keep it at ~0).
Usage: v14-table.py RESULTS_DIR TAG..."""
import csv, os, re, sys

d = sys.argv[1]
print("| run | stall s | batches completed | AI turns | returning TTFT p50 / p95 s | recomputed | host dropped | SSD writes / reads / evicted | SSD peak MiB | SSD read ms/MiB | cost ms/MiB | kv_cheap MiB | AI page cache peak MiB |")
print("|---|---|---|---|---|---|---|---|---|---|---|---|---|")
for tag in sys.argv[2:]:
    if not (os.path.exists(f"{d}/{tag}.csv") and os.path.exists(f"{d}/{tag}.a.req.csv")):
        continue
    rows = list(csv.DictReader(open(f"{d}/{tag}.csv")))
    stall = int(rows[-1]["cg_stall_ms"]) / 1000
    fpeak = max(int(r.get("ai_file_mib") or 0) for r in rows)
    ok = req = 0
    for r in csv.DictReader(open(f"{d}/{tag}.a.req.csv")):
        if r["kind"] == "batch":
            req += 1; ok += r["status"] == "200"
    log = open(f"{d}/{tag}.ai.log").read()
    res = next((l for l in log.splitlines() if l.startswith("RESULT")), "")
    note = " (AI stopped)" if "did not finish" in log else ""
    def g(k):
        m = re.search(rf"\b{k}=(-?[\d.]+)", res)
        return m.group(1) if m else "–"
    p95s = re.findall(r"\bp95=(\d+)", res)
    ret = f"{float(g('ttft_returning_p50')) / 1000:.2f} / {float(p95s[1]) / 1000:.2f}" if len(p95s) > 1 else "–"
    tp = f"{d}/{tag}.ai.timeline.csv"
    tl = list(csv.DictReader(open(tp))) if os.path.exists(tp) else []
    act = [r for r in tl if float(r["engine_util"]) > 0.02] or tl
    mean = lambda k: sum(float(r[k]) for r in act) / len(act) if act else float("nan")
    last = tl[-1] if tl else {}
    ssd = f"{last.get('ssd_writes', '–')} / {last.get('ssd_reads', '–')} / {last.get('ssd_evicted', '–')}"
    speak = max((int(r.get("kv_ssd_mib") or 0) for r in tl), default=0)
    rd = [float(r["ssd_read_ms_per_mib"]) for r in tl if int(r.get("ssd_reads") or 0) > 0]
    print(f"| {tag}{note} | {stall:.1f} | {ok} / {req} | {g('turns')} | {ret} | {g('recomputed')} | {g('host_dropped')} | {ssd} | "
          f"{speak} | {(sum(rd) / len(rd)) if rd else float('nan'):.2f} | {mean('cost_ms_per_mib'):.1f} | {mean('kv_cheap_mib'):.0f} | {fpeak} |")
