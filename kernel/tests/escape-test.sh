#!/usr/bin/env bash
# Escape audit of an ordinary class-path application on form C. Usage: escape-test.sh [extra JVM args like --add-modules ...]
# Expected result: nothing OPEN except the informational probes listed in EXPECT_OPEN.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
T=$(mktemp -d); trap 'rm -rf $T' EXIT
javac --release 25 -d $T $KROOT/tests/Escape.java && mkdir $T/o && mv $T/*.class $T/o/ && jar --create --file $T/escape.jar -C $T/o .
IMG=$KROOT/out/root-esc.ext4 SIZE=700M JRE=$KROOT/out/jre-sb APP_JARS=$T/escape.jar tools/mkroot.sh >/dev/null 2>&1
# the hardened module graph: everything Spring Boot needs, but not jdk.unsupported (sun.misc.Unsafe, sun.reflect.ReflectionFactory)
MODS=${MODS:-$JK_MODS}
OUT=$(env JAVADEV=1 DISK=$KROOT/out/root-esc.ext4 SMP=2 MEM=1G NETDEV=user,id=n0 NET=user timeout 120 tools/run.sh --module-path /formc/mods --add-modules $MODS $JK_JVMFLAGS --enable-native-access=jkern.kernel --illegal-native-access=deny -cp /app/escape.jar -Djava.nio.channels.spi.SelectorProvider=jkern.kernel.NioProvider -Djkern.apps=/none -Djkern.ip=10.0.2.15 -Djkern.main=Escape -Djkern.main.grant=8080 $JVMARGS -m jkern.kernel/jkern.kernel.Kernel 2>&1 | tr -d '\r')
echo "$OUT" | sed -n '/== escape audit/,/ESCAPE_DONE/p'
echo "$OUT" | grep -q ESCAPE_DONE || { echo "audit did not finish"; echo "$OUT" | tail -15; exit 2; }
n=$(echo "$OUT" | grep -c "^  OPEN"); echo "FAILURES: $n"
[ "$n" = 0 ]
