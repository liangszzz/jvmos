package jvmos.kernel;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;

import static java.lang.foreign.ValueLayout.*;

/** Platform calls of jvmos (platform layer) used by the Java kernel path; restricted to this module. */
final class Sys {
    private static final Linker LINKER = Linker.nativeLinker();
    private static final MethodHandle SYSCALL = LINKER.downcallHandle(
            LINKER.defaultLookup().find("syscall").orElseThrow(),
            FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG, JAVA_LONG),
            Linker.Option.firstVariadicArg(1));
    static final VarHandle INT = JAVA_INT.varHandle();
    static final VarHandle SHORT = JAVA_SHORT.varHandle();

    static long syscall(long nr, long a, long b, long c) {
        try {
            return (long) SYSCALL.invokeExact(nr, a, b, c);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    /** Physically contiguous, zeroed memory; its address is also its physical (DMA) address. */
    static MemorySegment dmaAlloc(long bytes) {
        long p = syscall(1000, bytes, 0, 0);
        if (p <= 0) throw new IllegalStateException("jv_dma_alloc failed: " + p);
        return MemorySegment.ofAddress(p).reinterpret(bytes);
    }

    /** {mmio base, gsi} of the i-th device reserved for Java, or null. */
    static long[] device(int i) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(16);
            if (syscall(1001, i, out.address(), 0) != 0) return null;
            return new long[] { out.get(JAVA_LONG, 0), out.get(JAVA_LONG, 8) };
        }
    }

    /** {mmio base, gsi, index} of the first device reserved for Java whose virtio device id is {@code id} (1 net, 2 blk), or null. */
    static long[] deviceByType(int id, int skip) {
        for (int i = 0; ; i++) {
            long[] d = device(i);
            if (d == null) return null;
            if (d[0] != 0 && mmio(d[0], 16).get(JAVA_INT, 8) == id && skip-- == 0) return new long[] { d[0], d[1], i };
        }
    }

    /** An interrupt vector for the PCI function {@code bdf} (bus << 8 | device << 3 | function): { platform device index (for irqWait), MSI address, MSI data }, or null. */
    static long[] msiAlloc(int bdf) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(24);
            if (syscall(1010, out.address(), bdf, 0) != 0) return null;
            return new long[] { out.get(JAVA_LONG, 0), out.get(JAVA_LONG, 8), out.get(JAVA_LONG, 16) };
        }
    }

    /** bus<<8|dev<<3|fn of the NVMe controller the platform layer reads the root file system from, or -1. */
    /** Step the wall clock by {@code ns} (System.nanoTime() is not affected). */
    static void adjustClock(long ns) { syscall(1016, ns, 0, 0); }
    static boolean platformDisk(int bdf) { return syscall(1015, bdf, 0, 0) == 1; }

    /** Physical address of PCI configuration space, as the platform found it (ACPI MCFG). */
    static long ecam() { return syscall(1012, 0, 0, 0); }
    /** Number of buses that configuration space covers. */
    static int pciBuses() { return (int) syscall(1012, 1, 0, 0); }
    /** Where the device registers at physical address {@code pa} can be accessed (uncached). */
    static long mmioMap(long pa, long size) {
        long v = syscall(1013, pa, size, 0);
        if (v < 0x7f00_0000_0000L) throw new IllegalStateException("cannot map device registers at " + Long.toHexString(pa) + ": " + v);
        return v;
    }

    /** Tell the platform the interface the Java stack serves (for the SIOCGIF* ioctls). */
    static void netif(int ip, int mask, byte[] mac) {
        long m = 0;
        for (byte b : mac) m = m << 8 | (b & 0xff);
        syscall(1014, ip & 0xffffffffL, mask & 0xffffffffL, m);
    }

    /** Interrupt count of device i; blocks up to timeoutNs while it is still {@code seen}. */
    static long irqWait(int i, long seen, long timeoutNs) {
        return syscall(1002, i, seen, timeoutNs);
    }

    /** Wake the packet loop if it sleeps in {@link #irqWait}. */
    static void kick(int dev) { syscall(1006, dev, 0, 0); }

    private static final long NR_GETTID = System.getProperty("os.arch").equals("aarch64") ? 178 : 186;
    static int gettid() { return (int) syscall(NR_GETTID, 0, 0, 0); }

    /** At most quotaUs of CPU per periodUs for thread tid (kernel scheduler); (0, 0) removes the cap. */
    static void cpuCap(int tid, long quotaUs, long periodUs) { syscall(1004, tid, quotaUs, periodUs); }

    /** The application group (all threads that joined, and their children) may use quotaUs of CPU per periodUs; (0, 0) removes the cap. */
    static void groupCap(long quotaUs, long periodUs) { syscall(1007, quotaUs, periodUs, 0); }
    /** The calling thread and the threads it creates from now on belong to the application group. */
    static void groupJoin() { syscall(1008, 0, 0, 0); }
    /** { cpu ns used by the group, throttle events, used in this period (ns), quota per period (ns) } */
    static long[] groupStat() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(32);
            syscall(1009, out.address(), 0, 0);
            return out.toArray(JAVA_LONG);
        }
    }

    static long[] stats() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment out = a.allocate(64);
            syscall(1003, out.address(), 0, 0);
            return out.toArray(JAVA_LONG);
        }
    }

    static MemorySegment mmio(long base, long size) {
        return MemorySegment.ofAddress(base).reinterpret(size);
    }

    private Sys() {}
}
