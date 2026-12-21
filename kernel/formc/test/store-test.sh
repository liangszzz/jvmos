#!/usr/bin/env bash
# Persistent store (jkern.api.Store) on a second virtio-blk disk handled by the Java kernel:
# persistence across reboots, kill -9 of the VM, the store=off policy and the store quota.
. /data/formbc/formc/modules.sh; FBC=/data/formbc; cd $FBC; . /data/jvmos/env.sh; export FBC
DATA=/data/formbc/out/jk-data.img; PID=/tmp/st.pid; LOG=/tmp/st.log
fails=0
ok() { echo "  ok   $1"; }
bad() { echo "  FAIL $1"; fails=$((fails+1)); }
boot() { # boot <extra -D args>; waits for the HTTP port
  rm -f $PID
  (env JAVADEV=1 DISK=$FBC/out/root-sb.ext4 DATA=$DATA SMP=2 MEM=1G PIDFILE=$PID NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18091-:8080 NET=user taskset -c 2-5 ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher "$@" -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &)
  for i in $(seq 300); do curl -sf --max-time 1 http://127.0.0.1:18091/hello >/dev/null && return 0; sleep 0.1; done; return 1
}
stop() { kill $(cat $PID) 2>/dev/null; sleep 1; }
hardkill() { kill -9 $(cat $PID) 2>/dev/null; sleep 1; }

rm -f $DATA; truncate -s 64M $DATA
echo "== first boot on a blank disk"
boot || bad "no boot"
grep "store:" $LOG | head -2
python3 - <<'PY' && ok "put, get, overwrite, delete, keys over HTTP" || bad "basic operations"
import http.client, os, hashlib
def rq(m, p, body=None):
    c = http.client.HTTPConnection("127.0.0.1", 18091, timeout=30); c.request(m, p, body); r = c.getresponse(); d = r.read(); return r.status, d
assert rq("PUT", "/kv/a", b"hello")[0] == 200
assert rq("GET", "/kv/a") == (200, b"hello")
assert rq("GET", "/kv/none")[0] == 404
big = os.urandom(2 << 20); assert rq("PUT", "/kv/big", big)[0] == 200
s, d = rq("GET", "/kv/big"); assert s == 200 and d == big
rq("PUT", "/kv/a", b"world"); assert rq("GET", "/kv/a")[1] == b"world"
assert rq("PUT", "/kv/gone", b"x")[0] == 200 and rq("DELETE", "/kv/gone")[0] == 200 and rq("DELETE", "/kv/gone")[0] == 404
s, d = rq("GET", "/kv"); assert d.split(b"\n")[:2] == [b"a", b"big"], d
open("/tmp/st.big", "wb").write(big)
PY
stop

echo "== reboot: the data is still there"
boot || bad "no reboot"
grep "store:" $LOG | head -2
python3 - <<'PY' && ok "data identical after a reboot" || bad "data changed across the reboot"
import http.client
def rq(m, p, body=None):
    c = http.client.HTTPConnection("127.0.0.1", 18091, timeout=30); c.request(m, p, body); r = c.getresponse(); d = r.read(); return r.status, d
assert rq("GET", "/kv/a") == (200, b"world")
assert rq("GET", "/kv/big")[1] == open("/tmp/st.big", "rb").read()
assert rq("GET", "/kv/gone")[0] == 404
PY

echo "== speed: 300 sequential durable puts of 4 KiB, then a read of each"
python3 - <<'PY'
import http.client, time, os
c = http.client.HTTPConnection("127.0.0.1", 18091, timeout=30)
v = os.urandom(4096); t = time.time()
for i in range(300):
    c.request("PUT", "/kv/speed%d" % i, v); r = c.getresponse(); r.read(); assert r.status == 200
w = time.time() - t; t = time.time()
for i in range(300):
    c.request("GET", "/kv/speed%d" % i); r = c.getresponse(); assert r.read() == v
print("  300 puts: %.2f s (%.1f ms each, each flushed), 300 gets: %.2f s (%.1f ms each)" % (w, w / 300 * 1000, time.time() - t, (time.time() - t) / 300 * 1000))
PY
stop

echo "== kill -9 of the whole VM while a client writes"
for round in 1 2 3; do
  boot || bad "no boot (round $round)"
  rm -f /tmp/st.acked
  python3 - $round <<'PY' &
import http.client, sys, hashlib, time, threading
rnd = sys.argv[1]
def val(i): return hashlib.sha256(("%s-%d" % (rnd, i)).encode()).digest() * (50 + i % 200)
acked = open("/tmp/st.acked", "w")
i = 0
try:
    c = http.client.HTTPConnection("127.0.0.1", 18091, timeout=10)
    while True:
        c.request("PUT", "/kv/r%s_%d" % (rnd, i), val(i)); r = c.getresponse(); r.read()
        if r.status != 200: break
        acked.write("%d\n" % i); acked.flush(); i += 1
except Exception: pass
PY
  WPID=$!
  sleep 2.5; hardkill; wait $WPID 2>/dev/null
  n=$(wc -l < /tmp/st.acked); echo "  round $round: $n puts acknowledged before the kill"
  boot || bad "no boot after the kill (round $round)"
  python3 - $round $n <<'PY' && ok "round $round: all $n acknowledged puts present and intact" || bad "round $round: an acknowledged put was lost or damaged"
import http.client, sys, hashlib
rnd, n = sys.argv[1], int(sys.argv[2])
def val(i): return hashlib.sha256(("%s-%d" % (rnd, i)).encode()).digest() * (50 + i % 200)
c = http.client.HTTPConnection("127.0.0.1", 18091, timeout=30)
for i in range(n):
    c.request("GET", "/kv/r%s_%d" % (rnd, i)); r = c.getresponse(); d = r.read()
    assert r.status == 200 and d == val(i), "key %d" % i
c.request("GET", "/kv/r%s_%d" % (rnd, n)); r = c.getresponse(); d = r.read()
assert r.status == 404 or d == val(n), "the in-flight put is half there"
PY
  stop
done

echo "== policy: jkern.main.store=off"
boot -Djkern.main.store=off || bad "no boot"
code=$(curl -s -o /dev/null -w "%{http_code}" -X PUT --data x http://127.0.0.1:18091/kv/zzz)
[ "$code" = 500 ] && ok "the application is refused the store (HTTP $code)" || bad "store=off did not refuse (HTTP $code)"
grep -q "SecurityException" $LOG && ok "SecurityException in the application log" || bad "no SecurityException logged"
stop

echo "== quota: store:50k"
rm -f $DATA; truncate -s 64M $DATA
boot -Djkern.main.quota=store:50k || bad "no boot"
c1=$(curl -s -o /dev/null -w "%{http_code}" -X PUT -H "Content-Type: application/octet-stream" --data-binary @<(head -c 20000 /dev/urandom) http://127.0.0.1:18091/kv/q1)
c2=$(curl -s -o /dev/null -w "%{http_code}" -X PUT -H "Content-Type: application/octet-stream" --data-binary @<(head -c 20000 /dev/urandom) http://127.0.0.1:18091/kv/q2)
c3=$(curl -s -o /dev/null -w "%{http_code}" -X PUT -H "Content-Type: application/octet-stream" --data-binary @<(head -c 20000 /dev/urandom) http://127.0.0.1:18091/kv/q3)
[ "$c1 $c2 $c3" = "200 200 500" ] && ok "third 20 KB value is over the 50 KB quota ($c1 $c2 $c3)" || bad "quota behaviour: $c1 $c2 $c3"
stop
rm -f $DATA
echo "FAILURES: $fails"
