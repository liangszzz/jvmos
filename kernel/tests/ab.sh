#!/usr/bin/env bash
# Compare platform layers on one machine: Stress (and the file tree walk of FsTest) with each version in turn, so that a
# slow moment of the host hits all of them. Prints the median of every phase in ms and the runs that did not pass.
#   tests/ab.sh REF [REF...]        a git revision, or "." for the working tree; the first one is the reference.
#                                   REF+jv.x=1: with this kernel argument
# env: SMPS="1 2 4 8"  RUNS=7  RUN=tools/run.sh (or tools/run-uefi.sh)
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
[ $# -gt 0 ] || { sed -n 2,5p "$0"; exit 2; }
RUN=${RUN:-tools/run.sh}; W=$KROOT/out/ab; rm -rf "$W"; mkdir -p "$W"
names=(); declare -A built
for arg in "$@"; do
  ref=${arg%%+*} extra=; [ "$ref" = "$arg" ] || extra=${arg#*+}
  if [ "$ref" = . ]; then n=tree; mkdir -p "$W/$n"; cp -r platform "$W/$n/"
  else n=$(git rev-parse --short "$ref") || exit 1; mkdir -p "$W/$n"; git -C .. archive "$ref" kernel/platform | tar -x --strip-components=1 -C "$W/$n"; fi
  if [ -n "$extra" ]; then m=$n+$(tr -c "a-z0-9\n" _ <<<"${extra#jv.}"); rm -rf "$W/$m"; cp -r "$W/$n" "$W/$m"; [ -n "${built[$n]:-}" ] || rm -rf "$W/$n"; n=$m; fi
  echo "$extra" > "$W/$n/extra"; built[$n]=1
  mkdir -p "$W/$n/out"; make -C "$W/$n/platform" clean all > "$W/$n/make.log" 2>&1 || { echo "$n does not build, see $W/$n/make.log"; exit 1; }
  names+=("$n")
done
IMG=$W/root.ext4 tools/mkroot.sh > "$W/mkroot.log" 2>&1 || { echo "no root image, see $W/mkroot.log"; exit 1; }
boot() { # boot <name> <cpus> <log> <class>
  EXTRA=$(cat "$W/$1/extra") KROOT=$W/$1 DISK=$W/root.ext4 IMG=$W/root.ext4 SMP=$2 MEM=2G STATS=1 timeout 120 $RUN -cp /app $4 2>&1 < /dev/null | tr -d '\r' > "$3"
}
for smp in ${SMPS:-1 2 4 8}; do for r in $(seq ${RUNS:-7}); do for n in "${names[@]}"; do
  boot $n $smp "$W/$n.$smp.$r.stress" Stress
  [ $smp = 2 ] && boot $n $smp "$W/$n.$smp.$r.fs" FsTest
done; done; done
python3 -I - "$W" "${names[@]}" <<'P'
import glob, re, statistics, sys
w, names = sys.argv[1], sys.argv[2:]
data, bad = {}, []
for f in glob.glob(w + '/*.stress') + glob.glob(w + '/*.fs'):
    n, smp, run, kind = f.rsplit('/', 1)[1].split('.')
    t = open(f, errors='replace').read()
    if not re.search(r'^PASS|^FAILURES: 0', t, re.M): bad.append((n, smp, run, kind))
    d = {}
    if m := re.search(r'^round 0: (.*) ms$', t, re.M):
        p = m[1].split(); d = dict(zip(p[::2], map(int, p[1::2]))); d['total'] = sum(d.values())
    if m := re.search(r'walk and hash: ([\d.]+) s, ([\d.]+) MiB/s', t): d['fs MiB/s'] = float(m[2])
    if kind == 'stress' and (m := re.search(r'(\d+) contended, (\d+) spins; (\d+) ipis, (\d+) shootdowns', t)):
        d.update(zip(('contended', 'spins', 'ipis', 'shootdowns'), map(int, m.groups())))
    if kind == 'stress' and (m := re.search(r'(\d+) flushes left to the host', t)): d['host flushes'] = int(m[1])
    if m := re.search(r'uptime (\d+) ms', t): d['uptime ' + kind] = int(m[1])
    if m := re.search(r'page faults (\d+),.* resident (\d+) MiB', t): d['faults ' + kind], d['MiB ' + kind] = int(m[1]), int(m[2])
    for k, v in d.items(): data.setdefault((int(smp), k), {}).setdefault(n, []).append(v)
order = ['compute', 'gc', 'locks', 'files', 'maps', 'threads', 'pingpong', 'timers', 'total', 'uptime stress', 'fs MiB/s', 'uptime fs',
         'faults stress', 'MiB stress', 'faults fs', 'MiB fs',
         'contended', 'spins', 'ipis', 'shootdowns', 'host flushes']
for smp in sorted({s for s, _ in data}):
    print(f'== {smp} cpu(s): median (min-max)'); print(f'{"":14}' + ''.join(f'{n:>30}' for n in names))
    for k in order:
        v = data.get((smp, k))
        if not v: continue
        row = ''
        for n in names:
            x = v.get(n)
            row += f'{f"{statistics.median(x):.0f} ({min(x)}-{max(x)})" if x else "-":>30}'
        print(f'{k:14}{row}')
print('did not pass:', ', '.join(f'{n} {s} cpu run {r} {k}' for n, s, r, k in sorted(bad)) or 'none')
sys.exit(bool(bad))
P
