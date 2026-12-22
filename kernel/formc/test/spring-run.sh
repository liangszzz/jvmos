#!/usr/bin/env bash
# Boot the Spring Boot sample on jkern and run checks.   spring-run.sh c|b [SMP]
#   c: form C (Tomcat on the Java network stack through NioProvider)   b: form B (Tomcat on LKL sockets)
set -uo pipefail
. /data/formbc/formc/modules.sh; FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
M=${1:-c}; N=${2:-2}; PIDF=/tmp/spr.pid; rm -f $PIDF
COMMON="DISK=$FBC/out/root-sb.ext4 SMP=$N MEM=1G PIDFILE=$PIDF NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080"
if [ $M = c ]; then
  env JAVADEV=1 $COMMON NET=user taskset -c 2-$((N+3)) ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny \
    -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 \
    -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > /tmp/spr.log 2>&1 < /dev/null &
else
  env $COMMON NET=user IP=10.0.2.15 taskset -c 2-$((N+3)) ./run.sh -Xshare:auto -jar /app/sbmin.jar > /tmp/spr.log 2>&1 < /dev/null &
fi
t0=$(date +%s.%N)
for i in $(seq 600); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
echo "form $M SMP=$N: first response after $(echo "$(date +%s.%N) - $t0" | bc) s; $(grep -o 'Started Hello in [0-9.]* seconds' /tmp/spr.log)"
python3 $FBC/formc/test/spring-test.py; rc=$?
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
  for c in 1 8 32; do taskset -c 8-15 java /tmp/Load.java $c 6; done
fi
grep -ciE "exception|error" /tmp/spr.log | sed 's/^/log lines with exception|error: /'
kill $(cat $PIDF) 2>/dev/null; sleep 1
exit $rc
