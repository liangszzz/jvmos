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
 * loop, TCP buffers). Two defences: (1) load shedding: when the heap in use after collections stays above
 * {@code heap} percent of the maximum heap ({@code -Djkern.main.quota=heap:N}, default 90), new connections are
 * refused with RST until it falls ten points below. What a young collection leaves behind still holds the old
 * generation's garbage (G1 between marking and mixed collections can read 95% with half of it live), so the figure is
 * checked first: another thread asks for a full collection (at most every ten seconds; in between, the figure has to
 * stay high for a second); (2) an emergency reserve: a block that the kernel frees when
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
    private static long lastCheck, overSince;
    private static final long HOLD_NS = 1_000_000_000L, VERIFY_EVERY_NS = 10_000_000_000L;
    private static long lastVerify;
    private static volatile boolean verifying, verified;
    /** Asks for the full collection: not on the packet loop, which a concurrent collector would hold up for the whole cycle. */
    private static final Thread VERIFIER = Thread.ofPlatform().daemon().name("jkern-heapcheck").unstarted(() -> {
        for (;;) {
            java.util.concurrent.locks.LockSupport.park();
            if (!verifying) continue;
            try { System.gc(); } catch (Throwable t) { /* no memory for it: the figure stands */ }
            verified = true;
            verifying = false;
        }
    });

    static {
        for (MemoryPoolMXBean p : ManagementFactory.getMemoryPoolMXBeans())
            if (p.getType() == MemoryType.HEAP && p.getCollectionUsage() != null) POOLS.add(p);
        VERIFIER.start();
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
            boolean done = verified; // read before the figure: then the figure is from after that collection
            verified = false;
            long l = live(), hi = MAX / 100 * limitPct, lo = MAX / 100 * Math.max(limitPct - 10, 10);
            if (l <= hi) overSince = 0; else if (overSince == 0) overSince = nowNs;
            boolean sure = false;
            if (!pressure && l > hi) {
                if (done) sure = true;
                else if (lastVerify == 0 || nowNs - lastVerify >= VERIFY_EVERY_NS) {
                    lastVerify = nowNs; verifying = true;
                    java.util.concurrent.locks.LockSupport.unpark(VERIFIER);
                } else sure = nowNs - overSince >= HOLD_NS && (!verifying || nowNs - lastVerify >= HOLD_NS);
            }
            if (sure) {
                pressure = true; pressureEvents++;
                Kernel.log(String.format("heap guard: %d MiB of %d MiB still in use after collecting, over %d%%: refusing new connections", l >> 20, MAX >> 20, limitPct));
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
