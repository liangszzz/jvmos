"""V8: markdown tables from the RESULT8 lines.  usage: python v8/summarize8.py results/v8-gpu [more dirs...]"""
import pathlib
import sys


def parse(line):
    """RESULT8 has repeated keys (ttft_p50 during/outside): keep order, prefix the second group"""
    out, seen = {}, set()
    group = ""
    for kv in line.split()[1:]:
        k, _, v = kv.partition("=")
        if k == "during_job_turns":
            group = "in_"
        elif k == "outside_turns":
            group = "out_"
        elif k == "learned_at_s":
            group = ""
        key = group + k if k in ("ttft_p50", "p95", "tpot_p50") else k
        if key == group + "p95":
            key = group + ("ttft_p95" if group + "ttft_p95" not in out else "tpot_p95")
        out[key] = v
        seen.add(key)
    return out


def num(x, nd=0):
    try:
        f = float(x)
    except ValueError:
        return x
    if f != f:
        return "-"
    return f"{f:,.{nd}f}".replace(",", " ")


for d in sys.argv[1:]:
    rows = []
    for f in sorted(pathlib.Path(d).glob("*.txt")):
        for line in f.read_text().splitlines():
            if line.startswith("RESULT8"):
                r = parse(line)
                r["name"] = f.stem
                rows.append(r)
    order = {"none": 0, "naive": 1, "broker": 2, "separate": 3}
    rows.sort(key=lambda r: (float(r["rate"]), order.get(r["train"], 9), r["name"]))
    print(f"### {d}\n")
    print("| run | rate | job s | update visible s | train tok/s | TTFT p50/p95 during job | TPOT p50/p95 during job "
          "| TTFT p50/p95 outside | TPOT p50/p95 outside | knows (service) | GPU device peak MiB | RSS MiB (+trainer) |")
    print("|---|---|---|---|---|---|---|---|---|---|---|---|")
    for r in rows:
        rss = r["rss_peak_mib"] + (f" + {r['trainer_rss_peak_mib']}" if r["trainer_rss_peak_mib"] != "-1" else "")
        know = r["knows_service_end"] if r["train"] != "separate" else f"{r['knows_service_end']} (after redeploy: {r['knows_after_redeploy']})"
        print(f"| {r['name']} | {r['rate']} | {num(r['job_s'], 1)} | {num(r['update_visible_after_s'], 1)} | {num(r['job_train_tok_s'])} "
              f"| {num(r['in_ttft_p50'])} / {num(r['in_ttft_p95'])} | {num(r['in_tpot_p50'], 1)} / {num(r['in_tpot_p95'], 1)} "
              f"| {num(r['out_ttft_p50'])} / {num(r['out_ttft_p95'])} | {num(r['out_tpot_p50'], 1)} / {num(r['out_tpot_p95'], 1)} "
              f"| {know} | {r['gpu_device_peak_mib']} | {rss} |")
    print()
