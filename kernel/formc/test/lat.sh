#!/usr/bin/env bash
# keep-alive latency of the Spring sample on form C.  EXTRA="jk...." SMP=n lat.sh
. /data/formbc/formc/modules.sh; FBC=/data/formbc; cd $FBC; . /data/jvmos/env.sh; export FBC
rm -f /tmp/spr.pid
(env JAVADEV=1 DISK=$FBC/out/root-sb.ext4 SMP=${SMP:-2} MEM=1G PIDFILE=/tmp/spr.pid EXTRA="${EXTRA:-}" NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080 NET=user taskset -c 2-7 ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > /tmp/spr.log 2>&1 < /dev/null &)
for i in $(seq 600); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done; sleep 1
python3 - <<PY
import http.client, time
c = http.client.HTTPConnection("127.0.0.1", 18090); ts=[]
for i in range(200):
    t=time.perf_counter(); c.request("GET","/hello"); c.getresponse().read(); ts.append((time.perf_counter()-t)*1000)
ts.sort(); print("SMP=${SMP:-2} ${EXTRA:-}: keep-alive latency ms: min %.2f p50 %.2f p90 %.2f max %.2f" % (ts[0], ts[100], ts[180], ts[-1]))
PY
kill $(cat /tmp/spr.pid); sleep 1
