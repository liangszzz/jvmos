#!/usr/bin/env bash
# E8 image: Spring Boot service (sbapp/) on the same kernel + /init, own jlink JRE and EROFS system disk.
# Output: out/system-sb.erofs  (boot with SYSIMG=$JVMOS/out/system-sb.erofs run.sh)
set -euo pipefail
JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/.." && pwd); OUT=$JVMOS/out; ROOT=$OUT/rootfs-sb
. "$JVMOS/env.sh"
(cd "$JVMOS/sbapp" && /data/tools/maven/bin/mvn -q -B package -DskipTests)
rm -rf "$OUT/jre-sb"
jlink --add-modules java.base,java.desktop,java.instrument,java.logging,java.management,java.management.rmi,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.sql,java.xml,jdk.unsupported,jdk.httpserver,jdk.jfr,jdk.management,jdk.management.jfr,jdk.zipfs,jdk.naming.dns \
      --strip-debug --no-header-files --no-man-pages --compress=zip-6 --generate-cds-archive --output "$OUT/jre-sb"
copy_deps() {
  ldd "$1" 2>/dev/null | grep -oE '/[^ ]+\.so[^ ]*' | while read -r lib; do
    [ -e "$ROOT$lib" ] || { mkdir -p "$ROOT$(dirname "$lib")"; cp -L "$lib" "$ROOT$lib"; }
  done
}
rm -rf "$ROOT"; mkdir -p "$ROOT"/{proc,sys,dev,tmp,etc,app,opt,lib64}
cp -a "$OUT/jre-sb" "$ROOT/opt/jre"; rm -rf "$ROOT/opt/jre/legal" "$ROOT/opt/jre/release"
cp "$JVMOS/sbapp/target/sbapp.jar" "$OUT/jvmos-agent.jar" "$ROOT/app/"
cp "$JVMOS/sbapp/jvm.args" "$ROOT/app/jvm.args"
find "$ROOT/opt/jre" -type f \( -name java -o -name '*.so' -o -name jcmd \) | while read -r f; do copy_deps "$f"; done
printf '127.0.0.1 localhost jvmos\n' > "$ROOT/etc/hosts"; printf 'hosts: files\n' > "$ROOT/etc/nsswitch.conf"
printf 'root:x:0:0:root:/tmp:/init\n' > "$ROOT/etc/passwd"; echo jvmos > "$ROOT/etc/hostname"
rm -f "$OUT/system-sb.erofs"; mkfs.erofs -zlz4hc -T0 --all-root "$OUT/system-sb.erofs" "$ROOT" >/dev/null
du -sh "$OUT/jre-sb" "$ROOT"; ls -lh "$JVMOS/sbapp/target/sbapp.jar" "$OUT/system-sb.erofs"
