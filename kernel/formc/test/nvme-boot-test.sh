#!/usr/bin/env bash
# Booting with the root file system on NVMe (kernel/pci.c, kernel/nvme.c), alone and next to the Java NVMe driver on a
# second controller; the whole-image digest (fs-test.sh), the Spring suite and the store test all on top of it.
. /data/formbc/formc/test/abuse-lib.sh
export SMP=2
IMGF=/data/formbc/out/jk-boot-data.img
sub() { # sub <label> <command...>: run another test script, pass if it reports no failures
  label=$1; shift
  r=$("$@" 2>&1); echo "$r" | grep -E "FAIL|FAILURES|speed|puts:" | sed 's/^/  | /' | cut -c1-200
  echo "$r" | grep -q "FAILURES: 0" && ok "$label" || bad "$label"
}
for lba in 512 4096; do
  for data in virtio nvme; do
    echo "== root on NVMe ($lba-byte blocks), data disk on $data"
    rm -f $IMGF; truncate -s 128M $IMGF
    ROOTBUS=nvme DATA=$IMGF DATABUS=$data NVME_LBA=$lba boot || bad "no boot"
    grep -q "jkern: nvme 00:0.*$lba-byte blocks, MSI-X" $LOG && ok "the kernel's root disk is NVMe: $(grep -o 'jkern: nvme .*' $LOG | cut -c1-70)" || bad "root is not on NVMe: $(grep -E 'nvme|panic' $LOG | cut -c1-150)"
    curl -s -X PUT -H "Content-Type: application/octet-stream" --data-binary "on $data" http://127.0.0.1:18093/kv/where >/dev/null
    [ "$(body /kv/where)" = "on $data" ] && ok "Spring serves and the store works: $(grep -o 'store: .*' $LOG | cut -c1-110)" || bad "store failed: $(grep 'store:' $LOG | cut -c1-200)"
    if [ $data = nvme ]; then # two controllers: Java must leave the root one alone
      r=$(grep -o 'jkern: nvme [0-9a-f:.]*' $LOG | awk '{print $3}'); j=$(grep -o 'store: .*nvme [0-9a-f:.]*' $LOG | awk '{print $NF}')
      [ -n "$j" ] && [ "${r%:}" != "$j" ] && ok "Java uses the other controller (kernel $r Java $j)" || bad "controllers: kernel $r Java $j"
    fi
    stop
  done
done
rm -f $IMGF
echo "== every file of the root image, read through the kernel's NVMe driver"
for lba in 512 4096; do sub "fs-test on an NVMe root with $lba-byte blocks" env ROOTBUS=nvme NVME_LBA=$lba /data/formbc/formc/test/fs-test.sh; done
sub "Spring suite on an NVMe root (SMP 4)" env ROOTBUS=nvme /data/formbc/formc/test/spring-run.sh c 4
sub "store test with both disks on NVMe" env ROOTBUS=nvme DATABUS=nvme /data/formbc/formc/test/store-test.sh
echo "FAILURES: $fails"
