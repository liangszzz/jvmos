#!/usr/bin/env bash
# Outgoing TCP connections of the main class (NioProvider.openSocketChannel): java.net.http.HttpClient inside the
# Spring app fetches from a server on the host (10.0.2.2 in QEMU user networking), plus the connect policy.
. /data/formbc/formc/modules.sh; FBC=/data/formbc; cd $FBC; . /data/jvmos/env.sh; export FBC
PID=/tmp/cn.pid; LOG=/tmp/cn.log; fails=0
ok() { echo "  ok   $1"; }
bad() { echo "  FAIL $1"; fails=$((fails+1)); }
boot() {
  rm -f $PID
  (env JAVADEV=1 DISK=$FBC/out/root-sb.ext4 SMP=2 MEM=1G PIDFILE=$PID NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18092-:8080 NET=user taskset -c 2-5 ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.gw=10.0.2.2 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher "$@" -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &)
  for i in $(seq 300); do curl -sf --max-time 1 http://127.0.0.1:18092/hello >/dev/null && return 0; sleep 0.1; done; return 1
}
stop() { kill $(cat $PID) 2>/dev/null; sleep 1; }

# the host side: /size/N (pattern), /rand/N (random bytes, SHA-256 in a header-less side table), slow trickle
python3 - <<'PY' &
import http.server, socketserver, hashlib, os
class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def do_GET(self):
        n = int(self.path.rsplit("/", 1)[1])
        b = bytes(((i % 251) * 131 + 7) & 255 for i in range(n)) if self.path.startswith("/size/") else os.urandom(n)
        open("/tmp/cn.last_" + str(n), "w").write(hashlib.sha256(b).hexdigest())
        self.send_response(200); self.send_header("Content-Length", str(len(b))); self.end_headers(); self.wfile.write(b)
class S(socketserver.ThreadingMixIn, http.server.HTTPServer): daemon_threads = True; allow_reuse_address = True
S(("0.0.0.0", 18555), H).serve_forever()
PY
SRV=$!; sleep 1
trap 'kill $SRV 2>/dev/null; kill $(cat $PID 2>/dev/null) 2>/dev/null' EXIT
sha() { python3 -c "import hashlib,sys; print(hashlib.sha256(bytes(((i%251)*131+7)&255 for i in range(int(sys.argv[1])))).hexdigest())" $1; }

echo "== outgoing connections, no policy"
boot || bad "no boot"
r=$(curl -s --max-time 20 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18555/size/10")
[ "$r" = "200 10 $(sha 10)" ] && ok "small fetch: $r" || bad "small fetch: $r"
r=$(curl -s --max-time 60 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18555/size/3000000")
[ "$r" = "200 3000000 $(sha 3000000)" ] && ok "3 MB fetch has the right length and digest" || bad "3 MB fetch: $r"
r=$(curl -s --max-time 60 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18555/rand/1500000"); want=$(cat /tmp/cn.last_1500000)
[ "${r##* }" = "$want" ] && ok "random 1.5 MB body arrives intact" || bad "random body: $r vs $want"
python3 - <<'PY' && ok "24 parallel fetches of 200 KB, all correct" || bad "parallel fetches"
import urllib.request, concurrent.futures as cf, hashlib
want = hashlib.sha256(bytes(((i % 251) * 131 + 7) & 255 for i in range(200000))).hexdigest()
def one(i): return urllib.request.urlopen("http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18555/size/200000", timeout=60).read().decode().strip()
with cf.ThreadPoolExecutor(24) as ex: rs = list(ex.map(one, range(24)))
assert all(r == "200 200000 " + want for r in rs), rs[:3]
PY
r=$(curl -s --max-time 30 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18999/x")
case "$r" in ERR*) ok "closed port on the host: $r";; *) bad "closed port: $r";; esac
r=$(curl -s --max-time 30 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18555/size/10")
[ "$r" = "200 10 $(sha 10)" ] && ok "still working after a refused connection" || bad "broken after a refusal: $r"
stop

echo "== policy: jkern.main.connect=10.0.2.2:18555"
boot -Djkern.main.connect=10.0.2.2:18555 || bad "no boot"
r=$(curl -s --max-time 20 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18555/size/10")
[ "$r" = "200 10 $(sha 10)" ] && ok "granted destination works" || bad "granted destination: $r"
r=$(curl -s --max-time 20 "http://127.0.0.1:18092/fetch?url=http://10.0.2.2:18556/size/10")
case "$r" in ERR*) ok "other port refused: $r";; *) bad "other port not refused: $r";; esac
grep -q "connect denied: 10.0.2.2:18556" $LOG && ok "kernel logged the denied connect" || bad "no 'connect denied' log line"
stop
echo "FAILURES: $fails"
