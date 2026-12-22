# V0: jvmos vs a stock distro guest, same service

Question: how much does the trimmed guest itself save, compared with running the same JVM service in an
ordinary Linux VM with the same collaboration mechanisms (agent, free page reporting)?

**A — jvmos**: microvm + PVH, Linux 6.18 tinyconfig, static `/init`, EROFS system disk (`run.sh`, default).
**B — Ubuntu 24.04.5 cloud image** (`MACHINE=ubuntu`): q35 + SeaBIOS + GRUB, distro kernel 6.8.0-147,
systemd with all stock services (snapd, apport, cron, …). Same jlink JRE, `app.jar` and `jvmos-agent.jar`,
started by a systemd unit (`jvmos-app.service`). JVM options and page reporting order come in on a 4 KiB raw
"param disk" (the cloud kernel has no `qemu_fw_cfg` module). Changes to the stock image: cloud-init disabled
(no datasource; it would otherwise wait for one), a netplan DHCP file, the unit. `-snapshot`: every boot from
the same disk.
**C — Ubuntu tuned** (`MACHINE=ubuntu-tuned`): B plus the cheap, generic tuning an operator would do — ~50
non-essential units masked (snapd, apport, cron, unattended-upgrades, multipathd, rsyslog, ssh, gettys, plymouth,
timesyncd, resolved, apparmor, lvm2, all apt/motd/fstrim/… timers, `systemd-networkd-wait-online`; full list in the
commit), app unit after `network.target`, and direct kernel boot (`-kernel/-initrd`, no SeaBIOS/GRUB) of the same
distro kernel 6.8 + initramfs. Same kernel, same rootfs size.

Both: 1 GiB, 2 vCPU, virtio-balloon with free page reporting, page_reporting_order=3, KVM on the same host,
JVM `G1, -Xms16m, -Xmx700m, Min/MaxHeapFreeRatio=10/20, -javaagent`.

## 1. Boot and idle footprint (`bench/v0-boot.sh`, 5 runs each, raw: `boot-*.csv`)

| | A jvmos | B Ubuntu | C Ubuntu tuned | C − A |
|---|---|---|---|---|
| launch → HTTP 200 | **0.29–0.32 s** | 7.4–7.8 s | 3.8–4.3 s | ×13 |
| QEMU RSS at ready | 186–190 MiB | 553–566 MiB | 389–425 MiB | |
| QEMU RSS after 60 s idle | **185–190 MiB** | 514–528 MiB | 385–410 MiB | **+200 MiB / VM** |
| guest MemTotal − MemAvailable | 124–129 MiB | 309–327 MiB | 230–253 MiB | +105 MiB |
| QEMU CPU during 60 s idle | 140–160 ms | 710–1090 ms | 370–390 ms | ×2.5 |
| guest tasks (threads) | 61–63 | 160–164 | 129–131 | |
| `/exit` → QEMU gone | 0.37 s | 1.1–1.2 s | 0.52–0.57 s | |
| image on disk | **57.6 MB** (vmlinux 13.6 + initrd 0.4 + erofs 43.6) | 621 MB download, 1.97 GB installed qcow2 | same as B + 15 MB vmlinuz + 31 MB initrd | ×34 |

(The RSS difference is larger than the guest-used difference: firmware, GRUB, page cache from a larger root
filesystem and the distro kernel's own boot-time allocations touch guest pages that are not handed back.)

## 2. Memory return after a load wave (`bench/mem-return.sh`, 90 s, raw: `../mem/v0-*.csv`)

400 MiB live set at t=5 s, held 3 s. "req" = host sends `RECLAIM` to the agent at t=15 s (as E2).
Ubuntu runs start 30 s after the app is ready (`WARM=30`) so boot activity has settled.

| run | idle | peak | end | returned | excess MiB·s* | QEMU CPU |
|---|---|---|---|---|---|---|
| jvmos, no request | 186 | 683 | 683 | 0 | 37.7k | 1850 ms |
| jvmos, request #1 | 188 | 685 | **207** | 478 | 6.2k | 1970 ms |
| jvmos, request #2 | 187 | 665 | **212** | 453 | 6.0k | 1880 ms |
| Ubuntu, no request | 529 | 947 | 947 | 0 | 31.8k | 1960 ms |
| Ubuntu, request #1 | 523 | 1013 | 527 | 486 | 5.8k | 2080 ms |
| Ubuntu, request #2 | 508 | 954 | 556 | 398 | 5.9k | 2150 ms |
| Ubuntu tuned, no request | 399 | 871 | 871 | 0 | 36.2k | 1870 ms |
| Ubuntu tuned, request #1 | 385 | 861 | 426 | 435 | 7.4k | 1890 ms |
| Ubuntu tuned, request #2 | 388 | 867 | 441 | 426 | 8.0k | 1930 ms |

*∫(RSS − idle RSS) from t=5 s. Agent replies identical in shape on both (`gc_ms=14–18`, committed ~650 → 16 MiB).

## Findings
1. **The collaboration mechanism is OS-independent.** Agent + G1 uncommit + free page reporting return the
   load wave on stock Ubuntu just as on jvmos (≈400–490 MiB back, excess memory·time 5.8–6.2k on both, back to
   within 0–50 MiB of idle). E1–E6's results are not an artefact of the trimmed guest — and equally, they are not
   an argument *for* it: any distro VM can get them.
2. **Generic distro tuning closes about 40 % of the floor gap, not all of it.** Masking units and skipping
   firmware/GRUB halves boot time (7.5 → 3.9 s) and cuts idle RSS by ~130 MiB, but jvmos is still ~200 MiB/VM
   smaller, ×13 faster to first request and ×2.5 cheaper idle. What remains is structural: systemd + udev +
   journald + networkd, a 31 MB initramfs, a 6.8 generic kernel with every driver/subsystem built in or loaded,
   and a 3 GiB ext4 root whose metadata and page cache are touched at boot. Getting past that is no longer
   "tuning" — it is building a purpose-made guest, i.e. jvmos.
3. **What trimming buys is a constant per-VM floor**, not dynamic behaviour: ~330 MiB less host RSS per idle VM,
   ×25 faster to first request, ×5 less idle CPU, ×11–34 smaller image. At this service size the floor is
   *larger than the service itself* (idle JVM ≈ 60 MiB): Ubuntu's idle RSS is 2.8× jvmos'.
4. Relevance depends on deployment shape: for many small/idle services (scale-to-zero, per-tenant VMs, burst
   start) the floor and boot time dominate; for a few large heaps (multi-GiB), +330 MiB and 7 s are minor and the
   design's value is in the collaboration (V1–V4), which a distro guest can also use.

## Fairness / limits
- B is stock except for cloud-init. C is generic tuning only: the `ubuntu-minimal` cloud image, removing packages,
  a `linux-kvm` kernel or systemd-less boot were not tried; each would move C further toward A.
- Distro kernel 6.8 vs 6.18 — kernel version differs as well as config.
- One host, 5 boot runs / 2 reclaim runs per side; ranges shown, not significance tests.
- Ubuntu's `page_reporting_order` is set by the unit at start (sysfs, root); end RSS within 20–50 MiB of idle is
  consistent with it taking effect but it was not read back.
