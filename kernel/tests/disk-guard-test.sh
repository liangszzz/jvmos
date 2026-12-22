#!/usr/bin/env bash
# The store must never write to a disk that holds something else (on real hardware the first disk it finds may be the
# user's). Disks with an ext4 file system, a partition table, or data only at the end must come out byte for byte unchanged.
. "$(dirname "$(readlink -f "$0")")/abuse-lib.sh"
export SMP=2
IMGF=$KROOT/out/jk-guard.img
make_disk() { # make_disk <kind>
  rm -f $IMGF; truncate -s 128M $IMGF
  case $1 in
    ext4) mkfs.ext4 -q -F $IMGF ;;
    gpt) python3 -c "import os; f=open('$IMGF','r+b'); f.seek(512); f.write(b'EFI PART'+os.urandom(84))" ;;
    tail) python3 -c "import os; f=open('$IMGF','r+b'); f.seek(128*1024*1024-512); f.write(os.urandom(512))" ;;
  esac
}
for bus in virtio nvme; do
  for kind in ext4 gpt tail; do
    make_disk $kind; before=$(sha256sum < $IMGF)
    DATA=$IMGF DATABUS=$bus boot || bad "no boot"
    grep -q "refusing to write" $LOG && ok "$bus, disk with $kind data: store refused" || bad "$bus $kind: $(grep 'store' $LOG | cut -c1-200)"
    curl -s -X PUT -H "Content-Type: application/octet-stream" --data-binary x http://127.0.0.1:18093/kv/a >/dev/null
    stop
    [ "$(sha256sum < $IMGF)" = "$before" ] && ok "$bus, disk with $kind data: not a byte changed" || bad "$bus $kind: THE DISK WAS MODIFIED"
  done
done
make_disk blank
DATA=$IMGF boot || bad "no boot"
curl -s -X PUT -H "Content-Type: application/octet-stream" --data-binary yes http://127.0.0.1:18093/kv/a >/dev/null
[ "$(body /kv/a)" = yes ] && ok "an empty disk is still formatted and used" || bad "empty disk: $(grep 'store' $LOG | cut -c1-200)"
stop
make_disk ext4
DATA=$IMGF boot -Djkern.store.format=true || bad "no boot"
grep -q "refusing" $LOG && bad "format=true was ignored" || ok "-Djkern.store.format=true takes over a used disk on request"
stop
rm -f $IMGF
echo "FAILURES: $fails"
