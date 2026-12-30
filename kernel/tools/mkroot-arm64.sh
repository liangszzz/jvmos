#!/usr/bin/env bash
# Build the ext4 root disk for the arm64 version on any Linux machine: a jlink'd arm64 JRE, Ubuntu's arm64 glibc, the test
# applications and the Java kernel. Needs a JDK 25 of the same build as the arm64 packages (JAVA_HOME), e2fsprogs, dpkg, apt.
#   SIZE=256M CDS=1 tools/mkroot-arm64.sh     CDS=1: class data archive, made with qemu-aarch64 user emulation (about a minute)
set -euo pipefail
KROOT=${KROOT:-$(cd "$(dirname "$(readlink -f "$0")")/.." && pwd)}
OUT=$KROOT/out/arm64
SYS=${SYSROOT:-$OUT/sysroot}
ROOT=$OUT/rootfs
IMG=${IMG:-$OUT/root.ext4}
JRE=${JRE:-$OUT/jre}
MODULES=${MODULES:-java.base,java.instrument,java.logging,java.management,jdk.httpserver,jdk.management}
export PATH=${JAVA_HOME:?set JAVA_HOME to a JDK 25}/bin:$PATH
unset JAVA_TOOL_OPTIONS
mkdir -p "$OUT"

if [ ! -d "$SYS/usr/lib/aarch64-linux-gnu" ]; then # the arm64 packages, checked by apt against Ubuntu's archive key
  A=$OUT/apt; mkdir -p "$A"/{state/lists/partial,cache/archives/partial,debs}; : > "$A/status"
  for s in noble noble-updates; do
    echo "deb [arch=arm64 signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] http://ports.ubuntu.com/ubuntu-ports $s main universe"
  done > "$A/sources.list"
  cat > "$A/apt.conf" <<C
APT::Architecture "arm64"; APT::Architectures { "arm64"; }; APT::Sandbox::User "";
Dir::Etc::sourcelist "$A/sources.list"; Dir::Etc::sourceparts "-"; Dir::State "$A/state"; Dir::State::status "$A/status"; Dir::Cache "$A/cache";
C
  (export APT_CONFIG=$A/apt.conf; apt-get update -q; cd "$A/debs"; apt-get download openjdk-25-jdk-headless libc6 libstdc++6 libgcc-s1 zlib1g)
  mkdir -p "$SYS"
  for d in "$A"/debs/*.deb; do dpkg-deb -x "$d" "$SYS"; done
fi
LIB=$SYS/usr/lib/aarch64-linux-gnu
if [ ! -d "$JRE" ]; then
  jlink --module-path "$(ls -d "$SYS"/usr/lib/jvm/java-25-openjdk-arm64/jmods)" --add-modules "$MODULES" \
        --strip-java-debug-attributes --no-header-files --no-man-pages --output "$JRE"
fi
if [ "${CDS:-0}" = 1 ] && [ ! -e "$JRE/lib/server/classes.jsa" ]; then
  qemu-aarch64-static "$LIB/ld-linux-aarch64.so.1" --library-path "$LIB" "$JRE/bin/java" -Xshare:dump -XX:+UseSerialGC > "$OUT/cds.log" 2>&1 || cat "$OUT/cds.log"
fi

rm -rf "$ROOT"; mkdir -p "$ROOT"/{tmp,etc,dev,app,lib,proc,data}
chmod 1777 "$ROOT/tmp"
cp -a "$JRE" "$ROOT/jre"
for l in ld-linux-aarch64.so.1 libc.so.6 libm.so.6 libdl.so.2 libpthread.so.0 librt.so.1 libstdc++.so.6 libgcc_s.so.1 libz.so.1; do cp -L "$LIB/$l" "$ROOT/lib/"; done
echo jvmos > "$ROOT/etc/hostname"
rm -rf "$OUT/app-classes"; mkdir -p "$OUT/app-classes"
javac -nowarn --release 25 -d "$OUT/app-classes" $(find "$KROOT/tests/apps" -name '*.java')
cp -a "$OUT/app-classes/." "$ROOT/app/"
[ -z "${APP_JARS:-}" ] || cp $APP_JARS "$ROOT/app/"
[ ! -d "$KROOT/out/java-root" ] || cp -a "$KROOT/out/java-root/." "$ROOT/"
rm -f "$IMG"
mke2fs -q -t ext4 -L jvroot -d "$ROOT" "$IMG" "${SIZE:-256M}"
du -sh "$ROOT"; ls -lh "$IMG"
