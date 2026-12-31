#!/usr/bin/env bash
# Name resolution (jvmos DnsProvider over the Java UDP stack) and UDP datagram channels of the main class, against fake
# DNS servers and a UDP echo server on the host (10.0.2.2 in QEMU user networking), plus the policies.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
sb_image || exit 1
PID=/tmp/dn.pid; LOG=/tmp/dn.log; fails=0; P=18094
ok() { echo "  ok   $1"; }
bad() { echo "  FAIL $1"; fails=$((fails+1)); }
boot() {
  rm -f $PID
  (env JAVADEV=1 DISK=$KROOT/out/root-sb.ext4 SMP=2 MEM=1G PIDFILE=$PID NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:$P-:8080,hostfwd=udp:127.0.0.1:19999-:9999 NET=user $PIN tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 -Djvmos.gw=10.0.2.2 -Djvmos.main=org.springframework.boot.loader.launch.JarLauncher "$@" -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < /dev/null &)
  for i in $(seq 300); do curl -sf --max-time 1 http://127.0.0.1:$P/hello >/dev/null && return 0; sleep 0.1; done; return 1
}
stop() { kill $(cat $PID) 2>/dev/null; sleep 1; }
res() { curl -s --max-time ${2:-15} "http://127.0.0.1:$P/resolve?name=$1"; }
udp() { curl -s --max-time 15 "http://127.0.0.1:$P/udp?host=$1&port=$2&size=$3&connect=${4:-false}"; }
qcount() { grep -c "^$1 $2 1$" /tmp/dns.q; }

python3 $KROOT/tests/fakedns.py > /tmp/dns.srv 2>&1 &
SRV=$!; sleep 1
python3 - <<'PY' &
import http.server, socketserver
class H(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        b = b"x" * int(self.path.rsplit("/", 1)[1]); self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
class S(socketserver.ThreadingMixIn, http.server.HTTPServer): daemon_threads = True; allow_reuse_address = True
S(("0.0.0.0", 18555), H).serve_forever()
PY
WEB=$!
trap 'kill $SRV $WEB 2>/dev/null; kill $(cat $PID 2>/dev/null) 2>/dev/null' EXIT

echo "== resolver, two servers (5353 answers SERVFAIL for sf.test); the JDK own address cache is off so that the resolver cache is what is tested"
boot -Djvmos.dns=10.0.2.2:5353,10.0.2.2:5354 -Dsun.net.inetaddr.ttl=0 -Dsun.net.inetaddr.negative.ttl=0 || bad "no boot"
r=$(res a.test); case "$r" in "10.9.8.1 ("*) ok "A record: $r";; *) bad "a.test: $r";; esac
res a.test >/dev/null; res a.test >/dev/null
[ "$(qcount 5353 a.test)" = 1 ] && ok "three lookups, one query (cached)" || bad "a.test queried $(qcount 5353 a.test) times"
r=$(res six.test); case "$r" in "10.9.8.11 fd00:0:0:0:0:0:0:5 ("*) ok "A and AAAA (the VM has a global IPv6 address), IPv4 first: $r";; *) bad "six.test: $r";; esac
r=$(res only6.test); case "$r" in "fd00:0:0:0:0:0:0:6 ("*) ok "a name that has IPv6 alone: $r";; *) bad "only6.test: $r";; esac
r=$(res multi.test); case "$r" in "10.9.8.2 10.9.8.3 ("*) ok "two addresses: $r";; *) bad "multi.test: $r";; esac
r=$(res big.test); [ "$(echo $r | wc -w)" -ge 20 ] && ok "20 addresses in one answer" || bad "big.test: $r"
r=$(res chain.test); case "$r" in "10.9.8.4 ("*) ok "CNAME chain in reverse order: $r";; *) bad "chain.test: $r";; esac
r=$(res nx.test); case "$r" in "UNKNOWN nx.test: Name or service not known ("*) ok "NXDOMAIN: $r";; *) bad "nx.test: $r";; esac
res nx.test >/dev/null; [ "$(qcount 5353 nx.test)" = 1 ] && ok "NXDOMAIN is cached for a moment" || bad "nx.test queried $(qcount 5353 nx.test) times"
r=$(res drop1.test); ms=$(echo "$r" | sed -E 's/.*\(([0-9]+) ms\).*/\1/')
case "$r" in "10.9.8.8 ("*) [ "$ms" -ge 900 ] && [ "$ms" -lt 3000 ] && ok "lost first query: retried after about a second ($r)" || bad "drop1 timing: $r";; *) bad "drop1.test: $r";; esac
r=$(res spoof.test); case "$r" in "10.9.8.9 ("*) ok "forged replies (wrong id, wrong question) are ignored: $r";; *) bad "spoof.test: $r";; esac
r=$(res sf.test); case "$r" in "10.9.8.10 ("*) ok "SERVFAIL from the first server: the second one answers: $r";; *) bad "sf.test: $r";; esac
res short.test >/dev/null; sleep 6; res short.test >/dev/null
[ "$(qcount 5353 short.test)" = 2 ] && ok "a 1 s TTL is kept for the 5 s minimum, then asked again" || bad "short.test queried $(qcount 5353 short.test) times"
r=$(res localhost); case "$r" in *127.0.0.1*) ok "single-label names go to the built-in resolver: $r";; *) bad "localhost: $r";; esac
r=$(res "a..test"); case "$r" in UNKNOWN*) ok "invalid name: $r";; *) bad "a..test: $r";; esac

echo "== java.net.http with a host name (the resolver feeding the NIO provider)"
r=$(curl -s --max-time 30 "http://127.0.0.1:$P/fetch?url=http://web.test:18555/size/5000")
case "$r" in "200 5000 "*) ok "HttpClient GET http://web.test:18555/size/5000: $r";; *) bad "fetch by name: $r";; esac

echo "== UDP datagram channels"
for n in 1 512 1472; do
  r=$(udp 10.0.2.2 7007 $n); [ "$r" = "got $n from /10.0.2.2:7007 identical=true" ] && ok "echo of $n bytes (send/receive)" || bad "echo $n: $r"
done
r=$(udp 10.0.2.2 7007 700 true); [ "$r" = "got 700 from /10.0.2.2:7007 identical=true" ] && ok "echo of 700 bytes on a connected channel (write/read)" || bad "connected echo: $r"
r=$(udp echo.test 7007 64); [ "$r" = "got 64 from /10.0.2.2:7007 identical=true" ] && ok "UDP to a host name (resolved first)" || bad "echo by name: $r"
r=$(udp 10.0.2.2 7007 1473); case "$r" in *"Message too long"*) ok "1473 bytes: refused (no fragmentation): $r";; *) bad "oversize: $r";; esac
( sleep 1; python3 - <<'PY'
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.settimeout(5)
s.sendto(b"hello from the host", ("127.0.0.1", 19999))
print("reply:", s.recvfrom(100)[0].decode(), flush=True)
PY
) > /tmp/dn.in 2>&1 &
r=$(curl -s --max-time 15 "http://127.0.0.1:$P/udp/listen?port=9999&waitMs=8000"); sleep 1
[ "$r" = "got [hello from the host]" ] && grep -q "reply: re:hello from the host" /tmp/dn.in && ok "inbound datagram on a bound port, and the answer back to its sender" || bad "inbound: $r / $(cat /tmp/dn.in)"
r=$(python3 - $P <<'PY'
import socket, sys, threading, urllib.request
n, lost, odd = 200, 0, 0 # the application closes the channel right after send(): the datagram has to go out all the same
for i in range(n):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); out = []
    def listen():
        try: out.append(urllib.request.urlopen(f"http://127.0.0.1:{sys.argv[1]}/udp/listen?port=9999&waitMs=5000", timeout=15).read())
        except OSError as e: out.append(e)
    t = threading.Thread(target=listen); t.start()
    while t.is_alive(): s.sendto(b"n%d" % i, ("127.0.0.1", 19999)); t.join(0.02) # until it is bound and has one
    if out != [b"got [n%d]\n" % i]: odd += 1; continue
    s.settimeout(1)
    try: s.recv(100)
    except TimeoutError: lost += 1
print(f"{lost} of {n} lost, {odd} odd")
PY
); [ "$r" = "0 of 200 lost, 0 odd" ] && ok "a datagram sent right before close() goes out ($r)" || bad "send, then close: $r"
r=$(curl -s --max-time 15 "http://127.0.0.1:$P/udp/listen?port=9999&waitMs=500"); [ "$r" = "TIMEOUT" ] && ok "bound port is free again after the channel closed" || bad "rebind: $r"
python3 - <<'PY'
import socket
s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
for i in range(30000): s.sendto(b"x" * 200, ("127.0.0.1", 19999))
PY
sleep 1
[ "$(curl -s --max-time 5 http://127.0.0.1:$P/hello)" = "hello jvmos" ] && ok "30000 datagrams to a port nobody listens on: the VM is still serving" || bad "VM unresponsive after the UDP flood"
r=$(res a.test); case "$r" in "10.9.8.1 ("*) ok "and still resolves: $r";; *) bad "resolve after flood: $r";; esac
stop

echo "== policies: connect=10.0.2.2:5353 grant=8080 udp=2 dns=off"
boot -Djvmos.dns=10.0.2.2:5353 -Djvmos.main.connect=10.0.2.2:5353,10.0.2.2:18555 -Djvmos.main.grant=8080 || bad "no boot"
r=$(res a.test); case "$r" in "10.9.8.1 ("*) ok "name resolution is not subject to connect=: $r";; *) bad "a.test with policy: $r";; esac
r=$(udp 10.0.2.2 7007 10); case "$r" in *"Permission denied"*) ok "UDP to a destination that is not granted: $r";; *) bad "udp policy: $r";; esac
r=$(curl -s --max-time 10 "http://127.0.0.1:$P/udp/listen?port=9999&waitMs=500"); case "$r" in *"is not granted"*) ok "UDP bind to a port that is not granted: $r";; *) bad "bind policy: $r";; esac
stop
boot -Djvmos.dns=10.0.2.2:5353 -Djvmos.main.dns=off || bad "no boot"
r=$(res a.test); case "$r" in "UNKNOWN a.test: name resolution is not granted"*) ok "dns=off: $r";; *) bad "dns=off: $r";; esac
r=$(res localhost); case "$r" in *127.0.0.1*) ok "dns=off leaves single-label names alone: $r";; *) bad "localhost dns=off: $r";; esac
stop

echo "== IPv4 only (jvmos.ip6=off): no AAAA queries"
before=$(grep -c ' 28$' /tmp/dns.q)
boot -Djvmos.dns=10.0.2.2:5353 -Djvmos.ip6=off || bad "no boot"
r=$(res six.test); case "$r" in "10.9.8.11 ("*) [ "$(grep -c ' 28$' /tmp/dns.q)" = "$before" ] && ok "only the A record, nothing else asked: $r" || bad "AAAA queries were sent";; *) bad "six.test without IPv6: $r";; esac
stop

echo "== the slirp resolver (10.0.2.3), if the host can resolve names"
if python3 -c "import socket; socket.gethostbyname('example.com')" 2>/dev/null; then
  boot -Djvmos.dns=10.0.2.3 || bad "no boot"
  want=$(python3 -c "import socket; print(' '.join(sorted(set(a[4][0] for a in socket.getaddrinfo('example.com', 80, socket.AF_INET)))))")
  r=$(res example.com 20); got=$(echo "$r" | sed -E 's/ \(.*//')
  case "$r" in UNKNOWN*) bad "example.com: $r";; *) python3 - "$want" "$got" <<'PY' && ok "example.com via 10.0.2.3: $r" || bad "example.com: wanted $want, got $r"
import sys; w = set(sys.argv[1].split()); g = set(sys.argv[2].split()); sys.exit(0 if w & g else 1)
PY
  ;; esac
  stop
else echo "  skip (the host cannot resolve names)"; fi
echo "FAILURES: $fails"
