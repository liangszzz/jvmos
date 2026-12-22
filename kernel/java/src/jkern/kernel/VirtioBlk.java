package jkern.kernel;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.VarHandle;

import static java.lang.foreign.ValueLayout.*;

/**
 * virtio-blk driver (virtio-mmio, legacy interface) in Java: one request in flight, synchronous.
 * The device is reserved for Java by the platform layer; the rings and buffers are DMA memory whose
 * address is also its physical address.
 */
final class VirtioBlk implements BlockDev {
    private static final int MAGIC = 0x000, VERSION = 0x004, DEVICE_ID = 0x008, HOST_FEATURES = 0x010,
            GUEST_FEATURES = 0x020, GUEST_PAGE_SIZE = 0x028, QUEUE_SEL = 0x030, QUEUE_NUM_MAX = 0x034,
            QUEUE_NUM = 0x038, QUEUE_ALIGN = 0x03c, QUEUE_PFN = 0x040, QUEUE_NOTIFY = 0x050,
            INT_STATUS = 0x060, INT_ACK = 0x064, STATUS = 0x070, CONFIG = 0x100;
    private static final int QN = 64, MAXIO = 256 * 1024, T_IN = 0, T_OUT = 1, T_FLUSH = 4, F_FLUSH = 1 << 9;
    private static final short F_NEXT = 1, F_WRITE = 2;
    private static final long AVAIL = 16L * QN, USED = 4096;

    private final MemorySegment regs, ring, io; // io: [0,16) request header, 16 status, 4096.. data
    private final int dev;
    private final long sectors;
    private final boolean flushable;
    private short availIdx, lastUsed;
    long requests, bytes;

    VirtioBlk(long base, int devIndex) {
        dev = devIndex;
        regs = Sys.mmio(base, 0x200);
        if (r(MAGIC) != 0x74726976 || r(DEVICE_ID) != 2) throw new IllegalStateException("not a virtio-blk device at " + Long.toHexString(base));
        if (r(VERSION) != 1) throw new IllegalStateException("only the legacy virtio-mmio interface is implemented");
        w(STATUS, 0);
        w(STATUS, 1 | 2);
        int features = r(HOST_FEATURES);
        flushable = (features & F_FLUSH) != 0;
        w(GUEST_FEATURES, features & F_FLUSH);
        w(GUEST_PAGE_SIZE, 4096);
        w(QUEUE_SEL, 0);
        if (r(QUEUE_NUM_MAX) < QN) throw new IllegalStateException("queue too small");
        ring = Sys.dmaAlloc(USED + 4096);
        w(QUEUE_NUM, QN);
        w(QUEUE_ALIGN, 4096);
        w(QUEUE_PFN, (int) (ring.address() >>> 12));
        io = Sys.dmaAlloc(4096 + MAXIO);
        sectors = (r(CONFIG) & 0xffffffffL) | ((long) r(CONFIG + 4) << 32);
        w(STATUS, 1 | 2 | 4);
    }

    private int r(int off) { return (int) Sys.INT.getVolatile(regs, (long) off); }
    private void w(int off, int v) { Sys.INT.setVolatile(regs, (long) off, v); }

    public long size() { return sectors * 512; }
    boolean flushSupported() { return flushable; }
    public String describe() { return "virtio-blk, flush " + flushable; }

    public synchronized void read(long off, byte[] b, int bo, int len) throws IOException {
        check(off, len);
        for (int done = 0; done < len; ) {
            int n = Math.min(MAXIO, len - done);
            request(T_IN, (off + done) / 512, n);
            MemorySegment.copy(io, JAVA_BYTE, 4096, b, bo + done, n);
            done += n;
        }
    }

    public synchronized void write(long off, byte[] b, int bo, int len) throws IOException {
        check(off, len);
        for (int done = 0; done < len; ) {
            int n = Math.min(MAXIO, len - done);
            MemorySegment.copy(b, bo + done, io, JAVA_BYTE, 4096, n);
            request(T_OUT, (off + done) / 512, n);
            done += n;
        }
    }

    public synchronized void flush() throws IOException { if (flushable) request(T_FLUSH, 0, 0); }

    private void check(long off, int len) throws IOException {
        if ((off & 511) != 0 || (len & 511) != 0 || off < 0 || off + len > size()) throw new IOException("bad disk access " + off + "+" + len);
    }

    private void desc(int i, long addr, int len, short flags, int next) {
        ring.set(JAVA_LONG, 16L * i, addr);
        ring.set(JAVA_INT, 16L * i + 8, len);
        ring.set(JAVA_SHORT, 16L * i + 12, flags);
        ring.set(JAVA_SHORT, 16L * i + 14, (short) next);
    }

    private void request(int type, long sector, int len) throws IOException {
        long a = io.address();
        io.set(JAVA_INT, 0, type); io.set(JAVA_INT, 4, 0); io.set(JAVA_LONG, 8, sector);
        io.set(JAVA_BYTE, 16, (byte) 0xff);
        if (len > 0) {
            desc(0, a, 16, F_NEXT, 1);
            desc(1, a + 4096, len, (short) (F_NEXT | (type == T_IN ? F_WRITE : 0)), 2);
            desc(2, a + 16, 1, F_WRITE, 0);
        } else {
            desc(0, a, 16, F_NEXT, 1);
            desc(1, a + 16, 1, F_WRITE, 0);
        }
        ring.set(JAVA_SHORT, AVAIL + 4 + 2L * (availIdx & (QN - 1)), (short) 0);
        availIdx++;
        VarHandle.releaseFence();
        Sys.SHORT.setVolatile(ring, AVAIL + 2, availIdx);
        VarHandle.fullFence();
        w(QUEUE_NOTIFY, 0);
        long deadline = System.nanoTime() + 30_000_000_000L;
        for (;;) {
            if (usedIdx() != lastUsed) break;
            long seen = Sys.irqWait(dev, 0, 0);
            ackInterrupt();
            if (usedIdx() != lastUsed) break; // completed between the check and the ack
            if (System.nanoTime() > deadline) throw new IOException("virtio-blk request timed out");
            Sys.irqWait(dev, seen, 5_000_000L);
        }
        lastUsed++;
        VarHandle.acquireFence();
        requests++; bytes += len;
        int status = io.get(JAVA_BYTE, 16) & 0xff;
        if (status != 0) throw new IOException("virtio-blk request failed, status " + status);
    }

    private short usedIdx() { return (short) Sys.SHORT.getVolatile(ring, USED + 2); }

    private void ackInterrupt() {
        int s = r(INT_STATUS);
        if (s != 0) w(INT_ACK, s);
    }
}
