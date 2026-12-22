#!/usr/bin/env bash
# Native file layer test: boots a VM from a freshly built image, runs
# tests/apps/FsTest (reads the whole root tree and hashes it, exercises /tmp, /dev, errors, mmap, threads)
# and compares the tree digest with one computed on the host over the same staged tree.
set -euo pipefail
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
[ -f tests/sbmin/target/sbmin.jar ] || (cd tests/sbmin && $MVN -q -B package -DskipTests) || exit 1
IMG=$KROOT/out/root-fs.ext4 SIZE=700M JRE=$KROOT/out/jre-sb APP_JARS=$KROOT/tests/sbmin/target/sbmin.jar tools/mkroot.sh >/dev/null 2>&1
HOST=$(python3 tests/fs-digest.py out/rootfs)
OUT=$(EXTRA="jv.nolkl=1 jv.stats=2" DISK=$KROOT/out/root-fs.ext4 SMP=${SMP:-2} MEM=1G timeout 280 tools/run.sh -cp /app FsTest 2>&1)
echo "$OUT" | grep -E "^  (ok|FAIL)|FAILURES|walk and hash|ext4:"
GUEST=$(echo "$OUT" | tr -d "\r" | grep "^TREE")
echo "host : $HOST"; echo "guest: $GUEST"
if [ "$HOST" = "$GUEST" ]; then echo "  ok   root tree identical on the host and in the guest"; else echo "  FAIL root tree differs"; exit 1; fi
echo "$OUT" | grep -q "FAILURES: 0"
