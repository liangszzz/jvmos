#!/usr/bin/env bash
# Native file layer test: boots a VM without LKL (jk.nolkl=1) from a freshly built image, runs
# apps/FsTest (reads the whole root tree and hashes it, exercises /tmp, /dev, errors, mmap, threads)
# and compares the tree digest with one computed on the host over the same staged tree.
set -euo pipefail
FBC=${FBC:-/data/formbc}; cd $FBC; . /data/jvmos/env.sh; export FBC
IMG=$FBC/out/root-fs.ext4 SIZE=700M JRE=$FBC/out/jre-sb APP_JARS=$FBC/sbmin/target/sbmin.jar rootfs/mkroot.sh >/dev/null 2>&1
HOST=$(python3 formc/test/fs-digest.py out/rootfs)
OUT=$(EXTRA="jk.nolkl=1 jk.stats=2" DISK=$FBC/out/root-fs.ext4 SMP=${SMP:-2} MEM=1G timeout 280 ./run.sh -cp /app FsTest 2>&1)
echo "$OUT" | grep -E "^  (ok|FAIL)|FAILURES|walk and hash|ext4:"
GUEST=$(echo "$OUT" | tr -d "\r" | grep "^TREE")
echo "host : $HOST"; echo "guest: $GUEST"
if [ "$HOST" = "$GUEST" ]; then echo "  ok   root tree identical on the host and in the guest"; else echo "  FAIL root tree differs"; exit 1; fi
echo "$OUT" | grep -q "FAILURES: 0"
