#!/usr/bin/env bash
# Boot the Persist test application with the Java store and /data on two disks over and over; when one stops making
# progress, print its log and where every CPU is.
#   tests/hang-hunt.sh REF [REF...]   platform layers in turn ("." = the working tree)      env: SEC=600 PAR=3 SMP=2
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
W=$KROOT/out/hang; rm -rf $W; mkdir -p $W
(cd tests/appcompat && $MVN -q -B package -DskipTests) > $W/mvn.log 2>&1 || { tail -5 $W/mvn.log; exit 1; }
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/appcompat/target/appcompat.jar tools/mkroot.sh > $W/root.log 2>&1 || { tail -5 $W/root.log; exit 1; }
i=0; for ref in "$@"; do i=$((i+1)); mkdir -p $W/k$i
  if [ "$ref" = . ]; then cp -r platform $W/k$i/; else git -C .. archive "$ref" kernel/platform | tar -x --strip-components=1 -C $W/k$i; fi
  make -C $W/k$i/platform clean all > $W/k$i/make.log 2>&1 || { echo "$ref does not build"; exit 1; }
done
one() { local n=$1 k ref b=0 end=$((SECONDS + ${SEC:-600})); shift; while [ $SECONDS -lt $end ]; do k=0; for ref in "$@"; do k=$((k+1)); b=$((b+1))
  local T=$W/t$n; rm -rf $T; mkdir $T; truncate -s 64M $T/store $T/data; printf JVDATA01 | dd of=$T/data conv=notrunc status=none
  env KROOT=$W/k$k JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 VOLIMG=1 VOL=$T/data DATA=$T/store SMP=${SMP:-2} MEM=2G PIDFILE=$T/pid NETDEV=user,id=n0 NET=user \
    QEMU_EXTRA="-monitor unix:$T/mon,server,nowait" tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel,ALL-UNNAMED \
    --illegal-native-access=deny -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
    -Djvmos.main=Persist -Djvmos.args=churn -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $T/log 2>&1 < /dev/null &
  local q=$! r=hang; for j in $(seq 300); do grep -aq '^FAILURES: 0' $T/log && { r=ok; grep -aq '/data is persistent' $T/log || r=NOT-PERSISTENT; break; }; kill -0 $q 2>/dev/null || { r=died; break; }; sleep 0.1; done
  echo "$ref $r" >> $W/results
  if [ $r != ok ]; then { echo "##### $ref $r (slot $n boot $b)"; tail -c 3000 $T/log | cut -c1-220
    for s in 1 2 3; do python3 -I - $T/mon $W/k$k/platform/jvmos.elf <<'P'
import re, socket, subprocess, sys, time
s = socket.socket(socket.AF_UNIX); s.settimeout(3)
try:
    s.connect(sys.argv[1]); time.sleep(.2); s.recv(9999); s.sendall(b"info registers -a\n"); time.sleep(.5); d = s.recv(1 << 20).decode(errors="replace")
except OSError as e: sys.exit(f"monitor: {e}")
for c in d.split("CPU#")[1:]:
    g = lambda r: (re.search(r + r"=\s*([0-9a-f]+)", c) or [0, "0"])[1]
    w = subprocess.run(["addr2line", "-fpe", sys.argv[2], g("RIP")], capture_output=True, text=True).stdout.strip()
    print(f"cpu {c[:2].strip()} rip {g('RIP')} rfl {g('RFL')} rsp {g('RSP')} hlt {g('HLT')}  {w}")
P
    sleep 1; done; } > $W/bad.$n.$b; fi
  [ -f $T/pid ] && kill -9 $(cat $T/pid) 2>/dev/null; wait $q 2>/dev/null
done; done; }
for n in $(seq ${PAR:-3}); do one $n "$@" & done; wait
sort $W/results | uniq -c; cat $W/bad.* 2>/dev/null | head -${LINES_MAX:-250}
