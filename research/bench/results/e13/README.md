# Experiment E13: system image on virtio-pmem with EROFS DAX (tried, then removed)

Question: if the read-only JDK/app image is mapped from the host instead of cached in each guest, how much
does the floor drop, and does it beat E12's "drop the guest page cache under pressure"?

**Setup tried:** the image as a `virtio-pmem-pci` device backed by one read-only file shared by all VMs,
mounted `erofs -o dax=always`. What it took:
- QEMU 8.2 `microvm` has no memory-device support, so virtio-pmem gets no address there: **q35** was needed
  (same PVH kernel, booted by SeaBIOS).
- Kernel: + ACPI, PCIe ECAM, ZONE_DEVICE, LIBNVDIMM, VIRTIO_PMEM, FS_DAX. With ACPI on, QEMU placed the initrd over the ACPI
  tables, so the initramfs had to be built into the kernel.
- The image must be **uncompressed and without inline tails** (`mkfs.erofs -Enoinline_data`): otherwise EROFS
  falls back to the page cache (first tries: 72, then 51 MiB still cached). 126 MB instead of 81 MB.

## Single VM idle (`bench/e12-floor.sh`; QEMU memory split into private anon and file-backed)
| | guest page cache | QEMU private (anon) | QEMU file-backed |
|---|---|---|---|
| virtio-blk (default) | 94 MiB | 427 MiB | 30 MiB (QEMU binaries) |
| virtio-blk after DROPCACHES (E12) | 35 MiB | 368 MiB | 30 MiB |
| **pmem + DAX** | **0** | **335 MiB** | 96 MiB (the shared image, one copy for all VMs) |

## Three VMs, E11 configuration without page-cache dropping (raw: `../e8/e13-*`)
| limit | configuration | cgroup, first 20 s | items p99 | light errors | batches done / 26 |
|---|---|---|---|---|---|
| 1900M | E11 (blk) | ~1420 | 8 ms | 0 | 4 / 4 |
| 1900M | E12 (blk + drop caches) | ~1380 | 9–15 ms | 0 | 19 / 22 |
| 1900M | **E13 (pmem + DAX)**, 3 runs | **1150–1190** | 8–12 ms | 0 | **8 / 25 / 19** |
| 2200M | E13 (pmem + DAX) | ~1190 | 10 ms | 0 | 25 |

Under load the cgroup settles at the same level as in E12 (~1650–1740 MiB averaged over 30 s windows in both).

## Verdict: removed
- **The idle floor drops clearly**: −230 MiB for three VMs, more than dropping caches, and without repeated
  cache refills.
- **But it did not improve the result that matters here:** batches completed at 1900M were 8 / 25 / 19
  (very noisy) against E12's 19 / 22. While batches run, the floor is not the binding term: live batch
  memory and heap headroom are.
- **And it costs:** microvm has to be replaced by q35 with ACPI, the initramfs goes into the kernel, and the image
  is 55 % larger. The default path would get heavier for an idle-only gain.

So the code was reverted (run.sh, init, kernel profile); only `bench/e12-floor.sh` keeps the anon/file split.
DAX becomes worth revisiting with a VMM whose minimal machine supports pmem (e.g. Cloud Hypervisor `--pmem`,
Firecracker), or for **density of idle services**, where the −77 MiB per VM is the whole story.

## Limits
3 runs at 1900M, 1 at 2200M. The q35 machine also changes the QEMU overhead slightly, which this split does not
isolate.
