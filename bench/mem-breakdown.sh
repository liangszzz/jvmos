#!/usr/bin/env bash
# Where does the residual memory sit?  Snapshot host / guest kernel / JVM at idle and after a
# load wave + host-requested reclaim.
# Usage: bench/mem-breakdown.sh NAME JOPTS     (NMT and the agent are added automatically)
#   KARGS=... passes extra guest kernel args (e.g. page_reporting.page_reporting_order=0)
set -uo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd)
NAME=$1 JOPTS="$2,-XX:NativeMemoryTracking=summary,-javaagent:/app/jvmos-agent.jar"
PORT=18082 MPORT=19102 SETTLE=${SETTLE:-20}
DIR=$JVMOS/bench/results/breakdown/$NAME; rm -rf "$DIR"; mkdir -p "$DIR"

MEM=1G PORT=$PORT MPORT=$MPORT REPORT=on JOPTS=$JOPTS "$JVMOS/run.sh" > "$DIR/console.log" 2>&1 < /dev/null &
QPID=$!
for _ in $(seq 1 500); do curl -fs -o /dev/null --max-time 0.05 "http://127.0.0.1:$PORT/" && break; sleep 0.01; done

agent() { exec 3<>"/dev/tcp/127.0.0.1/$MPORT"; printf '%s\n' "$1" >&3; timeout 30 cat <&3; exec 3<&-; }
gcat()  { curl -fs --max-time 5 "http://127.0.0.1:$PORT/cat?p=$1"; }

snapshot() {  # $1 = label
  local d=$DIR/$1; mkdir -p "$d"
  awk '/^[0-9a-f]+-[0-9a-f]+ /{m=$0} /^Size:/{s=$2} /^Rss:/{print s, $2, m}' "/proc/$QPID/smaps" > "$d/host-smaps.txt"
  gcat /proc/meminfo > "$d/meminfo"; gcat /proc/buddyinfo > "$d/buddyinfo"
  gcat /proc/self/status > "$d/jvm-status"
  agent "DCMD vmNativeMemory summary scale=KB" > "$d/nmt.txt"
  agent STAT > "$d/heap.txt"
}

sleep 3; snapshot idle
curl -fs -o /dev/null --max-time 60 "http://127.0.0.1:$PORT/load?mb=400&hold=3"
sleep 2; agent RECLAIM > "$DIR/reclaim.txt"
sleep "$SETTLE"; snapshot after
curl -fs -o /dev/null --max-time 2 "http://127.0.0.1:$PORT/exit" || kill "$QPID"; wait "$QPID" 2>/dev/null

python3 - "$DIR" <<'EOF'
import re, sys, os
D = sys.argv[1]
def mi(path):
    m = {}
    for l in open(path):
        k, v = l.split(':', 1); m[k] = int(v.split()[0]) / 1024
    return m
def snap(label):
    d = os.path.join(D, label); r = {}
    rows = [l.split(None, 2) for l in open(f"{d}/host-smaps.txt")]
    ram = max(rows, key=lambda x: int(x[0]))            # largest mapping = guest RAM
    r['host: QEMU RSS total'] = sum(int(x[1]) for x in rows) / 1024
    r['host: guest RAM resident'] = int(ram[1]) / 1024
    r['host: QEMU itself (rest)'] = r['host: QEMU RSS total'] - r['host: guest RAM resident']
    m = mi(f"{d}/meminfo")
    ram_mib = int(ram[0]) / 1024
    r['guest: reserved before MemTotal (kernel image, memmap..)'] = ram_mib - m['MemTotal']
    r['guest: kernel (Slab+KernelStack+PageTables+Percpu)'] = m['Slab'] + m['KernelStack'] + m['PageTables'] + m.get('Percpu', 0)
    r['guest: page cache (Cached)'] = m['Cached']
    r['guest: anon (AnonPages)'] = m['AnonPages']
    r['guest: MemFree'] = m['MemFree']
    small = big = 0
    for l in open(f"{d}/buddyinfo"):
        c = [int(x) for x in l.split()[4:]]
        for o, n in enumerate(c):
            if o >= 9: big += n * 4 * 2**o / 1024
            else: small += n * 4 * 2**o / 1024
    r['guest: free in blocks <2MiB (not reportable)'] = small
    r['guest: free in blocks >=2MiB'] = big
    used = ram_mib - m['MemFree']
    r['=> touched but free (host resident - guest used)'] = r['host: guest RAM resident'] - used
    s = open(f"{d}/jvm-status").read()
    for k in ('VmRSS', 'RssAnon', 'RssFile'):
        r[f'jvm: {k}'] = int(re.search(rf'{k}:\s+(\d+)', s).group(1)) / 1024
    nmt = open(f"{d}/nmt.txt").read()
    t = re.search(r'Total: reserved=\d+KB, committed=(\d+)KB', nmt)
    r['jvm: NMT committed total'] = int(t.group(1)) / 1024 if t else -1
    for cat in re.findall(r'-\s+([A-Za-z ]+?) \(reserved=\d+KB, committed=(\d+)KB', nmt):
        if int(cat[1]) >= 1024: r[f'jvm:   NMT {cat[0]}'] = int(cat[1]) / 1024
    return r
a, b = snap('idle'), snap('after')
out = [f"# {os.path.basename(D)}  (MiB)", "", "| item | idle | after reclaim | delta |", "|---|---|---|---|"]
for k in list(dict.fromkeys(list(a) + list(b))):
    x, y = a.get(k, 0), b.get(k, 0)
    out.append(f"| {k} | {x:.0f} | {y:.0f} | {y-x:+.0f} |")
out.append(""); out.append("reclaim: " + open(os.path.join(D, 'reclaim.txt')).read().strip())
open(os.path.join(D, 'summary.md'), 'w').write("\n".join(out) + "\n")
print("\n".join(out))
EOF
