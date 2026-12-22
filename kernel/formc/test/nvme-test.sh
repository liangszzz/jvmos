#!/usr/bin/env bash
# The Java PCI/NVMe path: enumeration, BAR assignment, controller initialisation, MSI-X completions, PRP transfers
# (QEMU microvm with ACPI + PCIe, an NVMe controller as the data disk), then the whole store test (reboot persistence, kill -9)
# on top of it, with 512-byte and 4096-byte logical blocks.
. /data/formbc/formc/test/abuse-lib.sh
export SMP=2
IMGF=/data/formbc/out/jk-nvme-test.img
for lba in 512 4096; do
  echo "== NVMe, $lba-byte logical blocks: self test (random writes/reads against an in-memory copy)"
  rm -f $IMGF; truncate -s 256M $IMGF
  DATA=$IMGF DATABUS=nvme NVME_LBA=$lba boot -Djkern.nvme.selftest=true || bad "no boot"
  grep -E "nvme selftest" $LOG | sed 's/.*selftest/  selftest/' | cut -c1-200
  grep -q "nvme selftest.*: ok" $LOG && ok "self test passed with $lba-byte blocks" || bad "self test failed with $lba-byte blocks"
  grep -q "$lba-byte blocks.*MSI-X" $LOG && ok "controller identified, completions by MSI-X" || bad "controller line missing: $(grep 'store:' $LOG | cut -c1-200)"
  ms=$(python3 - <<"PY"
import http.client, time
c = http.client.HTTPConnection("127.0.0.1", 18093, timeout=30)
for i in range(5): c.request("GET", "/hello"); c.getresponse().read()
t = time.time()
for i in range(100): c.request("GET", "/hello"); c.getresponse().read()
print("%.1f" % ((time.time() - t) / 100 * 1000))
PY
)
  # QEMU wires the virtio-mmio transports to GSI 16+i on this machine; with the wrong base no network interrupt arrives and every request costs ~20 ms
  awk "BEGIN{exit !($ms < 6)}" && ok "network interrupts arrive on the ACPI/PCIe machine (/hello $ms ms)" || bad "/hello takes $ms ms: network interrupts are not delivered"
  stop
done
for lba in 512 4096; do
  echo "== the store test on NVMe ($lba-byte blocks)"
  r=$(DATABUS=nvme NVME_LBA=$lba /data/formbc/formc/test/store-test.sh 2>&1 | grep -E "ok  |FAIL|FAILURES|durable|put")
  echo "$r" | sed 's/^/  | /' | cut -c1-200
  echo "$r" | grep -q "FAILURES: 0" && ok "store test on NVMe with $lba-byte blocks" || bad "store test on NVMe with $lba-byte blocks"
done
rm -f $IMGF
echo "FAILURES: $fails"
