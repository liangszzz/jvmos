#!/usr/bin/env bash
# par.sh <form c|b> <smp> <rounds> : boot the Spring sample once and hammer it with 150 parallel downloads
. /data/formbc/formc/modules.sh; FBC=/data/formbc; cd $FBC; . /data/jvmos/env.sh; export FBC
M=${1:-c}; N=${2:-4}; R=${3:-6}
rm -f /tmp/spr.pid
COMMON="DISK=$FBC/out/root-sb.ext4 SMP=$N MEM=1G PIDFILE=/tmp/spr.pid EXTRA=${EXTRA:-} NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080"
if [ $M = c ]; then
  (env JAVADEV=1 $COMMON NET=user taskset -c 2-$((N+3)) ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > /tmp/spr.log 2>&1 < /dev/null &)
else
  (env $COMMON NET=user IP=10.0.2.15 taskset -c 2-$((N+3)) ./run.sh -Xshare:auto -jar /app/sbmin.jar > /tmp/spr.log 2>&1 < /dev/null &)
fi
for i in $(seq 600); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
python3 formc/test/par150.py 18090 $R 150 ${GAP:-0}
kill $(cat /tmp/spr.pid); sleep 1
