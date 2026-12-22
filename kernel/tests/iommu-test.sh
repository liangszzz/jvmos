#!/usr/bin/env bash
# A machine whose firmware left the IOMMU translating: every DMA would be blocked. QEMU's firmware does not do that, so
# jk.iommu.test=1 turns the emulated IOMMU on with block-everything tables first. The kernel must switch it off again and
# boot from NVMe (a device behind the IOMMU); the control (jk.iommu=keep) must fail, or the test proves nothing.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
clean() { tr -d '\r' | sed 's/\x1b\[[0-9;=?]*[a-zA-Z]//g'; }
boot() { # boot <iommu device> <timeout> <kernel args>
  cp --sparse=always out/root-fs.ext4 out/iommu-root.img
  MODULE= SMP=4 EXTRA="$3" QEMUX="-device $1 -device pcie-root-port,id=rp,chassis=1
    -drive if=none,id=r,format=raw,file=$KROOT/out/iommu-root.img -device nvme,drive=r,serial=root,bus=rp" \
    timeout $2 taskset -c 2-5 tools/run-uefi.sh -cp /app Stress 2>&1 | clean
}
for dev in "intel-iommu,intremap=off Intel" "amd-iommu AMD"; do
  set -- $dev
  out=$(boot $1 200 "")
  grep -q "$2 IOMMU at .*: off" <<<"$out" && grep -q "^PASS" <<<"$out" && ok "$2: found through ACPI, already off, boots" \
    || bad "$2 plain: $(grep -E 'IOMMU|panic|PASS' <<<"$out" | head -3)"
  out=$(boot $1 200 "jk.iommu.test=1")
  grep -q "$2 IOMMU at .*: was on, switched off" <<<"$out" && grep -q "^PASS" <<<"$out" && ok "$2: left on and blocking, switched off, boots" \
    || bad "$2 on: $(grep -E 'IOMMU|panic|PASS|nvme' <<<"$out" | head -4)"
  out=$(boot $1 60 "jk.iommu.test=1 jk.iommu=keep")
  grep -q "left as it is" <<<"$out" && ! grep -q "^PASS" <<<"$out" && ok "$2 control: with the IOMMU left on the disk cannot be read" \
    || bad "$2 control: the blocking tables did not block: $(grep -E 'IOMMU|PASS' <<<"$out" | head -3)"
done
rm -f out/iommu-root.img
echo "FAILURES: $fails"
