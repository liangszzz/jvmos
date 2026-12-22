#!/usr/bin/env bash
# CPU cap / rate / connection limits and the cost of a frozen runaway worker.
set -uo pipefail
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
tools/mkroot.sh >/dev/null 2>&1 || exit 1
start() { # $1 = quota spec
  rm -f /tmp/jvq.log
  JAVADEV=1 SMP=2 NETDEV="user,id=n0,hostfwd=tcp:127.0.0.1:18080-:8080,hostfwd=tcp:127.0.0.1:18081-:8081" NET=user MEM=768M PIDFILE=/tmp/jvq.pid \
    taskset -c 2-5 tools/run.sh --module-path /jvmos/mods $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny \
    "-Djvmos.grant=app.items=8080;app.evil=8081" "-Djvmos.quota=$1" -Djvmos.stats=2 -Djvmos.ip=10.0.2.15 -m jvmos.kernel/jvmos.kernel.Kernel > /tmp/jvq.log 2>&1 &
  for i in $(seq 600); do curl -sf -o /dev/null --max-time 0.5 http://127.0.0.1:18081/ping && break; sleep 0.05; done
}
stop() { kill $(cat /tmp/jvq.pid) 2>/dev/null; sleep 1; }
load() { # path conns seconds -> prints "ok=N 503=N"
  python3 - "$@" <<'PY'
import sys, socket, threading, time
path, nconn, secs = sys.argv[1], int(sys.argv[2]), float(sys.argv[3])
res = {}
lock = threading.Lock()
def w():
    try:
        s = socket.create_connection(("127.0.0.1", 18081), timeout=5)
    except Exception:
        with lock: res["connfail"] = res.get("connfail", 0) + 1
        return
    end = time.time() + secs
    buf = b""
    try:
        while time.time() < end:
            s.sendall(("GET %s HTTP/1.1\r\nHost: t\r\n\r\n" % path).encode())
            while b"\r\n\r\n" not in buf: 
                d = s.recv(65536)
                if not d: raise EOFError
                buf += d
            head, _, rest = buf.partition(b"\r\n\r\n")
            n = 0
            for l in head.split(b"\r\n"):
                if l.lower().startswith(b"content-length"): n = int(l.split(b":")[1])
            while len(rest) < n: rest += s.recv(65536)
            buf = rest[n:]
            code = head.split()[1].decode()
            with lock: res[code] = res.get(code, 0) + 1
            if code == "503": time.sleep(0.01)
    except Exception:
        with lock: res["err"] = res.get("err", 0) + 1
ts = [threading.Thread(target=w) for _ in range(nconn)]
[t.start() for t in ts]; [t.join() for t in ts]
print(" ".join("%s=%d" % kv for kv in sorted(res.items())), "per-sec:", {k: round(v / secs) for k, v in res.items()})
PY
}
fails=0
chk() { if [ "$2" = ok ]; then echo "PASS $1 -- $3"; else echo "FAIL $1 -- $3"; fails=$((fails+1)); fi; }

echo "== no quota (baseline: 3 ms CPU per /burn, 1 connection, 4 s)"
start "app.items=conns:100"; load /burn 1 4; stop
echo "== cpu:25 (isolated worker, scheduler cap) -> ~25% of one CPU = ~80 burns/s"
start "app.evil=cpu:25"
out=$(load /burn 1 5); echo "$out"
ok=$(echo "$out" | sed -n 's/.*200=\([0-9]*\).*/\1/p'); ok=${ok:-0}
[ $((ok/5)) -ge 40 ] && [ $((ok/5)) -le 140 ] && chk "cpu cap" ok "$((ok/5)) req/s (3 ms each, cap 25%)" || chk "cpu cap" bad "$((ok/5)) req/s"
stop
echo "== rate:100 -> ~100 req/s, rest 503"
start "app.evil=rate:100"; out=$(load /ping 1 4); echo "$out"; r=$(echo "$out" | sed -n 's/.*200=\([0-9]*\).*/\1/p'); r=${r:-0}
[ $((r/4)) -ge 80 ] && [ $((r/4)) -le 160 ] && chk "rate" ok "$((r/4)) ok/s" || chk "rate" bad "$((r/4)) ok/s"
stop
echo "== conns:3 with 8 clients -> 3 served, 5 refused"
start "app.evil=conns:3"; out=$(load /ping 8 2); echo "$out"
c=$(echo "$out" | sed -n 's/.*connfail=\([0-9]*\).*/\1/p'); e=$(echo "$out" | sed -n 's/.*err=\([0-9]*\).*/\1/p')
[ $(( ${c:-0} + ${e:-0} )) -ge 4 ] && chk "conn limit" ok "refused $(( ${c:-0} + ${e:-0} )) of 8" || chk "conn limit" bad "$out"
stop
echo "== frozen runaway worker: host CPU used by QEMU (1 vCPU worth = 100%) before/after /spin"
start "app.evil=cpu:25,req_ms:300,restarts:0"
pid=$(cat /tmp/jvq.pid); sleep 1
# QEMU CPU time in ticks of 10 ms (ps counts whole seconds: too coarse to judge a 4 s window)
ticks() { awk '{print $14+$15}' /proc/$pid/stat; }
a=$(ticks); sleep 3; b=$(ticks)
echo "     idle: $(( (b-a)/3 ))% of a CPU"
curl -s -o /dev/null -w '%{http_code}\n' --max-time 5 http://127.0.0.1:18081/spin
a=$(ticks); sleep 8; b=$(ticks)
used=$(( (b-a)/8 ))
echo "     8 s after quarantine: ${used}% of a CPU"
# a runaway worker that still ran would take a whole CPU; the frozen one (1%) and the wake-ups it causes stay near 55%
[ $used -lt 80 ] && chk "frozen worker stops burning CPU" ok "${used}%" || chk "frozen worker stops burning CPU" bad "${used}%"
it=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 'http://127.0.0.1:18080/item?id=1')
[ "$it" = 200 ] && chk "items still served" ok "$it" || chk "items still served" bad "$it"
stop
echo "FAILURES: $fails"; exit $fails
