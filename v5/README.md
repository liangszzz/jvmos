# V5: LKL + FFM — file and TCP in user space (form B feasibility)

**Question (design doc §11, V5):** can a Java process use a Linux kernel linked into its own address space
(LKL, "Linux Kernel Library") for files and TCP, through FFM only (no JNI, no C glue)?

**Setup:** LKL from `github.com/lkl/linux` (shallow clone, Linux 6.18, commit 642b93a78) built on the host
(`make -C tools/lkl`), **plus `lkl-virtio-blk-flush.patch`** (below). `LklDemo.java` (JDK 25, run as a source
file with `--enable-native-access`) binds `lkl_init`, `lkl_disk_add`, `lkl_start_kernel`, `lkl_mount_dev`,
`lkl_syscall`, `lkl_if_up`, `lkl_umount_dev`, `lkl_sys_halt` with FFM downcalls and calls Linux syscalls through
`lkl_syscall(nr, long[6])` (asm-generic numbers). Disk: a 1 GiB host file formatted ext4 on the host, attached
as an LKL virtio-blk disk. Each test is repeated with the plain JDK on the host, **on the same disk**.

## Results (final version, 2 runs)
| | LKL inside the JVM | host kernel (plain JDK) | LKL / host |
|---|---|---|---|
| kernel boot | **70–85 ms** (`mem=128M`) | – | |
| ext4 write 256 MiB + fsync (**durable**) | 278–282 MiB/s | 681–683 MiB/s | ~41 % |
| ext4 read 256 MiB (page cache) | 1.34–1.42 GiB/s | 8.8–10.1 GiB/s | ~15 % |
| TCP loopback, 1 GiB, 1 MiB writes | 1.9–3.0 GiB/s | 3.6 GiB/s | 53–81 % |
| process RSS at the end | 244 MiB (JVM + LKL with 128 MiB RAM) | | |

**Durability, verified:**
- every run ends with a clean ext4 (`needs_recovery` cleared; `e2fsck -fn` clean, files visible on the host
  with the right content and wall-clock timestamps; 6/6 + 2/2 runs);
- **crash test** (3/3): the JVM is killed with `halt(9)` right after `fsync` returns, with no unmount and no LKL
  halt. LKL had issued `fdatasync` to the host before its `fsync` returned (3 calls, strace), and after
  journal recovery the fsynced file is intact.

## What had to be fixed
1. **fsync never reached the host** (first version: no `fdatasync` at all, inflated write numbers). There were
   two bugs in LKL's virtio-blk host side (`tools/lkl/lib/virtio_blk.c`, `lkl-virtio-blk-flush.patch`):
   - the device advertised no features (`device_features = 0`), so the LKL kernel ran the disk write-through
     and never sent flushes. Fix: advertise `VIRTIO_BLK_F_FLUSH` → the kernel switches to `write back`;
   - flushes were then sent but **silently dropped**: `blk_enqueue` rejected every request with fewer than 3
     buffers, while a FLUSH has only header + status. Fix: accept 2.
2. **Unclean unmount** (`needs_recovery` left set; the data was only in the journal). `lkl_umount_dev` returns 0,
   but the ext4 teardown runs in deferred work that may not happen before halt (an extra syscall + `sync` fixed
   2/4 runs only). Fix in the caller: `sync`, then **remount read-only** (ext4 commits and checkpoints its journal
   and clears `needs_recovery` synchronously), then unmount.
3. **No wall clock** (files dated 1970): set LKL's `CLOCK_REALTIME` from the host right after boot.

## Findings
1. **Form B's mechanism works with FFM alone.** A JVM boots a Linux kernel in-process in under 100 ms, mounts ext4
   with the kernel's own driver, writes durably, and runs TCP through the kernel's own stack, in ~200 lines of Java.
2. **The cost is real:** durable writes at ~41 % of the host, cached reads at ~15 %, TCP at 53–81 %. The likely causes
   are a per-syscall `lkl_syscall` crossing, LKL's own data copy, and a single virtio queue served by one host
   thread. Small I/O will be hurt most. V6 has to show whether a real service notices.
3. **LKL as shipped is not durable**; with the two-line patch and a careful shutdown sequence it is.

## External network (TAP)
A host TAP device (`lkltap0`, host side 10.99.0.1/24, created once with `sudo ip tuntap add … user …`) is given
to LKL with `lkl_netdev_tap_create` + `lkl_netdev_add` before boot; after boot `lkl_if_up` and `lkl_if_set_ipv4`
put LKL at 10.99.0.2/24 (run with `LKL_TAP=lkltap0`). Traffic now leaves the JVM's in-process kernel and goes
through the host kernel. 3 runs (1 GiB once, 256 MiB twice), no offloads:

| | LKL (in the JVM) ↔ host via TAP | host loopback (reference) |
|---|---|---|
| stream host → LKL (JDK client on the host, LKL server) | 540–585 MiB/s | 3.6 GiB/s |
| stream LKL → host (LKL client, JDK server on the host) | 228–274 MiB/s | |
| 1-byte request/response, 18 k round trips | p50 76–93 µs, p99 114–122 µs | p50 21–35 µs, p99 31–45 µs |

- It works in both directions with every byte accounted for; a host process talks to a server that runs in the
  JVM's own kernel exactly as it would to a VM.
- It is slow next to host loopback (no fair VM baseline was measured here): each packet crosses the TAP with
  a read/write syscall, without segmentation or checksum offload. Sending from LKL is the slower direction.
- **Offloads hang:** with `offload = 0x8883` (CSUM, GUEST_CSUM, GUEST/HOST_TSO4, MRG_RXBUF) the first stream
  never completes (killed after 300 s, 2/2). LKL's TAP backend and the host's vnet header do not agree; not
  investigated further.

## Still open
- Network offloads (TSO/checksum) over the TAP hang; without them LKL↔host throughput is 228–585 MiB/s.
- A fair baseline for the network: the same service in a jvmos microvm over TAP/vhost-net.
- The LKL patch is local (`/data/src/lkl`); worth offering upstream.

## Limits
2–3 runs for the throughput numbers; microbenchmarks; LKL default config; single client/server thread.
