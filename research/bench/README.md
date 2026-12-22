# Boot benchmarks

`bench/boot-time.sh [runs]` measures, per run: host time from QEMU launch to first HTTP 200
(`http_ready_ms`), guest kernel uptime when the app reported ready, JVM uptime, QEMU RSS on the host,
image and kernel size. Results go to `bench/results/*.csv`. Host: Ryzen 7 2700X, KVM, 2 vCPU, 512M.

| layout | QEMU → HTTP 200 | kernel → app ready | host RSS | kernel | image |
| --- | --- | --- | --- | --- | --- |
| q35 + SeaBIOS + defconfig bzImage + all-in-initramfs (step 1) | ~0.97 s | 0.67 s | ~274 MiB | 11 MiB | 36 MiB |
| microvm + PVH tiny vmlinux + erofs system disk (step 2) | **~0.29 s** | **0.16 s** | **~174 MiB** | 1.9 MiB bzImage / 13 MiB vmlinux | 0.4 MiB initrd + 42 MiB erofs |

Note: the step-1 CSV (`boot-20261206-043458.csv`, ~1.14 s) is inflated by about 0.17 s: the probe used
`curl --max-time 1`, and QEMU user-net accepts the TCP connection before the guest listens, so each early
probe hung for up to 1 s. Fixed to 50 ms probes.
