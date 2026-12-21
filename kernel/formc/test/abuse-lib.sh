# shared helpers for the abuse tests: boot the Spring sample with extra -D / JVM args, stop it
FBC=/data/formbc; cd $FBC; . /data/formbc/formc/modules.sh; . /data/jvmos/env.sh; export FBC
PID=/tmp/ab.pid; LOG=/tmp/ab.log; fails=0
ok() { echo "  ok   $1"; }
bad() { echo "  FAIL $1"; fails=$((fails+1)); }
boot() { JK_JVMFLAGS=${JK_JVMFLAGS-$JK_JVMFLAGS} # boot <args placed before -Xshare:auto>; SMP via $SMP
  rm -f $PID
  (${SUPERVISE:-} env JAVADEV=1 DISK=$FBC/out/root-sb.ext4 DATA=${DATA:-} SMP=${SMP:-2} MEM=1G PIDFILE=$PID NETDEV=user,id=n0,hostfwd=tcp:127.0.0.1:18093-:8080 NET=user taskset -c 2-5 ./run.sh --module-path /formc/mods --add-modules $JK_MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/sbmin.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=org.springframework.boot.loader.launch.JarLauncher "$@" -Xshare:auto -m jkern.kernel/jkern.kernel.Kernel > $LOG 2>&1 < /dev/null &)
  for i in $(seq 300); do curl -sf --max-time 1 http://127.0.0.1:18093/hello >/dev/null && return 0; sleep 0.1; done; return 1
}
stop() { pkill -f supervise.sh 2>/dev/null; kill $(cat $PID) 2>/dev/null; sleep 1; }
get() { curl -s --max-time ${2:-10} -o /dev/null -w "%{http_code}" "http://127.0.0.1:18093$1"; }
body() { curl -s --max-time ${2:-30} "http://127.0.0.1:18093$1"; }
