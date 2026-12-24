#!/usr/bin/env bash
# /data survives restarts when the VM has a disk marked for it (first bytes "JVDATA01"): files, databases, what was fsynced
# before a kill -9, compaction of the log; a disk without the mark is left alone.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
(cd tests/appcompat && $MVN -q -B package -DskipTests > /tmp/pe-mvn.log 2>&1) || { bad "build"; tail -5 /tmp/pe-mvn.log; exit 1; }
IMG=$KROOT/out/root-ac.ext4 SIZE=1200M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/appcompat/target/appcompat.jar tools/mkroot.sh >/dev/null 2>&1 || { bad image; exit 1; }
VOLIMG=1; DATA=$KROOT/out/jv-persist.img; LOG=/tmp/pe.log; PIDF=/tmp/pe.pid
mkdisk() { rm -f $DATA; truncate -s $1 $DATA; [ "${2:-}" = blank ] || printf JVDATA01 | dd of=$DATA conv=notrunc status=none; }
boot() { # boot <mode> [stdin]
  rm -f $PIDF; : > $LOG # emptied here: wait_for may look before the background job has opened it, and must not see the last boot
  env JAVADEV=1 DISK=$KROOT/out/root-ac.ext4 VOL=$DATA DATA=${STORE:-} SMP=2 MEM=2G PIDFILE=$PIDF NETDEV=user,id=n0 NET=user $PIN \
    tools/run.sh --module-path /jvmos/mods --add-modules $JV_MODS $JV_JVMFLAGS --enable-native-access=jvmos.kernel,ALL-UNNAMED --illegal-native-access=deny \
    -cp /app/appcompat.jar -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider -Djvmos.apps=/none -Djvmos.ip=10.0.2.15 \
    -Djvmos.main=Persist -Djvmos.args=$1 -Xshare:auto -m jvmos.kernel/jvmos.kernel.Kernel > $LOG 2>&1 < ${2:-/dev/null} &
  QPID=$!
}
wait_for() { for i in $(seq 900); do grep -aq "$1\|panic\|fatal signal" $LOG && return 0; kill -0 $QPID 2>/dev/null || return 1; sleep 0.1; done; return 1; }
stop() { [ -f $PIDF ] && kill ${1:-} $(cat $PIDF) 2>/dev/null; wait $QPID 2>/dev/null; }
show() { tr -d '\r' < $LOG | grep -a "^  ok\|^  FAIL\|/data\|panic\|fatal\|Exception" | cut -c1-300; }

echo "== write, then kill -9 while appending"
mkdisk 256M; boot write
wait_for "^acked 300" || { bad "did not get to appending"; show; tail -5 $LOG; }
kill -9 $(cat $PIDF); wait $QPID 2>/dev/null
show
# whole lines only: the shell's message about the killed QEMU lands in the middle of the last one
ACKED=$(tr -d '\r' < $LOG | grep -aE "^acked [0-9]+$" | tail -1 | awk '{print $2}')
echo "== second boot"
boot verify; wait_for "^FAILURES"; show
grep -aq "^FAILURES: 0" $LOG && ok "everything is back" || bad "contents after restart"
N=$(tr -d '\r' < $LOG | grep -a "^JOURNAL" | awk '{print $2}')
[ -n "$N" ] && [ -n "$ACKED" ] && [ "$N" -gt "$ACKED" ] && ok "every fsynced line survived kill -9 (acked up to $ACKED, $N lines on disk)" || bad "lost acknowledged writes (acked $ACKED, found $N)"
stop
echo "== third boot: once more"
boot verify; wait_for "^FAILURES"; grep -aq "^FAILURES: 0" $LOG && ok "still there" || { bad "third boot"; show; }; stop

echo "== compaction on a 24 MiB disk"
mkdisk 24M; boot churn; wait_for "^FAILURES"; show
grep -aq "^FAILURES: 0" $LOG && ok "churn" || bad "churn"
stop -9
boot churned; wait_for "^FAILURES"; show
grep -aq "^FAILURES: 0" $LOG && ok "state after compactions" || bad "state after compactions"
stop

echo "== a disk without the mark is not touched by /data"
mkdisk 64M blank; printf 'somebody else' | dd of=$DATA conv=notrunc status=none; SUM=$(sha256sum < $DATA)
boot churn; wait_for "^FAILURES"; stop -9
grep -aq "/data is persistent" $LOG && bad "took an unmarked disk" || ok "unmarked disk not used for /data"
[ "$(sha256sum < $DATA)" = "$SUM" ] && ok "unmarked disk unchanged" || bad "unmarked disk was written"
echo "== Ctrl-C on the console: the application stops by itself, its shutdown hook runs"
mkdisk 64M; FIFO=/tmp/pe.fifo; rm -f $FIFO; mkfifo $FIFO; exec 7<>$FIFO; GRACEFUL=1 boot hook $FIFO
wait_for "^READY"; printf "\003" >&7
for i in $(seq 200); do kill -0 $QPID 2>/dev/null || break; sleep 0.1; done
kill -0 $QPID 2>/dev/null && { bad "still running after Ctrl-C"; stop -9; } || ok "the machine stopped"
grep -aq "^HOOK RAN" $LOG && ok "shutdown hook ran" || { bad "no shutdown hook"; show; tail -5 $LOG; }
exec 7>&-; rm -f $FIFO
boot hooked; wait_for "^FAILURES"; grep -aq "^FAILURES: 0" $LOG && ok "written by the hook and kept" || { bad "hook output lost"; show; }; stop

echo "== both disks: the Java store and /data"
STORE=$KROOT/out/jv-store.img; rm -f $STORE; truncate -s 64M $STORE; mkdisk 64M
boot churn; wait_for "^FAILURES"
grep -aq "^FAILURES: 0" $LOG && grep -aq "/data is persistent" $LOG && ok "written with both disks" || { bad "first boot with two disks"; tail -c 3000 $LOG | cut -c1-300; }
stop -9; boot churned; wait_for "^FAILURES"
grep -aq "^FAILURES: 0" $LOG && grep -aq "/data is persistent" $LOG && grep -a "store:" $LOG | grep -vaq "no data disk" && ok "store and /data side by side" || { bad "two disks"; show; grep -a "store:" $LOG; }
stop; rm -f $STORE
rm -f $DATA
echo "FAILURES: $fails"
