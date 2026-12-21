package jkern.kernel;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the kernel alive when an application eats the shared heap.
 *
 * <p>Java has one heap per VM, so an application that fills it also starves the kernel's own allocations (packet
 * loop, TCP buffers). Two defences: (1) load shedding: when the live data after the last collection exceeds
 * {@code heap} percent of the maximum heap ({@code -Djkern.main.quota=heap:N}, default 90), new connections are
 * refused with RST until it falls ten points below; (2) an emergency reserve: a block that the kernel frees when
 * it runs into OutOfMemoryError itself, so that the packet loop can log, drop the packet and carry on instead of
 * dying. The reserve is re-allocated once the heap has recovered.
 */
final class Guard {
    static volatile boolean pressure;
    static volatile long shed, oomCaught, pressureEvents;
    static int limitPct = 90;
    private static final int RESERVE = 6 << 20;
    private static volatile byte[] reserve = new byte[RESERVE];
    private static final long MAX = Runtime.getRuntime().maxMemory();
    private static final List<MemoryPoolMXBean> POOLS = new ArrayList<>();
    private static long lastCheck;

    static {
        for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans())
            if (p.getType() == MemoryType.HEAP && p.getCollectionUsage() != null) POOLS.add(p);
    }

    /** Live bytes after the most recent collection, summed over the heap pools. */
    static long live() {
        long s = 0;
        for (MemoryPoolMXBean p : POOLS) { var u = p.getCollectionUsage(); if (u != null) s += u.getUsed(); }
        return s;
    }

    /** Called from the packet loop; cheap enough to call every round (it only looks every 50 ms). */
    static void check(long nowNs) {
        if (nowNs - lastCheck < 50_000_000L) return;
        lastCheck = nowNs;
        try {
            long l = live(), hi = MAX / 100 * limitPct, lo = MAX / 100 * Math.max(limitPct - 10, 10);
            if (!pressure && l > hi) {
                pressure = true; pressureEvents++;
                Kernel.log(String.format("heap guard: live data %d MiB of %d MiB is over %d%%: refusing new connections", l >> 20, MAX >> 20, limitPct));
            } else if (pressure && l < lo) {
                pressure = false;
                Kernel.log(String.format("heap guard: live data %d MiB, accepting connections again", l >> 20));
            }
            if (reserve == null && l < lo) reserve = new byte[RESERVE];
        } catch (Throwable t) { /* no memory even for this: stay as we are */ }
    }

    /** The kernel itself hit OutOfMemoryError: give back the reserve so the next allocation can succeed. */
    static void oom(Throwable t) {
        reserve = null;
        pressure = true;
        if (oomCaught++ % 100 == 0) Kernel.log("kernel ran out of heap (" + t + "): reserve released, dropping work (" + oomCaught + " times)");
    }
}
