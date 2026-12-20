package jkern.kernel;

import java.lang.foreign.MemorySegment;
import java.lang.invoke.VarHandle;

import static java.lang.foreign.ValueLayout.*;

/**
 * virtio-net driver (virtio-mmio, legacy interface) in Java. Runs in ring 0: MMIO registers and
 * the rings live at their physical addresses, which are also their virtual addresses.
 * No offloads are negotiated; frames carry a 10-byte legacy virtio-net header.
 */
final class VirtioNet {
    static final int HDR = 10, BUF = 2048, QN = 256;
    private static final int MAGIC = 0x000, VERSION = 0x004, DEVICE_ID = 0x008, HOST_FEATURES = 0x010,
            GUEST_FEATURES = 0x020, GUEST_PAGE_SIZE = 0x028, QUEUE_SEL = 0x030, QUEUE_NUM_MAX = 0x034,
            QUEUE_NUM = 0x038, QUEUE_ALIGN = 0x03c, QUEUE_PFN = 0x040, QUEUE_NOTIFY = 0x050,
            INT_STATUS = 0x060, INT_ACK = 0x064, STATUS = 0x070, CONFIG = 0x100;
    private static final short F_NEXT = 1, F_WRITE = 2;

    final MemorySegment regs;
    final int devIndex;
    final byte[] mac = new byte[6];
    private final Ring rx, tx;
    private final MemorySegment rxBufs, txBufs;
    private int txFree = QN, txNextSlot = 0;
    private boolean txKick;
    /** VIRTIO_RING_F_EVENT_IDX: kick / interrupt only when the other side asked for this index. */
    final boolean eventIdx;
    long rxFrames, txFrames, notifies;

    /** One split virtqueue (legacy layout, 4 KiB alignment). */
    static final class Ring {
        final MemorySegment mem; final long desc, avail, used;
        short availIdx, lastUsed, kickedIdx;
        Ring(int n) {
            long availOff = 16L * n, usedOff = align(availOff + 6 + 2L * n, 4096);
            mem = Sys.dmaAlloc(usedOff + align(6 + 8L * n, 4096));
            desc = 0; avail = availOff; used = usedOff;
        }
        void setDesc(int i, long addr, int len, short flags) {
            mem.set(JAVA_LONG, desc + 16L * i, addr);
            mem.set(JAVA_INT, desc + 16L * i + 8, len);
            mem.set(JAVA_SHORT, desc + 16L * i + 12, flags);
            mem.set(JAVA_SHORT, desc + 16L * i + 14, (short) 0);
        }
        void push(int head) {
            mem.set(JAVA_SHORT, avail + 4 + 2L * (availIdx & (QN - 1)), (short) head);
            availIdx++;
        }
        void publish() {
            VarHandle.releaseFence();
            Sys.SHORT.setVolatile(mem, avail + 2, availIdx);
        }
        short usedIdx() { return (short) Sys.SHORT.getVolatile(mem, used + 2); }
        int usedId(int slot) { return mem.get(JAVA_INT, used + 4 + 8L * (slot & (QN - 1))); }
        int usedLen(int slot) { return mem.get(JAVA_INT, used + 8 + 8L * (slot & (QN - 1))); }
        boolean deviceWantsNotify() { return ((short) Sys.SHORT.getVolatile(mem, used) & 1) == 0; }
        void suppressInterrupts(boolean off) { Sys.SHORT.setVolatile(mem, avail, (short) (off ? 1 : 0)); }
        /** used_event (driver -> device): interrupt me once the used index passes this. */
        void setUsedEvent(short v) { Sys.SHORT.setVolatile(mem, avail + 4 + 2L * QN, v); }
        /** avail_event (device -> driver): the device wants a kick once avail passes this. */
        short availEvent() { return (short) Sys.SHORT.getVolatile(mem, used + 4 + 8L * QN); }
        /** After publish(): does the device need a notification for the entries since the last kick? */
        boolean needKick(boolean eventIdx) {
            VarHandle.fullFence();
            boolean k;
            if (eventIdx) {
                int e = availEvent() & 0xffff, nw = availIdx & 0xffff, old = kickedIdx & 0xffff;
                k = ((nw - e - 1) & 0xffff) < ((nw - old) & 0xffff); // vring_need_event
            } else k = deviceWantsNotify();
            kickedIdx = availIdx;
            return k;
        }
    }

    static long align(long v, long a) { return (v + a - 1) & -a; }

    VirtioNet(long base, int devIndex) {
        this.devIndex = devIndex;
        regs = Sys.mmio(base, 0x200);
        if (r(MAGIC) != 0x74726976 || r(DEVICE_ID) != 1) throw new IllegalStateException("not a virtio-net device at " + Long.toHexString(base));
        if (r(VERSION) != 1) throw new IllegalStateException("only the legacy virtio-mmio interface is implemented");
        w(STATUS, 0);
        w(STATUS, 1 | 2); // ACKNOWLEDGE | DRIVER
        int features = r(HOST_FEATURES);
        eventIdx = (features & (1 << 29)) != 0 && !Boolean.getBoolean("jkern.noEventIdx");
        w(GUEST_FEATURES, features & ((1 << 5) | (eventIdx ? 1 << 29 : 0))); // MAC (+ EVENT_IDX)
        w(GUEST_PAGE_SIZE, 4096);
        for (int i = 0; i < 6; i++) mac[i] = regs.get(JAVA_BYTE, (long) CONFIG + i);
        rx = setupQueue(0); tx = setupQueue(1);
        rxBufs = Sys.dmaAlloc((long) QN * BUF);
        txBufs = Sys.dmaAlloc((long) QN * BUF);
        for (int i = 0; i < QN; i++) { rx.setDesc(i, rxBufs.address() + (long) i * BUF, BUF, F_WRITE); rx.push(i); }
        rx.publish();
        rx.kickedIdx = rx.availIdx;
        tx.suppressInterrupts(true); // completions are reclaimed lazily
        tx.setUsedEvent((short) (QN / 2)); // (with EVENT_IDX the flag is ignored: ask rarely)
        w(STATUS, 1 | 2 | 4); // DRIVER_OK
        w(QUEUE_NOTIFY, 0);
    }

    private Ring setupQueue(int q) {
        w(QUEUE_SEL, q);
        int max = r(QUEUE_NUM_MAX);
        if (max < QN) throw new IllegalStateException("queue " + q + " too small: " + max);
        Ring ring = new Ring(QN);
        w(QUEUE_NUM, QN);
        w(QUEUE_ALIGN, 4096);
        w(QUEUE_PFN, (int) (ring.mem.address() >>> 12));
        return ring;
    }

    int r(int off) { return (int) Sys.INT.getVolatile(regs, (long) off); }
    void w(int off, int v) { Sys.INT.setVolatile(regs, (long) off, v); }

    /** Acknowledge the interrupt line (level semantics on the device side). */
    void ackInterrupt() {
        int s = r(INT_STATUS);
        if (s != 0) w(INT_ACK, s);
    }

    /** Acknowledge without reading the status first: one MMIO exit instead of two. */
    void ackAll() { w(INT_ACK, 3); }

    interface FrameSink { void frame(MemorySegment buf, int off, int len); }

    /** Deliver all received frames; returns how many. Buffers are recycled immediately. */
    int pollRx(FrameSink sink) {
        int n = 0;
        short used = rx.usedIdx();
        while (rx.lastUsed != used) {
            int id = rx.usedId(rx.lastUsed), len = rx.usedLen(rx.lastUsed);
            rx.lastUsed++;
            if (len > HDR) sink.frame(rxBufs, id * BUF + HDR, len - HDR);
            rx.push(id);
            n++;
            if (rx.lastUsed == used) used = rx.usedIdx();
        }
        if (n > 0) {
            rx.publish();
            rxFrames += n;
            if (rx.needKick(eventIdx)) { w(QUEUE_NOTIFY, 0); notifies++; }
        }
        if (eventIdx) rx.setUsedEvent(rx.lastUsed); // interrupt on the next received frame
        return n;
    }

    /** True if received frames are waiting (after re-arming: used to close the lost-wakeup window). */
    boolean rxPending() {
        VarHandle.fullFence();
        return rx.lastUsed != rx.usedIdx();
    }

    private void reclaimTx() {
        short used = tx.usedIdx();
        while (tx.lastUsed != used) { tx.lastUsed++; txFree++; }
        if (eventIdx) tx.setUsedEvent((short) (tx.lastUsed + QN / 2));
    }

    /** Copy a frame into a TX buffer and queue it (sent at the next {@link #flushTx}). */
    boolean send(byte[] frame, int len) {
        if (txFree == 0) reclaimTx();
        if (txFree == 0) return false;
        int slot = txNextSlot;
        txNextSlot = (txNextSlot + 1) & (QN - 1);
        long off = (long) slot * BUF;
        txBufs.asSlice(off, HDR).fill((byte) 0);
        MemorySegment.copy(MemorySegment.ofArray(frame), 0, txBufs, off + HDR, len);
        tx.setDesc(slot, txBufs.address() + off, HDR + len, (short) 0);
        tx.push(slot);
        txFree--;
        txKick = true;
        txFrames++;
        return true;
    }

    void flushTx() {
        if (!txKick) return;
        txKick = false;
        tx.publish();
        if (tx.needKick(eventIdx)) { w(QUEUE_NOTIFY, 1); notifies++; }
    }
}
