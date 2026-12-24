#!/usr/bin/env bash
# How long a small request takes while the application is held to a CPU quota that four of its own threads want for
# themselves. Kernels in turn; the packets at the virtual NIC say where the time of a slow request went.
#   tests/fair-probe.sh REF [REF...]     like ab.sh: a revision or "." for the working tree, REF+jv.x=1 with an argument
# env: BOOTS=6  SEC=20 (per boot)  QUOTA=25  SMP=4  SLOW=300 (ms)
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
[ $# -gt 0 ] || { sed -n 2,6p "$0"; exit 2; }
sb_image || exit 1
W=$KROOT/out/fair; rm -rf "$W"; mkdir -p "$W"; PIDF=$W/pid; PORT=18094
i=0; for arg in "$@"; do
  i=$((i + 1)); ref=${arg%%+*}; mkdir -p $W/$i
  if [ "$ref" = . ]; then cp -r platform $W/$i/; else git -C .. archive "$ref" kernel/platform | tar -x --strip-components=1 -C $W/$i; fi
  make -C $W/$i/platform clean all > $W/$i/make.log 2>&1 || { echo "$arg does not build"; exit 1; }
done
for b in $(seq ${BOOTS:-6}); do i=0; for arg in "$@"; do
  i=$((i + 1)); extra=; [[ $arg == *+* ]] && extra=${arg#*+}; L=$W/$i/$b; rm -f $PIDF
  env KROOT=$W/$i EXTRA="$extra" JAVADEV=1 DISK=$KROOT/out/root-sb.ext4 SMP=${SMP:-4} MEM=1G PIDFILE=$PIDF NET=user \
    NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:$PORT-:8080 QEMU_EXTRA="-object filter-dump,id=f0,netdev=n0,file=$L.pcap,maxlen=200" $PIN \
    tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny \
    -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
    -Djvmos.main.quota=cpu:${QUOTA:-25} -Djvmos.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto \
    -m jvmos.kernel/jvmos.kernel.Kernel > $L.log 2>&1 < /dev/null &
  for k in $(seq 600); do curl -sf --max-time 5 http://127.0.0.1:$PORT/hello > /dev/null && break; sleep 0.1; done
  python3 -I - $PORT ${SEC:-20} > $L.lat <<'P'
import sys, threading, time, urllib.request
port, sec = sys.argv[1], float(sys.argv[2])
def get(p): return urllib.request.urlopen(f"http://127.0.0.1:{port}{p}", timeout=60).read()
n = 5_000_000; t = max(int(get(f"/spin?iters={n}").split()[0]), 1)
for _ in range(10): get("/hello")
n = int(n * 300 / max(int(get(f"/spin?iters={n}").split()[0]), 1)); end = time.time() + sec
def hog():
    while time.time() < end: get(f"/spin?iters={n}")
for _ in range(4): threading.Thread(target=hog).start(); time.sleep(0.05)
while time.time() < end:
    s = time.time()
    try: get("/hello")
    except Exception as e: print("ERROR", repr(e), file=sys.stderr)
    print("%.1f" % ((time.time() - s) * 1000)); time.sleep(0.02)
P
  [ -f $PIDF ] && kill $(cat $PIDF) 2>/dev/null; wait 2>/dev/null
done; done
python3 -I - "$W" ${SLOW:-300} "$@" <<'P'
import glob, struct, sys
w, slow, names = sys.argv[1], float(sys.argv[2]), sys.argv[3:]
def flows(f):
    d = open(f, 'rb').read(); o, fl = 24, {}
    while o + 16 <= len(d):
        s, us, cap, ln = struct.unpack('<IIII', d[o:o + 16]); p = d[o + 16:o + 16 + cap]; o += 16 + cap
        if len(p) < 54 or p[12:14] != b'\x08\x00' or p[23] != 6: continue
        t = 14 + (p[14] & 15) * 4; sp, dp, seq, ack, off, fg = struct.unpack('!HHIIBB', p[t:t + 14])
        if 8080 not in (sp, dp): continue
        n = struct.unpack('!H', p[16:18])[0] - (t - 14) - (off >> 4) * 4; inb = dp == 8080
        k = sp if inb else dp
        if inb and fg & 2 and not (k in fl and len(fl[k][-1]) < 3): fl.setdefault(k, []).append([])
        if k in fl: fl[k][-1].append((s + us / 1e6, inb, fg, n, p[t + (off >> 4) * 4:]))
    return [x for v in fl.values() for x in v]
for i, name in enumerate(names, 1):
    v = sorted(float(x) for f in glob.glob(f'{w}/{i}/*.lat') for x in open(f)); per = []
    for f in sorted(glob.glob(f'{w}/{i}/*.lat')):
        x = [float(y) for y in open(f)]; per.append('%.0f' % max(x) if x else '-')
    if not v: print(name, 'no samples'); continue
    q = lambda p: v[min(int(len(v) * p), len(v) - 1)]
    print(f'== {name}: {len(v)} requests, ms: p50 {q(.5):.0f} p90 {q(.9):.0f} p99 {q(.99):.0f} max {v[-1]:.0f}; slower than {slow:.0f}: {sum(x > slow for x in v)}, than 1000: {sum(x > 1000 for x in v)}; max per boot {" ".join(per)}')
    shown = 0
    for f in sorted(glob.glob(f'{w}/{i}/*.pcap')):
        fs = flows(f); hogs = sorted(x[0][0] for x in fs if any(b'GET /spin' in p[4] for p in x))
        for x in fs:
            if len(hogs) < 6 or x[0][0] < hogs[5]: continue # the four hogs do not run yet
            if not any(b'GET /hello' in p[4] for p in x): continue
            t0 = x[0][0]; first = lambda c: next(((p[0] - t0) * 1000 for p in x if c(p)), -1)
            sa, rq, rs = first(lambda p: not p[1] and p[2] & 2), first(lambda p: p[1] and p[3] > 0), first(lambda p: not p[1] and p[3] > 0)
            syn = sum(1 for p in x if p[1] and p[2] & 2)
            if (rs < 0 or rs > slow) and shown < 12:
                shown += 1; print(f'   {f.rsplit("/", 1)[1]}: SYN x{syn}, SYN-ACK after {sa:.1f} ms, request at {rq:.1f}, answer at {rs:.1f}')
P
