#!/usr/bin/env bash
# NetStack against the host's real TCP stack, inside a throw-away network namespace (needs root for
# `unshare -n`, tap and tc; nothing outside the namespace is touched and it disappears with the script).
#   test/run-tcp-tests.sh clean          clean link
#   test/run-tcp-tests.sh lossy          netem loss/delay/reorder/duplicate both ways
#   test/run-tcp-tests.sh full           the network card often has no room for a frame
set -euo pipefail
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
MODE=${1:-clean}; JAVA=${JAVA:-/data/jdk/current/bin/java}
T=$(mktemp -d); trap 'rm -rf $T' EXIT
javac --release 25 -d $T/cls $(find $KROOT/java/src -name '*.java' -not -name module-info.java) $KROOT/tests/TapTest.java

sudo -n env T=$T JAVA=$JAVA KROOT=$KROOT MODE=$MODE unshare -n bash -c '
  set -euo pipefail
  ip link set lo up
  ip tuntap add dev tap0 mode tap
  ip addr add 10.77.0.1/24 dev tap0; ip link set tap0 up
  PROPS="-Dtap=tap0 -Dduration=300"
  if [ "$MODE" = lossy ]; then
    tc qdisc add dev tap0 root netem delay 5ms 2ms loss 2% reorder 10% duplicate 0.5% corrupt 0.1%
    PROPS="$PROPS -Dloss=0.02 -Dreorder=0.03 -Ddup=0.005"
  fi
  [ "$MODE" != full ] || PROPS="$PROPS -Dfull=0.3"
  $JAVA --enable-native-access=ALL-UNNAMED $PROPS -cp $T/cls jvmos.kernel.TapTest > $T/server.log 2>&1 &
  S=$!
  for i in $(seq 100); do grep -q ready $T/server.log && break; sleep 0.1; done
  sleep 0.3
  rc=0; python3 $KROOT/tests/tcp_tests.py $MODE || rc=$?
  python3 $KROOT/tests/tcp_client_tests.py $MODE || rc=$((rc+$?))
  kill $S 2>/dev/null || true; wait $S 2>/dev/null || true
  tail -3 $T/server.log
  exit $rc
'
