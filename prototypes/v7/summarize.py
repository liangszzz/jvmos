"""V7: turn RESULT lines of results/{cpu,gpu}/*.txt into markdown tables.  usage: python summarize.py results/gpu"""
import glob, os, re, sys


def parse(path):
    for line in open(path, encoding="utf-8"):
        if line.startswith("RESULT "):
            d, key = {}, None
            for tok in line[7:].split():
                if "=" in tok:
                    k, v = tok.split("=", 1)
                    # bare p95=/p99= follow the metric they belong to
                    if k in ("p95", "p99") and key:
                        k = key + "_" + k
                    else:
                        k = key = re.sub(r"_p50$", "", k)
                    d[k] = v
            return d
    return None


def row(cells):
    return "| " + " | ".join(str(c) for c in cells) + " |"


def main(d):
    R = {os.path.basename(p)[:-4]: parse(p) for p in glob.glob(os.path.join(d, "*.txt"))}
    R = {k: v for k, v in R.items() if v}
    print(f"### capacity ({d})")
    print(row(["mode", "sessions open", "resident in KV", "in host tier", "KV used / alloc", "host tier MiB", "TTFT p50 / p95 ms", "oldest session back (ms)"]))
    print(row(["---"] * 8))
    for m in ["static", "unified", "shared", "jvmos"]:
        x = R.get("cap-" + m)
        if x:
            print(row([m, x["sessions_open"] + (" (blocked)" if x["blocked"] == "yes" else " (limit)"), x["resident"], x["swapped"],
                       f'{x["kv_used_cells"]} / {x["cap_cells"]}', x["host_tier_mib"], f'{x["ttft_ms"]} / {x["ttft_ms_p95"]}',
                       x["oldest_session_next_turn_ttft_ms"] if x["oldest_session_next_turn_ttft_ms"] != "-1" else "-"]))
    rates = sorted({float(k.split("-r")[1]) for k in R if "-r" in k and k.startswith(("load-", "vllm-", "ollama-"))})
    print(f"\n### load ({d})")
    print(row(["rate (sess/s)", "engine", "turns ok / failed sessions", "gen tok/s", "TTFT p50 / p95 / p99 ms", "1st turn p50 / p95", "later turns p50 / p95",
               "TPOT p50 ms", "KV used mean / max %", "max resident sessions", "notes"]))
    print(row(["---"] * 11))
    for r in rates:
        rs = ("%g" % r)
        for e in ["static", "unified", "shared", "jvmos", "vllm", "ollama"]:
            x = R.get(f"load-{e}-r{rs}") or R.get(f"{e}-r{rs}")
            if not x:
                continue
            if e in ("vllm", "ollama"):
                kv = f'{x.get("kv_usage_mean_pct", "-")} / {x.get("kv_usage_max_pct", "-")}'
                res = x.get("max_running", "-") + " running"
                note = (f'prefix hit {x.get("prefix_cache_hit_pct")}%, preempt {x.get("preemptions")}' if e == "vllm" else f'gen ratio {x["gen_ratio"]}')
            else:
                kv = f'{x["kv_used_mean_pct"]} / {x["kv_used_max_pct"]}'
                res = x["max_resident_sessions"]
                note = ", ".join(f"{k} {x[k]}" for k in ["gc_triggered", "swap_out", "preempt"] if x.get(k, "0") != "0")
            print(row([rs, e, f'{x["turns"]} / {x["failed_sessions"]}', x["gen_tok_s"], f'{x["ttft_ms"]} / {x["ttft_ms_p95"]} / {x["ttft_ms_p99"]}',
                       f'{x["ttft_first_turn"]} / {x["ttft_first_turn_p95"]}', f'{x["ttft_later_turns"]} / {x["ttft_later_turns_p95"]}',
                       x["tpot_ms"], kv, res, note]))
    leaks = [k for k in R if k.startswith("leak-")]
    if leaks:
        print(f"\n### abandoned sessions ({d})")
        print(row(["mode", "turns ok / failed sessions", "gen tok/s", "TTFT p50 / p95 ms", "freed by close / by GC", "GCs triggered", "swap out",
                   "held at end (sessions / MiB)", "still held after 3 s idle"]))
        print(row(["---"] * 9))
        for m in ["static", "shared", "jvmos"]:
            x = R.get("leak-" + m)
            if x:
                print(row([m, f'{x["turns"]} / {x["failed_sessions"]}', x["gen_tok_s"], f'{x["ttft_ms"]} / {x["ttft_ms_p95"]}',
                           f'{x["freed_by_close"]} / {x["freed_by_gc"]}', x["gc_triggered"], x["swap_out"],
                           f'{x["held_at_end_sessions"]} / {x["held_at_end_mib"]}', x["held_after_3s_idle"]]))


if __name__ == "__main__":
    main(sys.argv[1])
