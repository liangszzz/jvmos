#!/usr/bin/env bash
# What jvmos costs in place of an ordinary container's JVM: one unmodified image (eclipse-temurin:25-jre and the Spring Boot
# sample, no JVM options), started by Docker with runc and with the runtime jvmos, with the same limits: requests, latency,
# host CPU per request, start, memory; and whether connections stand still (STALLS). Run it on a machine that does nothing else; compare within one run only.
#   tests/container-bench.sh       needs root, wrk, /dev/kvm and Docker with the runtime (container/docker-runtime.sh)
# A system is a runtime's name (java: runc), -tap for that network, 6 at the end: asked over IPv6. Another version of jvmos to
# compare with is another runtime of Docker whose name begins with jvmos.
# env: KEEP_IMAGE=1 (jvbench-spring is there already)  SYSTEMS="java jvmos jvmos-tap"  ROUNDS=3  SEC=5 (per load)  WARM=15  STARTS=5  CPUS=2  MEM=1g  STALLS=0 (rounds that record the packets)  ACCEL=tcg (to try it out)
set -uo pipefail
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd); cd "$KROOT"
SYSTEMS=${SYSTEMS:-java jvmos jvmos-tap}; ROUNDS=${ROUNDS:-3}; SEC=${SEC:-5}; WARM=${WARM:-15}; STARTS=${STARTS:-5}; CPUS=${CPUS:-2}; MEM=${MEM:-1g}
W=$(mktemp -d); N=jvbench-$$; trap 'docker rm -f $N >/dev/null 2>&1; docker network rm $N >/dev/null 2>&1; rm -rf $W' EXIT
[[ $SYSTEMS != *6* ]] || docker network create --ipv6 --subnet fd77:b::/64 $N >/dev/null || { echo "no network with IPv6"; exit 1; }
[ -n "${KEEP_IMAGE:-}" ] || docker build -q -t jvbench-spring -f - .. >/dev/null <<'D' || { echo "no image"; exit 1; }
FROM maven:3-eclipse-temurin-25 AS b
COPY env.sh /src/
COPY kernel/java /src/kernel/java
COPY kernel/tests/sbmin /src/kernel/tests/sbmin
RUN /src/kernel/java/build.sh >/dev/null && cd /src/kernel/tests/sbmin && mvn -q -B package -DskipTests
FROM eclipse-temurin:25-jre
COPY --from=b /src/kernel/tests/sbmin/target/sbmin.jar /app/app.jar
CMD ["java", "-jar", "/app/app.jar"]
D
echo "$(sed -n 's/^model name.*: //p' /proc/cpuinfo | head -1), $(nproc) CPUs; Docker $(docker version -f '{{.Server.Version}}'), kernel $(uname -r); --cpus $CPUS -m $MEM; vhost-net: $([ -e /dev/vhost-net ] && echo yes || echo no)"
PIN=() LOADPIN=(); if [ "$(nproc)" -ge 4 ] && [ $CPUS -le 2 ]; then PIN=(--cpuset-cpus 0,1) LOADPIN=(taskset -c 2,3); fi
address() { IP=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{if .GlobalIPv6Address}}[{{.GlobalIPv6Address}}]{{else}}{{.IPAddress}}{{end}}{{end}}' $N); } # sets IP, as a URL has it
boot() { # boot <system>: prints the milliseconds to the first answer
  local s=${1%6} o=(); case $s in jvmos*) o=(--runtime ${s%-tap} -e JVMOS_ACCEL=${ACCEL:-kvm});; esac; [[ $s != *-tap ]] || o+=(-e JVMOS_NET=tap)
  [[ $1 != *6 ]] || o+=(--network $N -e "JVMOS_DNS=[fd77:b::1]") # not the name server of a network of its own, which tap cannot reach
  local t=$EPOCHREALTIME
  docker run -d --name $N --cpus $CPUS -m $MEM "${PIN[@]}" "${o[@]}" ${EXTRA:-} jvbench-spring >/dev/null || return 1
  address; python3 -I - $IP $t <<'P'
import socket, sys, time
ip, t0 = sys.argv[1].strip("[]"), float(sys.argv[2])
while time.time() - t0 < 120:
    try:
        with socket.create_connection((ip, 8080), timeout=0.2) as c:
            c.settimeout(5); c.sendall(b"GET /hello?name=x HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            if b" 200" in c.recv(64): print(round((time.time() - t0) * 1000)); sys.exit()
    except OSError: pass
    time.sleep(0.01)
sys.exit(1)
P
}
stop() { docker rm -f $N >/dev/null 2>&1; }
busy() { awk '/^cpu /{print $2+$3+$4+$7+$8}' /proc/stat; }
load() { local c; c=$(busy); "${LOADPIN[@]}" wrk --latency -t $(($1 < 2 ? 1 : 2)) -c $1 -d ${3}s "http://$IP:8080$2" 2>&1; echo "Host-CPU-ticks: $(($(busy) - c))"; }
memory() { # MiB: what counts against the limit without the page cache; of that, what is not the machine's memory (QEMU, launcher, kernel)
  local id cg; id=$(docker inspect -f '{{.Id}}' $N); cg=$(find /sys/fs/cgroup -type d -name "*$id*" 2>/dev/null | grep -v '/init$' | head -1)
  python3 -I - "$cg" <<'P'
import glob, os, re, sys
cg = sys.argv[1]
if not os.path.exists(cg + '/cgroup.procs') or not os.path.exists(cg + '/memory.current'): sys.exit('no cgroup v2 figures')
stat = dict(l.split() for l in open(cg + '/memory.stat'))
used = int(open(cg + '/memory.current').read()) - int(stat['inactive_file'])
guest = 0
for p in open(cg + '/cgroup.procs').read().split():
    try:
        if 'qemu' not in os.readlink(f'/proc/{p}/exe') : continue
        size = max(int(m[1]) * {'M': 1024, 'G': 1 << 20}[m[2]] for m in re.finditer(r'\0-m\0(\d+)([MG])\0', open(f'/proc/{p}/cmdline').read()))
        t = open(f'/proc/{p}/smaps').read()
        guest = sum(int(r) for s, r in re.findall(r'^Size:\s+(\d+) kB\n(?:.*\n){2}Rss:\s+(\d+) kB', t, re.M) if int(s) == size)
    except (OSError, ValueError) as e: print('?', e, file=sys.stderr)
print(used >> 20, (used - guest * 1024) >> 20 if guest else '-')
P
}
LOADS=("hello 1 /hello?name=x" "hello 8 /hello?name=x" "hello 32 /hello?name=x" "spin 8 /spin?iters=200000" "64k 8 /size/65536")
bad=0
[ $STARTS = 0 ] || for r in $(seq 0 $STARTS); do for s in $SYSTEMS; do # number 0 fills the page cache and does not count
  t=$(boot $s) && { [ $r = 0 ] || echo "$s $t" >> $W/starts; } || { echo "$s did not start"; docker logs $N 2>&1 | tail -5; bad=1; }; stop
done; done
for r in $(seq $ROUNDS); do for s in $SYSTEMS; do
  boot $s > $W/first || { echo "$s did not start"; bad=1; stop; continue; }; address
  { load 8 "/hello?name=x" $WARM; load 8 "/spin?iters=200000" 3; load 8 /size/65536 3; } > /dev/null
  for l in "${LOADS[@]}"; do set -- $l; load $2 "$3" $SEC > $W/$s.$r.$1-$2.wrk; done
  echo "$s $(memory)" >> $W/memory
  load 500 /size/65536 $SEC > $W/many.wrk; echo "$s $(memory) $(awk '/^Requests.sec/ {print int($2)}' $W/many.wrk)" >> $W/many
  curl -g -s --max-time 10 "http://$IP:8080/hello" >/dev/null || { echo "$s did not survive 500 connections"; docker inspect -f '{{json .State}}' $N; bad=1; }
  stop
done; done
if [ "${STALLS:-0}" != 0 ]; then # answers that wait although nobody is busy: the packets around them
  mkdir -m 777 $W/cap; for r in $(seq $STALLS); do
    EXTRA="-v $W/cap:/cap -e JVMOS_PCAP=/cap/p" boot jvmos >/dev/null || { bad=1; stop; continue; }; address
    load 8 "/hello?name=x" 5 >/dev/null; for i in 1 2 3; do load 8 /size/65536 5 | grep -E "Latency  |Socket"; done; stop
    python3 -I tests/pcap-gaps.py $W/cap/p 0.4; rm -f $W/cap/p
  done
fi
[ $ROUNDS != 0 ] || exit $bad
python3 -I - "$W" $SYSTEMS <<'P' || bad=1
import glob, re, statistics, sys
w, systems = sys.argv[1], sys.argv[2:]
unit = {'us': 1, 'ms': 1000, 's': 1e6}; bad = []
def wrk(f):
    t = open(f).read(); d = {}
    if m := re.search(r'Requests/sec:\s+([\d.]+)', t): d['rps'] = float(m[1])
    for p in ('50', '99'):
        if m := re.search(rf'^\s+{p}%\s+([\d.]+)(us|ms|s)$', t, re.M): d['p' + p] = float(m[1]) * unit[m[2]]
    if m := re.search(r'^\s+Latency\s+\S+\s+\S+\s+([\d.]+)(us|ms|s)\s', t, re.M): d['max'] = float(m[1]) * unit[m[2]] / 1000
    m, c = re.search(r'(\d+) requests in', t), re.search(r'Host-CPU-ticks: (\d+)', t)
    if m and c and int(m[1]): d['cpu'] = int(c[1]) * 10000 / int(m[1])
    if len(d) < 5 or 'Non-2xx' in t or 'Socket errors' in t: bad.append(f.rsplit('/', 1)[1] + ': ' + ' '.join(re.findall(r'(?:Socket errors|Non-2xx).*', t)))
    return d
print(f'median (min-max){"":8}' + ''.join(f'{s:>26}' for s in systems))
for l in ('hello-1', 'hello-8', 'hello-32', 'spin-8', '64k-8'):
    runs = {s: [wrk(f) for f in sorted(glob.glob(f'{w}/{s}.*.{l}.wrk'))] for s in systems}
    for k, name in (('rps', 'req/s'), ('p50', 'p50 us'), ('p99', 'p99 us'), ('max', 'longest ms'), ('cpu', 'host CPU us/req')):
        row = ''
        for s in systems:
            x = [r[k] for r in runs[s] if k in r]
            row += f'{f"{statistics.median(x):.0f} ({min(x):.0f}-{max(x):.0f})" if x else "-":>26}'
        print(f'{l + " " + name:24}{row}')
def table(f, i):
    try: rows = [x.split() for x in open(f'{w}/{f}')]
    except OSError: rows = []
    out = ''
    for s in systems:
        x = [int(r[i]) for r in rows if r[0] == s and len(r) > i and r[i].isdigit()]
        out += f'{f"{statistics.median(x):.0f} ({min(x)}-{max(x)})" if x else "-":>26}'
    return out
print(f'{"docker run to answer, ms":24}{table("starts", 1)}')
print(f'{"memory after load, MiB":24}{table("memory", 1)}')
print(f'{"  outside the machine":24}{table("memory", 2)}')
print(f'{"500 connections, 64k:":24}{table("many", 3)}   req/s')
print(f'{"  memory after it, MiB":24}{table("many", 1)}')
print(f'{"  outside the machine":24}{table("many", 2)}')
print('errors:', '; '.join(bad) or 'none')
sys.exit(bool(bad))
P
exit $bad
