#!/usr/bin/env bash
# Boot the Spring Boot sample on jvmos and run checks.   spring-run.sh [SMP]
set -uo pipefail
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
sb_image || exit 1
N=${1:-2}; PIDF=/tmp/spr.pid; rm -f $PIDF
COMMON="DISK=$KROOT/out/root-sb.ext4 SMP=$N MEM=1G PIDFILE=$PIDF NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080"
env JAVADEV=1 $COMMON NET=user ${PIN:+taskset -c 2-$((N+3))} tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel --illegal-native-access=deny \
    -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
    -Djvmos.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > /tmp/spr.log 2>&1 < /dev/null &
t0=$(date +%s.%N)
for i in $(seq 600); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
echo "SMP=$N: first response after $(echo "$(date +%s.%N) - $t0" | bc) s; $(grep -o 'Started Hello in [0-9.]* seconds' /tmp/spr.log)"
python3 $KROOT/tests/spring-test.py; rc=$?
if [ -n "${LOAD:-}" ]; then
  cat > /tmp/Load.java <<'J'
import java.net.*; import java.net.http.*; import java.util.concurrent.*; import java.util.concurrent.atomic.*;
public class Load { public static void main(String[] a) throws Exception {
  int conns = Integer.parseInt(a[0]); long end = System.nanoTime() + Long.parseLong(a[1]) * 1_000_000_000L;
  AtomicLong ok = new AtomicLong(), bad = new AtomicLong(); var ex = Executors.newFixedThreadPool(conns);
  for (int i = 0; i < conns; i++) ex.submit(() -> { var c = HttpClient.newHttpClient(); var r = HttpRequest.newBuilder(URI.create("http://127.0.0.1:18090/hello?name=x")).build();
    while (System.nanoTime() < end) { try { var resp = c.send(r, HttpResponse.BodyHandlers.ofString()); if (resp.statusCode() == 200 && resp.body().equals("hello x\n")) ok.incrementAndGet(); else bad.incrementAndGet(); } catch (Exception e) { bad.incrementAndGet(); } } });
  ex.shutdown(); ex.awaitTermination(1, TimeUnit.MINUTES); System.out.println("  load conns=" + conns + " ok=" + ok + " bad=" + bad + " rps=" + ok.get() / Long.parseLong(a[1])); } }
J
  for c in 1 8 32; do $([ "$(nproc)" -ge 16 ] && echo taskset -c 8-15) java /tmp/Load.java $c 6; done
fi
grep -ciE "exception|error" /tmp/spr.log | sed 's/^/log lines with exception|error: /'
kill $(cat $PIDF) 2>/dev/null; sleep 1
exit $rc
