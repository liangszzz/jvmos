#!/usr/bin/env bash
# Port grants and connection quota of the main class (NioProvider): jkern.main.grant / jkern.main.quota
. /data/formbc/formc/modules.sh; FBC=/data/formbc; cd $FBC; . /data/jvmos/env.sh; export FBC
fails=0
ok() { echo "  ok   $1"; }
bad() { echo "  FAIL $1"; fails=$((fails+1)); }
boot() { # boot <java -D args...>; waits until port answers or 25 s
  rm -f /tmp/gr.pid
  (env JAVADEV=1 DISK=$FBC/out/root-sb.ext4 SMP=2 MEM=1G PIDFILE=/tmp/gr.pid NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080 NET=user taskset -c 2-5 ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher "$@" -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > /tmp/gr.log 2>&1 < /dev/null &)
  for i in $(seq 250); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && return 0; grep -q "failed:" /tmp/gr.log && return 1; sleep 0.1; done; return 1
}
stop() { kill $(cat /tmp/gr.pid) 2>/dev/null; sleep 1; }

echo "== port not granted"
if boot -Djkern.main.grant=9999; then bad "Tomcat started on a port that was not granted"; else ok "Tomcat could not start"; fi
grep -q "bind denied: port 8080 is not granted" /tmp/gr.log && ok "kernel logged the denied bind" || bad "no 'bind denied' log line"
stop

echo "== port granted, 4 concurrent connections allowed"
if boot -Djkern.main.grant=8080 -Djkern.main.quota=conns:4; then ok "Tomcat started on the granted port"; else bad "Tomcat did not start"; fi
python3 - <<'PY'
import socket, time
def probe(n):
    socks, served, refused = [], 0, 0
    for i in range(n):
        try:
            s = socket.create_connection(("127.0.0.1", 18090), timeout=5)
            s.sendall(b"GET /hello HTTP/1.1\r\nHost: t\r\n\r\n"); socks.append(s)
        except OSError: refused += 1
    time.sleep(1)
    for s in socks:
        try:
            s.settimeout(2)
            d = s.recv(4096)
            if d.startswith(b"HTTP/1.1 200"): served += 1
            else: refused += 1
        except OSError: refused += 1
    for s in socks: s.close()
    return served, refused
s, r = probe(8)
print("  8 connections held open: %d served, %d refused" % (s, r))
import sys
sys.exit(0 if s == 4 and r == 4 else 1)
PY
[ $? = 0 ] && ok "exactly 4 served, 4 refused" || bad "quota not enforced as expected"
sleep 1
python3 - <<'PY'
import http.client, sys
c = http.client.HTTPConnection("127.0.0.1", 18090, timeout=5); c.request("GET", "/hello"); r = c.getresponse(); r.read()
sys.exit(0 if r.status == 200 else 1)
PY
[ $? = 0 ] && ok "after the connections closed, new ones are served again" || bad "slots were not given back"
stop
echo "FAILURES: $fails"
