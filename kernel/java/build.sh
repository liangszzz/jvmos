#!/usr/bin/env bash
# Build the Java kernel module and the app modules, staged into out/java-root (merged into
# the rootfs by tools/mkroot.sh).
set -euo pipefail
KROOT=${KROOT:-$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)}
OUT=$KROOT/out/java-root/jvmos
rm -rf "$OUT"; mkdir -p "$OUT/mods" "$OUT/apps"
# modular JARs (the JDK 25 AOT cache only takes classes from JARs, not exploded directories)
TMP=$(mktemp -d)
javac --release 25 -d "$TMP/jvmos.kernel" $(find "$KROOT/java/src" -name '*.java')
jar --create --file "$OUT/mods/jvmos.kernel.jar" -C "$TMP/jvmos.kernel" .
# the Spring sample compiles against the API from here
mkdir -p "$KROOT/tests/sbmin/lib"; cp "$OUT/mods/jvmos.kernel.jar" "$KROOT/tests/sbmin/lib/jvmos-api.jar"
printf 'Premain-Class: jvmos.kernel.NetAgent\n' > "$TMP/net.mf"
jar --create --file "$OUT/jvmos-net.jar" --manifest "$TMP/net.mf"
for a in "$KROOT"/java/apps/*/; do
  n=$(basename "$a")
  mkdir -p "$OUT/apps/$n"
  javac --release 25 -p "$OUT/mods" -d "$TMP/$n" $(find "$a" -name '*.java')
  jar --create --file "$OUT/apps/$n/$n.jar" -C "$TMP/$n" .
done
rm -rf "$TMP"
cat > "$OUT/run-args" <<'ARGS'
--module-path /jvmos/mods --enable-native-access=jvmos.kernel --illegal-native-access=deny -m jvmos.kernel/jvmos.kernel.Kernel
ARGS
find "$OUT" -name '*.jar' | xargs -n1 jar --list --file | grep -c class
