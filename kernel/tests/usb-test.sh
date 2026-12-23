#!/usr/bin/env bash
# Boot the USB stick image the way a PC without any virtualisation aids would see it: OVMF, a USB stick on xHCI and a
# graphics card, no other disk, no network, no exit device; a CPU without kvmclock, x2APIC and TSC-deadline (the Ryzen
# 2700X class). The screen is captured from the emulated graphics card.
. "$(dirname "$(readlink -f "${BASH_SOURCE[0]}")")/env.sh"
fails=0; ok() { echo "  ok   $*"; }; bad() { echo "  FAIL $*"; fails=$((fails+1)); }
L=/tmp/usb.log; M=/tmp/usb.mon; P=/tmp/usb.pid; SHOT=$KROOT/out/usb-screen.ppm
rm -f $L $M $P $SHOT
tools/mkusb.sh > /dev/null || { bad "mkusb"; exit 1; }
dd if=out/jvmos-usb.img of=/tmp/usb.part bs=1M skip=1 conv=sparse status=none
fsck.vfat -n /tmp/usb.part > /tmp/usb.fsck 2>&1 && ok "the file system on the stick passes fsck" || bad "fsck: $(tail -3 /tmp/usb.fsck)"
rm -f /tmp/usb.part
before=$(sha256sum < out/jvmos-usb.img)
cp /usr/share/OVMF/OVMF_VARS_4M.fd /tmp/usb.vars
for cpu in "host,kvm=off,-x2apic,-tsc-deadline" host; do
  rm -f $L $M $P
  taskset -c 2-9 qemu-system-x86_64 -machine q35 -enable-kvm -cpu $cpu -smp 8 -m 4G -nodefaults -no-user-config -display none \
    -serial file:$L -monitor unix:$M,server,nowait -pidfile $P -device VGA \
    -drive if=pflash,format=raw,readonly=on,file=/usr/share/OVMF/OVMF_CODE_4M.fd -drive if=pflash,format=raw,file=/tmp/usb.vars \
    -device qemu-xhci -drive if=none,id=stick,format=raw,file=out/jvmos-usb.img,snapshot=on -device usb-storage,drive=stick &
  for i in $(seq 1200); do grep -aq "halted\|panic" $L 2>/dev/null && break; sleep 0.1; done
  sleep 0.5
  echo "screendump $SHOT" | python3 -c "import socket,sys,time; s=socket.socket(socket.AF_UNIX); s.connect('$M'); s.sendall(sys.stdin.buffer.read()); time.sleep(1)"
  kill $(cat $P) 2>/dev/null; wait
  t=$(tr -d '\r' < $L)
  echo "--- -cpu $cpu"; grep -a "jvmos:\|^PASS\|^cpus\|^round" <<<"$t" | cut -c1-150
  grep -aq "^PASS" <<<"$t" && grep -aq "jvmos: exit 0" <<<"$t" && ok "boots from the stick and passes Stress" || bad "no PASS: $(tail -5 <<<"$t")"
  grep -aq "jvmos: screen " <<<"$t" && [ $(tail -c +16 $SHOT | tr -d '\0' | wc -c) -gt 1000 ] && ok "text on the screen" || bad "nothing on the screen"
  if [[ $cpu == *x2apic* ]]; then
    grep -aq "no kvmclock: TSC calibrated" <<<"$t" && grep -aq "xAPIC" <<<"$t" && ok "own TSC calibration and xAPIC mode" || bad "expected the PC clock and xAPIC"
    khz=$(grep -ao "tsc [0-9]* kHz" <<<"$t" | awk '{print $2}'); host=$(sudo -n dmesg 2>/dev/null | grep -o "tsc: Refined TSC clocksource calibration: [0-9.]* MHz\|tsc: Detected [0-9.]* MHz" | tail -1 | grep -o "[0-9.]* MHz" | cut -d' ' -f1)
    if [ -z "$host" ]; then echo "  skip TSC $khz kHz: the host's kernel log is not readable here"; else python3 -c "import sys; sys.exit(abs($khz/1000/$host-1) > 0.002)" && ok "TSC $khz kHz agrees with the host ($host MHz)" || bad "TSC $khz kHz, host $host MHz"; fi
    wall=$(grep -ao "wall [0-9]* s" <<<"$t" | awk '{print $2}'); d=$(( $(date +%s) - wall )); [ ${d#-} -lt 300 ] && ok "clock is right (CMOS)" || bad "wall clock off by $d s"
  fi
done
[ "$(sha256sum < out/jvmos-usb.img)" = "$before" ] && ok "image unchanged" || bad "image was written"
echo "FAILURES: $fails"
