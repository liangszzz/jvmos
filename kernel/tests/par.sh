#!/usr/bin/env bash
# par.sh <smp> <rounds> : boot the Spring sample once and hammer it with 150 parallel downloads
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
sb_image || exit 1
N=${1:-4}; R=${2:-6}
rm -f /tmp/spr.pid
COMMON="DISK=$KROOT/out/root-sb.ext4 SMP=$N MEM=1G PIDFILE=/tmp/spr.pid EXTRA=${EXTRA:-} NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18090-:8080"
(env JAVADEV=1 $COMMON NET=user taskset -c 2-$((N+3)) tools/run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > /tmp/spr.log 2>&1 < /dev/null &)
for i in $(seq 600); do curl -sf --max-time 1 http://127.0.0.1:18090/hello >/dev/null && break; sleep 0.1; done
python3 tests/par150.py 18090 $R 150 ${GAP:-0}
kill $(cat /tmp/spr.pid); sleep 1
