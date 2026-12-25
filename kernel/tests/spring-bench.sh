#!/usr/bin/env bash
# Throughput and latency of the Spring Boot sample on jvmos, in a Docker container and on a Linux guest: same JRE, JVM options, disk image, virtual
# NIC (tap, vhost where the host has it) and load (wrk, closed loop), the systems in turn. Then where jvmos spends the time:
# CPU busy, waiting for the giant lock, lock held (jv.stats=3, a boot of its own because the accounting is not free).
#   tests/spring-bench.sh           needs root (tap), wrk, ip, busybox and cpio
# env: SMPS="1 2 4"  ROUNDS=3  SEC=5 (per load)  WARM=15  SYSTEMS="jvmos linux linux-nomit"  PROF=1  PROFSYS=jvmos  PROBE=0 (seconds of tests/slow-probe.py on every jvmos variant)
#      LINUX=vmlinuz of a kernel with virtio-mmio, virtio-blk, virtio-net and ext4 built in (any Ubuntu generic one)
# jvmos-pollN: an idle CPU polls for N us before it halts (jv.idlepoll=N).
# container: docker run on the host's kernel, --cpus and -m like a pod's limits, a bridge network of its own; its root is the
#   tree of the disk image. Needs a Docker daemon on this kernel (inside a container: its socket and the docker command).
# STARTS=n: launch to the first answer, n times on 2 CPUs.  DENSITY=n: n instances side by side; what each takes from the
#   host's MemAvailable after a little load and 15 s of rest (the guests give free memory back: virtio-balloon).
# linux-nomit is the same guest with mitigations=off: jvmos runs the JVM in ring 0 and has none.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
sb_image || exit 1
W=$KROOT/out/spring-bench; rm -rf "$W"; mkdir -p "$W"; IMG=$KROOT/out/root-sb.ext4
SEC=${SEC:-5}; WARM=${WARM:-15}; SYSTEMS=${SYSTEMS:-jvmos linux linux-nomit}
STARTS=${STARTS:-0}; DENSITY=${DENSITY:-0}
# An instance has a number: network, names and files of its own. The host knows the MAC addresses beforehand: resolving them
# would let the first connection wait for up to a second.
MADE=
slot() {
  SLOT=$1; TAP=jvbench$1; GUEST=10.98.$1.2; PIDF=$W/pid.$1; MAC=52:54:00:12:34:$((50 + $1)); BOX=jvbench-app-$1
  [[ " $MADE " == *" $1 "* ]] && return
  ip tuntap del $TAP mode tap 2>/dev/null; ip tuntap add $TAP mode tap && ip addr add 10.98.$1.1/24 dev $TAP && ip link set $TAP up &&
    ip neigh replace $GUEST lladdr $MAC dev $TAP nud permanent || exit 1
  MADE="$MADE $1"
}
stop() { [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; [[ $SYSTEMS == *container* ]] && docker rm -f $BOX >/dev/null 2>&1; [ -z "$VM" ] || wait $VM 2>/dev/null; rm -f $PIDF; }
cleanup() {
  for i in $MADE; do slot $i; stop; done; wait 2>/dev/null; for i in $MADE; do ip tuntap del jvbench$i mode tap; done
  [[ $SYSTEMS == *container* ]] && { docker network disconnect -f jvbench "$(hostname)"; docker network rm jvbench; docker rmi jvbench-app; } >/dev/null 2>&1
}
VM=; trap cleanup EXIT; slot 0
VH=off; [ -w /dev/vhost-net ] && VH=on
echo "vhost=$VH, host CPUs: $(nproc), $(sed -n 's/^model name.*: //p' /proc/cpuinfo | head -1)"

if [[ $SYSTEMS == *linux* ]]; then
  [ -f "${LINUX:-}" ] || { echo "LINUX= is not a kernel"; exit 1; }
  I=$W/initramfs; mkdir -p $I/bin $I/newroot $I/dev $I/proc; cp "$(command -v busybox)" $I/bin/
  cat > $I/init <<INIT
#!/bin/busybox sh
b=/bin/busybox
\$b mount -t devtmpfs dev /dev
\$b mount -t ext4 -o ro /dev/vda /newroot
\$b mount -t proc proc /newroot/proc
\$b mount -t devtmpfs dev /newroot/dev
\$b mount -t tmpfs tmp /newroot/tmp
\$b ip link set lo up
\$b mount -t proc proc /proc
\$b ip addr add \$(\$b sed -n 's/.*jaddr=\([^ ]*\).*/\1/p' /proc/cmdline)/24 dev eth0
\$b ip link set eth0 up
exec \$b chroot /newroot /jre/bin/java \$(\$b sed -n 's/.*jargs=\([^ ]*\).*/\1/p' /proc/cmdline | \$b tr ',' ' ')
INIT
  chmod +x $I/init; (cd $I && find . | cpio -o -H newc 2>/dev/null | gzip -1) > $W/initrd.gz
fi

if [[ $SYSTEMS == *container* ]]; then
  mkdir -p $W/root; debugfs -R "rdump / $W/root" $IMG >/dev/null 2>&1
  [ -x $W/root/jre/bin/java ] && tar -C $W/root -c . | docker import - jvbench-app >/dev/null && docker network create --subnet 10.99.0.0/24 jvbench >/dev/null || { echo "no container image"; exit 1; }
  [ -f /.dockerenv ] && { docker network connect jvbench "$(hostname)" || exit 1; }
  BOXDEV=$(ip -o route get 10.99.0.10 | sed -n 's/.* dev \([^ ]*\) .*/\1/p')
  echo "container: docker $(docker version -f '{{.Server.Version}}'), kernel $(uname -r), cgroup v$(docker info -f '{{.CgroupVersion}}'), through $BOXDEV"
fi

# With 4 host CPUs the load gets two of its own while the guest has 1 or 2; a bigger guest shares all of them with the load.
place() { if [ "$(nproc)" -ge 4 ] && [ $1 -le 2 ]; then echo "taskset -c $2"; fi; }
# prints the milliseconds from <start> (seconds since the epoch) to the first good answer
first_answer() {
  exec python3 -I -c '
import socket, sys, time
ip, t0 = sys.argv[1], float(sys.argv[2])
while time.time() - t0 < 60:
    try:
        with socket.create_connection((ip, 8080), timeout=0.05) as c:
            c.settimeout(5); c.sendall(b"GET /hello HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            if b" 200" in c.recv(64): print(round((time.time() - t0) * 1000)); sys.exit()
    except OSError: pass
    time.sleep(0.005)
sys.exit(1)' "$1" "$2"
}
boot() { # boot <system> <cpus> <log> [stats]; FIRST=milliseconds to the first answer
  local mac=$MAC pin fa balloon=; pin=$(place $2 0,1); [ -n "${BALLOON:-}" ] && balloon="-device virtio-balloon-device,free-page-reporting=on"
  VM=; GUEST=10.98.$SLOT.2
  if [ $1 = container ]; then
    GUEST=10.99.0.$((10 + SLOT)); ip neigh replace $GUEST lladdr 02:42:0a:63:00:$((10 + SLOT)) dev $BOXDEV nud permanent
  fi
  first_answer $GUEST $EPOCHREALTIME > $W/first.$SLOT & fa=$!
  if [[ $1 = jvmos* ]]; then
    local x=; [[ $1 = jvmos-poll* ]] && x=jv.idlepoll=${1#jvmos-poll}
    env EXTRA=$x JAVADEV=1 DISK=$IMG SMP=$2 MEM=1G STATS=${4:-0} PIDFILE=$PIDF NET=$TAP VHOST=$VH MAC=$mac $pin tools/run.sh --module-path /jvmos/mods \
      --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny -cp /app/sbmin.jar \
      -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=$GUEST \
      -Djvmos.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $3 2>&1 < /dev/null &
    VM=$!
  elif [ $1 = container ]; then
    docker run -d --name $BOX --network jvbench --ip $GUEST --mac-address 02:42:0a:63:00:$((10 + SLOT)) --cpus $2 ${pin:+--cpuset-cpus 0,1} -m 1g --tmpfs /tmp \
      jvbench-app /jre/bin/java $JV_JVMFLAGS -Xshare:auto -cp /app/sbmin.jar org.springframework.boot.loader.launch.JarLauncher > $3 2>&1
  else
    local a="$JV_JVMFLAGS -Xshare:auto -cp /app/sbmin.jar org.springframework.boot.loader.launch.JarLauncher" m=
    [ $1 = linux-nomit ] && m=mitigations=off
    $pin qemu-system-x86_64 -machine microvm,acpi=off,pit=off,pic=off,rtc=off,isa-serial=on -enable-kvm -cpu host -smp $2 -m 1G \
      -nodefaults -no-user-config -nographic -no-reboot -serial stdio -kernel $LINUX -initrd $W/initrd.gz \
      -append "console=ttyS0 quiet panic=-1 reboot=t tsc=reliable $m jaddr=$GUEST jargs=$(echo $a | tr ' ' ',')" \
      -drive id=root,file=$IMG,format=raw,if=none,snapshot=on -device virtio-blk-device,drive=root \
      -netdev tap,id=n0,ifname=$TAP,script=no,downscript=no,vhost=$VH -device virtio-net-device,netdev=n0,mac=$mac $balloon -pidfile $PIDF > $3 2>&1 < /dev/null &
    VM=$!
  fi
  wait $fa; local rc=$?; FIRST=$(cat $W/first.$SLOT)
  [ $1 = container ] && docker logs $BOX > $3 2>&1
  [ $rc = 0 ] && return 0
  echo "$1 with $2 CPU(s) did not answer:"; tail -5 $3; return 1
}
# name connections path: a small answer, 0.2-0.5 ms of computing in the handler, and a big answer
LOADS=("hello 1 /hello?name=x" "hello 8 /hello?name=x" "hello 32 /hello?name=x" "spin 8 /spin?iters=200000" "64k 8 /size/65536")
hostcpu() { awk '/^cpu /{print $2+$3+$4+$7+$8}' /proc/stat; } # ticks the whole host was busy, the load generator included
load() { # load <cpus> <connections> <path> <seconds>
  local c; c=$(hostcpu)
  $(place $1 2,3) wrk --latency -t $(($2 < 2 ? 1 : 2)) -c $2 -d ${4}s "http://$GUEST:8080$3" 2>&1
  echo "Host-CPU-ticks: $(($(hostcpu) - c))"
}
warm() { load $1 8 "/hello?name=x" $WARM; load $1 8 "/spin?iters=200000" 3; load $1 8 /size/65536 3; } >/dev/null
bad=0
for smp in ${SMPS:-1 2 4}; do
  for r in $(seq ${ROUNDS:-3}); do for s in $SYSTEMS; do
    if boot $s $smp $W/$s.$smp.$r.log; then
      warm $smp
      for l in "${LOADS[@]}"; do set -- $l; load $smp $2 "$3" $SEC > $W/$s.$smp.$r.$1-$2.wrk; done
    else bad=1; fi
    stop
  done; done
  if [ "${PROF:-1}" = 1 ] && [ $smp -gt 1 ] && [[ $SYSTEMS == *jvmos* ]]; then # one CPU never waits for the lock
    L=$W/prof.$smp.log
    if boot ${PROFSYS:-jvmos} $smp $L 3; then
      warm $smp
      for l in "${LOADS[@]}"; do set -- $l
        sleep 5; n=$(wc -l < $L); load $smp $2 "$3" 16 > $W/prof.$smp.$1-$2.wrk # 16 s hold two whole 5 s windows
        tail -n +$((n + 1)) $L | tr -d '\r' > $W/prof.$smp.$1-$2.stat
      done
    else bad=1; fi
    stop
  fi
done
if [ $STARTS != 0 ]; then
  for r in $(seq 0 $STARTS); do for s in $SYSTEMS; do # number 0 fills the page cache and does not count
    if boot $s 2 $W/start.$s.$r.log; then
      sleep 0.2; [ $s = container ] && docker logs $BOX > $W/start.$s.$r.log 2>&1
      [ $r = 0 ] || echo "$s $FIRST $(grep -aoE 'Started Hello in [0-9.]+' $W/start.$s.$r.log | grep -oE '[0-9.]+$')" >> $W/starts
    else bad=1; fi
    stop; sleep 0.5
  done; done
fi
if [ $DENSITY != 0 ]; then
  avail() { sync; echo 3 > /proc/sys/vm/drop_caches; sleep 1; awk '/^MemAvailable/{print int($2/1024)}' /proc/meminfo; }
  export BALLOON=1
  for r in 1 2; do for s in $SYSTEMS; do
    before=$(avail); up=0; vms=
    for i in $(seq 0 $((DENSITY - 1))); do slot $i; boot $s 2 $W/dense.$s.$i.log && up=$((up + 1)) || bad=1; vms="$vms $VM"; load 2 8 "/hello?name=x" 5 > /dev/null; done
    sleep 15; after=$(avail)
    echo "$s $(((before - after) / DENSITY)) $up" >> $W/density
    VM=; for i in $(seq 0 $((DENSITY - 1))); do slot $i; stop; done; [ -z "${vms// }" ] || wait $vms 2>/dev/null; sleep 2
  done; done
  unset BALLOON; slot 0
fi
[ "${PROBE:-0}" = 0 ] || for smp in ${SMPS:-1 2 4}; do for s in $SYSTEMS; do
  [[ $s = jvmos* ]] || continue
  echo "== one request at a time, $s, $smp cpu(s)"
  if boot $s $smp $W/probe.$s.$smp.log; then warm $smp; $(place $smp 2,3) python3 tests/slow-probe.py $GUEST 8080 $PROBE $TAP; else bad=1; fi
  stop
done; done
python3 -I - "$W" $SYSTEMS <<'P' || bad=1
import glob, re, statistics, sys
w, systems = sys.argv[1], sys.argv[2:]
unit = {'us': 1, 'ms': 1000, 's': 1e6}
bad = []
def wrk(f):
    t = open(f).read(); d = {}
    if m := re.search(r'Requests/sec:\s+([\d.]+)', t): d['rps'] = float(m[1])
    for p in ('50', '99'):
        if m := re.search(rf'^\s+{p}%\s+([\d.]+)(us|ms|s)$', t, re.M): d['p' + p] = float(m[1]) * unit[m[2]]
    m, c = re.search(r'(\d+) requests in', t), re.search(r'Host-CPU-ticks: (\d+)', t)
    if m and c and int(m[1]): d['cpu'] = int(c[1]) * 10000 / int(m[1])
    if len(d) < 3 or 'Non-2xx' in t or 'Socket errors' in t: bad.append(f.rsplit('/', 1)[1] + ': ' + ' '.join(re.findall(r'(?:Socket errors|Non-2xx).*', t)))
    return d
loads = ['hello-1', 'hello-8', 'hello-32', 'spin-8', '64k-8']
smps = sorted({int(re.search(r'\.(\d+)\.', f.rsplit('/', 1)[1])[1]) for f in glob.glob(w + '/*.wrk')})
for smp in smps:
    print(f'== {smp} cpu(s): median (min-max)'); print(f'{"":24}' + ''.join(f'{s:>26}' for s in systems))
    for l in loads:
        runs = {s: [wrk(f) for f in sorted(glob.glob(f'{w}/{s}.{smp}.*.{l}.wrk'))] for s in systems}
        for k, name in (('rps', 'req/s'), ('p50', 'p50 us'), ('p99', 'p99 us'), ('cpu', 'host CPU us/req')):
            row = ''
            for s in systems:
                x = [r[k] for r in runs[s] if k in r]
                row += f'{f"{statistics.median(x):.0f} ({min(x):.0f}-{max(x):.0f})" if x else "-":>26}'
            print(f'{l + " " + name:24}{row}')
def lines(f):
    try: return [x.split() for x in open(f'{w}/{f}')]
    except OSError: return []
if t := lines('starts'):
    print('== start on 2 CPUs: median (min-max)')
    for s in systems:
        a, b = [int(x[1]) for x in t if x[0] == s], [float(x[2]) for x in t if x[0] == s and len(x) > 2]
        if a: print(f'{s:14} launch to first answer {statistics.median(a):.0f} ({min(a)}-{max(a)}) ms' + (f', Spring itself says {statistics.median(b):.2f} ({min(b)}-{max(b)}) s' if b else ''))
if t := lines('density'):
    print('== memory each instance takes from the host, MiB, each round (-m 1G)')
    for s in systems: print(f'{s:14} ' + ' '.join(x[1] for x in t if x[0] == s) + f'   instances up: {" ".join(x[2] for x in t if x[0] == s)}')
prof = glob.glob(w + '/prof.*.wrk')
if prof: print('== jvmos, where the time goes (% of all CPU time; "held": % of the wall time)')
if prof: print(f'{"":14}{"req/s":>8}{"busy":>7}{"waiting":>9}{"held":>7}{"locks/req":>11}{"contended":>11}{"shootdowns/s":>14}   top lock callers')
for smp in smps:
    for l in loads:
        try: t = open(f'{w}/prof.{smp}.{l}.stat').read()
        except OSError: continue
        r = wrk(f'{w}/prof.{smp}.{l}.wrk').get('rps', 0)
        # the first window started before the load did, a last one may end after it: take the second and third
        a = [list(map(int, x)) for x in re.findall(r'jvmos-lock: cpus \d+ busy (\d+) waiting (\d+) held (\d+)', t)][1:3]
        b = [list(map(int, x)) for x in re.findall(r'jvmos-smp: lock (\d+) contended (\d+) spins \d+ ipis \d+ shootdowns (\d+)', t)][1:3]
        c = re.split(r'jvmos-smp:', t)[2:4]
        top = {}
        for x in c:
            for addr, n in re.findall(r'jvmos-lockprof: (\w+) n=(\d+)', x): top[addr] = top.get(addr, 0) + int(n)
        if not a or not b or not r: print(f'{smp} cpu {l}: no figures'); continue
        av = lambda v, i: sum(x[i] for x in v) / len(v)
        n = av(b, 0)
        print(f'{f"{smp}cpu {l}":14}{r:8.0f}{av(a,0)/10:7.1f}{av(a,1)/10:9.1f}{av(a,2)/10:7.1f}{n/5/r:11.1f}{100*av(b,1)/max(n,1):10.1f}%{av(b,2)/5:14.0f}   '
              + ' '.join(f'{x}:{100*v/max(sum(y[0] for y in b),1):.0f}%' for x, v in sorted(top.items(), key=lambda i: -i[1])[:5]))
print('errors:', '; '.join(bad) or 'none')
sys.exit(bool(bad))
P
nm platform/jvmos.full | grep -i ' t ' | sort > $W/symbols
[ "${PROF:-1}" = 1 ] && echo "== callers"; cat $W/prof.*.stat 2>/dev/null | tr -d '\r' | sed -n 's/^.*jvmos-lockprof: \([0-9a-f]*\) .*/\1/p' | sort | uniq -c | sort -rn | awk '$2 && ++n<=12{print $2}' |
  while read a; do echo "$a $(addr2line -f -e platform/jvmos.full $a | tr '\n' ' ' | sed "s#$KROOT/##")"; done
exit $bad
