#!/usr/bin/env bash
# jvmos build.  Usage: ./build.sh [kernel|init|app|jre|pack|all]
set -euo pipefail

JVMOS=$(cd "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")" && pwd)
JAVA_HOME=${JAVA_HOME:-/data/jdk/current}
KSRC=${KSRC:-/data/src/linux-6.18.66}
OUT=$JVMOS/out
KOUT=$OUT/kernel
ROOT=$OUT/rootfs
export PATH=$JAVA_HOME/bin:$PATH

log() { printf '\n== %s\n' "$*"; }

# KPROFILE=tiny (default): tinyconfig + kernel/jvmos-tiny.config -> out/vmlinux (PVH, microvm)
# KPROFILE=full          : defconfig + kvm_guest + kernel/jvmos.config -> out/bzImage (step-1)
KPROFILE=${KPROFILE:-tiny}

build_kernel() {
  local kout=$KOUT-$KPROFILE frag
  log "kernel $KPROFILE ($KSRC)"
  mkdir -p "$kout"
  if [ "$KPROFILE" = tiny ]; then
    frag=$JVMOS/kernel/jvmos-tiny.config
    make -C "$KSRC" O="$kout" -s tinyconfig
    "$KSRC/scripts/kconfig/merge_config.sh" -m -O "$kout" "$kout/.config" "$frag" >/dev/null
  else
    frag=$JVMOS/kernel/jvmos.config
    make -C "$KSRC" O="$kout" -s x86_64_defconfig
    "$KSRC/scripts/kconfig/merge_config.sh" -m -O "$kout" "$kout/.config" \
        "$KSRC/kernel/configs/kvm_guest.config" "$frag" >/dev/null
  fi
  make -C "$KSRC" O="$kout" -s olddefconfig
  # report fragment options that did not survive dependency resolution
  grep -E '^CONFIG_[A-Z0-9_]+=' "$frag" | while read -r l; do
    grep -qx "$l" "$kout/.config" || echo "  warn: $l not in final config"
  done || true
  grep -E '^# CONFIG_[A-Z0-9_]+ is not set' "$frag" | while read -r l; do
    o=${l#\# }; o=${o%% *}; if grep -q "^$o=" "$kout/.config"; then echo "  warn: $o still enabled"; fi
  done
  make -C "$KSRC" O="$kout" -s -j"$(nproc)" vmlinux bzImage
  cp "$kout/vmlinux" "$OUT/vmlinux-$KPROFILE"; strip --strip-debug "$OUT/vmlinux-$KPROFILE"
  cp "$kout/arch/x86/boot/bzImage" "$OUT/bzImage-$KPROFILE"
  ls -lh "$OUT/vmlinux-$KPROFILE" "$OUT/bzImage-$KPROFILE"
}

build_init() {
  log "init"
  gcc -static -O2 -Wall -Wextra -o "$OUT/init" "$JVMOS/init/init.c"
  strip "$OUT/init"; ls -lh "$OUT/init"
}

build_app() {
  log "app"
  rm -rf "$OUT/app-classes"; mkdir -p "$OUT/app-classes"
  # the app compiles against the agent's JvmosHints; at runtime it comes from -javaagent (optional)
  rm -rf "$OUT/agent-classes"; mkdir -p "$OUT/agent-classes"
  javac --release 25 -d "$OUT/agent-classes" "$JVMOS"/agent/*.java
  javac --release 25 -cp "$OUT/agent-classes" -d "$OUT/app-classes" "$JVMOS"/app/*.java
  jar --create --file "$OUT/app.jar" -C "$OUT/app-classes" .
  # guest agent: host -> JVM control channel (agent/)
  printf 'Premain-Class: JvmosAgent\n' > "$OUT/agent.mf"
  jar --create --file "$OUT/jvmos-agent.jar" --manifest "$OUT/agent.mf" -C "$OUT/agent-classes" .
  ls -lh "$OUT/app.jar" "$OUT/jvmos-agent.jar"
}

build_jre() {
  log "jre (jlink)"
  rm -rf "$OUT/jre"
  jlink --add-modules java.base,java.logging,java.management,jdk.httpserver,jdk.jfr,jdk.management,jdk.management.jfr,java.management.rmi,java.instrument \
        --strip-debug --no-header-files --no-man-pages --compress=zip-6 --generate-cds-archive \
        --output "$OUT/jre"
  du -sh "$OUT/jre"
}

# copy the shared libraries an ELF needs (glibc etc.) into the rootfs
copy_deps() {
  ldd "$1" 2>/dev/null | grep -oE '/[^ ]+\.so[^ ]*' | while read -r lib; do
    [ -e "$ROOT$lib" ] || { mkdir -p "$ROOT$(dirname "$lib")"; cp -L "$lib" "$ROOT$lib"; }
  done
}

pack() {
  log "system image (erofs) + initramfs"
  rm -rf "$ROOT"
  mkdir -p "$ROOT"/{proc,sys,dev,tmp,etc,app,opt,lib64}
  cp -a "$OUT/jre" "$ROOT/opt/jre"
  rm -rf "$ROOT/opt/jre/legal" "$ROOT/opt/jre/release"
  cp "$OUT/app.jar" "$OUT/jvmos-agent.jar" "$JVMOS/app/jvm.args" "$ROOT/app/"
  find "$ROOT/opt/jre" -type f \( -name java -o -name '*.so' -o -name jcmd \) | while read -r f; do copy_deps "$f"; done
  printf '127.0.0.1 localhost jvmos\n' > "$ROOT/etc/hosts"
  printf 'hosts: files\n' > "$ROOT/etc/nsswitch.conf"
  printf 'root:x:0:0:root:/tmp:/init\n' > "$ROOT/etc/passwd"
  echo jvmos > "$ROOT/etc/hostname"
  rm -f "$OUT/system.erofs"
  mkfs.erofs -zlz4hc -T0 --all-root "$OUT/system.erofs" "$ROOT" >/dev/null
  # initramfs: only /init and mount points; the JVM lives on the erofs disk
  local ird=$OUT/initrd
  rm -rf "$ird"; mkdir -p "$ird"/{dev,proc,sys,tmp}
  cp "$OUT/init" "$ird/init"
  (cd "$ird" && find . -print0 | cpio --null -o -H newc --quiet) | lz4 -l -9 -q > "$OUT/initrd.lz4"
  # step-1 style all-in-initramfs image, kept for comparison (needs KPROFILE=full kernel: gzip)
  cp "$OUT/init" "$ROOT/init"
  (cd "$ROOT" && find . -print0 | cpio --null -o -H newc --quiet) | gzip -1 > "$OUT/jvmos.cpio.gz"
  rm "$ROOT/init"
  du -sh "$ROOT"; ls -lh "$OUT/system.erofs" "$OUT/initrd.lz4" "$OUT/jvmos.cpio.gz"
}

case "${1:-all}" in
  kernel) build_kernel ;;
  init)   build_init ;;
  app)    build_app ;;
  jre)    build_jre ;;
  pack)   pack ;;
  all)    build_kernel; build_init; build_app; build_jre; pack ;;
  *) echo "usage: $0 [kernel|init|app|jre|pack|all]"; exit 2 ;;
esac
