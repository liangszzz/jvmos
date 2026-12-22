#!/usr/bin/env bash
# Build the ext4 root disk for jkern (form B): jlink'd JRE + glibc + apps.
set -euo pipefail
FBC=${FBC:-/data/formbc}
JAVA_HOME=${JAVA_HOME:-/data/jdk/current}
OUT=$FBC/out
ROOT=$OUT/rootfs
IMG=${IMG:-$OUT/root.ext4}
SIZE=${SIZE:-768M}
JRE=${JRE:-$OUT/jre}   # jlink output dir (a separate one for a bigger module set)
APP_JARS=${APP_JARS:-}  # extra jars copied to /app
MODULES=${MODULES:-java.base,jdk.httpserver,java.logging,jdk.management}
export PATH=$JAVA_HOME/bin:$PATH

rm -rf "$ROOT"; mkdir -p "$ROOT"/{tmp,etc,dev,app,lib64,proc,data}
chmod 1777 "$ROOT/tmp"
if [ ! -d "$JRE" ] || [ "${REJLINK:-0}" = 1 ]; then
  rm -rf "$JRE"
  jlink --add-modules "$MODULES" --strip-debug --no-header-files --no-man-pages \
        --generate-cds-archive --output "$JRE"
fi
cp -a "$JRE" "$ROOT/jre"

copy_deps() {
  ldd "$1" 2>/dev/null | grep -oE '/[^ ]+\.so[^ ]*' | while read -r lib; do
    [ -e "$ROOT$lib" ] || { mkdir -p "$ROOT$(dirname "$lib")"; cp -L "$lib" "$ROOT$lib"; }
  done
}
for f in "$ROOT"/jre/bin/java $(find "$ROOT/jre/lib" -name '*.so'); do copy_deps "$f"; done
cp -L /lib64/ld-linux-x86-64.so.2 "$ROOT/lib64/"
# what JNI libraries that applications bring along (RocksDB, compression, crypto) commonly link against
for l in libstdc++.so.6 libgcc_s.so.1 libz.so.1; do f=/lib/x86_64-linux-gnu/$l; [ -e "$ROOT$f" ] || { mkdir -p "$ROOT${f%/*}"; cp -L $f "$ROOT$f"; }; done

cat > "$ROOT/etc/hosts" <<H
127.0.0.1 localhost jkern
H
echo "hosts: files" > "$ROOT/etc/nsswitch.conf"
echo "root:x:0:0:root:/data:/bin/false" > "$ROOT/etc/passwd"
echo "root:x:0:" > "$ROOT/etc/group"
echo jkern > "$ROOT/etc/hostname"

# applications
if [ -d "$FBC/apps" ]; then
  rm -rf "$OUT/app-classes"; mkdir -p "$OUT/app-classes"
  javac --release 25 -d "$OUT/app-classes" $(find "$FBC/apps" -name '*.java' -not -path '*/formc/*')
  cp -a "$OUT/app-classes/." "$ROOT/app/"
fi
[ -n "$APP_JARS" ] && cp $APP_JARS "$ROOT/app/"
[ -d "$OUT/formc-root" ] && cp -a "$OUT/formc-root/." "$ROOT/"

rm -f "$IMG"
mke2fs -q -t ext4 -L jkroot -d "$ROOT" "$IMG" "$SIZE"
du -sh "$ROOT"; ls -lh "$IMG"
