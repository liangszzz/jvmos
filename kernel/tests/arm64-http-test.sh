#!/usr/bin/env bash
# arm64: an HTTP application behind the Java network stack, reached from outside the machine.
# QEMU's user-mode network now and then resets one of many simultaneous connections itself (packet captures show no reset from the
# machine; it happens with the x86 version too). With a tap device (TAP=jvt1 HOST=10.91.0.2 GW=10.91.0.1) nothing is in between.
#   JAVA_HOME=... java/build.sh && tools/mkroot-arm64.sh && make -C platform ARCH=arm64 && tests/arm64-http-test.sh
KROOT=$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)
PORT=${PORT:-18080} LOG=${LOG:-/tmp/arm64-http.$$.log}
HOST=${HOST:-} GW=${GW:-10.0.2.2}
NET=${TAP:-user} FWD=$PORT:8080 timeout "${T:-60}" "${RUN:-$KROOT/tools/run-arm64.sh}" --module-path /jvmos/mods --add-modules jdk.httpserver --enable-native-access=jvmos.kernel \
  --illegal-native-access=deny -cp /app -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=${HOST:-10.0.2.15} -Djvmos.gw=$GW \
  -Djvmos.main=HttpHello -m jvmos.kernel/jvmos.kernel.Kernel > "$LOG" 2>&1 < /dev/null &
Q=$!
python3 -I - "$([ -n "$HOST" ] && echo 8080 || echo "$PORT")" "$LOG" "$Q" "${HOST:-127.0.0.1}" <<'PY'
import sys, os, time, hashlib, http.client, concurrent.futures as cf
port, log, q, host = int(sys.argv[1]), sys.argv[2], int(sys.argv[3]), sys.argv[4]
def rq(m, p, b=None):
    c = http.client.HTTPConnection(host, port, timeout=20); c.request(m, p, b); r = c.getresponse(); d = r.read(); c.close(); return r.status, d
t0 = time.time(); fails = 0
def check(ok, what):
    global fails; print(("  ok   " if ok else "  FAIL ") + what); fails += not ok
while b"HTTP server on port" not in open(log, "rb").read():
    if time.time() - t0 > 40: print(open(log, errors="replace").read()[-3000:]); print("FAILURES: 1"); sys.exit(1)
    time.sleep(0.2)
print("  up after %.1f s" % (time.time() - t0))
s, d = rq("GET", "/"); check(s == 200 and b"Hello from" in d, "GET /: " + d.decode().strip())
big = os.urandom(1 << 20); s, d = rq("POST", "/echo", big); check(s == 200 and d == big, "1 MiB there and back unchanged")
def one(i):
    b = hashlib.sha256(str(i).encode()).digest() * (1 + i % 200); return rq("POST", "/echo", b) == (200, b)
t = time.time()
with cf.ThreadPoolExecutor(16) as ex: r = list(ex.map(one, range(400)))
check(all(r), "400 requests, 16 at a time, all answers right: %d (%.0f/s)" % (sum(r), 400 / (time.time() - t)))
print("FAILURES: %d" % fails); sys.exit(fails != 0)
PY
rc=$?
kill $Q 2>/dev/null; wait $Q 2>/dev/null
echo "log: $LOG"; exit $rc
