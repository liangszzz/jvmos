package jvmos.kernel;

import java.lang.foreign.MemorySegment;
import java.lang.invoke.VarHandle;

import static java.lang.foreign.ValueLayout.*;

/**
 * virtio-net driver in Java, for the two ways the device shows up: virtio-mmio (legacy interface; QEMU microvm) and
 * virtio over PCI (the 1.0 "modern" interface; a PC-like machine). The queues are the same, only the registers that set
 * them up and notify the device differ. Runs in ring 0: the rings live at their physical addresses.
 * No offloads are negotiated; frames carry the virtio-net header ({@link #hdr} bytes: 10 legacy, 12 modern).
 */
final class VirtioNet {
    static final int BUF = 2048, QN = 256;
    private static final int MAGIC = 0x000, VERSION = 0x004, DEVICE_ID = 0x008, HOST_FEATURES = 0x010,
            GUEST_FEATURES = 0x020, GUEST_PAGE_SIZE = 0x028, QUEUE_SEL = 0x030, QUEUE_NUM_MAX = 0x034,
            QUEUE_NUM = 0x038, QUEUE_ALIGN = 0x03c, QUEUE_PFN = 0x040, QUEUE_NOTIFY = 0x050,
            INT_STATUS = 0x060, INT_ACK = 0x064, STATUS = 0x070, CONFIG = 0x100;
    private static final short F_NEXT = 1, F_WRITE = 2;

    private final MemorySegment regs;   // virtio-mmio registers, or null on PCI
    private MemorySegment common, devCfg; // PCI: common configuration, device configuration
    private final MemorySegment[] notifyAddr = new MemorySegment[2]; // PCI: where to write to notify each queue
    final int devIndex;
    final int hdr;                      // size of the virtio-net header in front of every frame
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

    /** virtio-mmio device at {@code base}. */
    VirtioNet(long base, int devIndex) {
        this.devIndex = devIndex;
        regs = Sys.mmio(base, 0x200);
        if (r(MAGIC) != 0x74726976 || r(DEVICE_ID) != 1) throw new IllegalStateException("not a virtio-net device at " + Long.toHexString(base));
        if (r(VERSION) != 1) throw new IllegalStateException("only the legacy virtio-mmio interface is implemented");
        hdr = 10;
        w(STATUS, 0);
        w(STATUS, 1 | 2); // ACKNOWLEDGE | DRIVER
        int features = r(HOST_FEATURES);
        eventIdx = (features & (1 << 29)) != 0 && !Boolean.getBoolean("jvmos.noEventIdx");
        w(GUEST_FEATURES, features & ((1 << 5) | (eventIdx ? 1 << 29 : 0))); // MAC (+ EVENT_IDX)
        w(GUEST_PAGE_SIZE, 4096);
        for (int i = 0; i < 6; i++) mac[i] = regs.get(JAVA_BYTE, (long) CONFIG + i);
        rx = setupQueue(0); tx = setupQueue(1);
        rxBufs = Sys.dmaAlloc((long) QN * BUF);
        txBufs = Sys.dmaAlloc((long) QN * BUF);
        fillRx();
        w(STATUS, 1 | 2 | 4); // DRIVER_OK
        notifyQueue(0);
    }

    /** virtio-net on PCI, or null if there is none. */
    static VirtioNet pci() {
        for (Pci.Dev d : Pci.scan())
            if (d.vendor == 0x1af4 && (d.device == 0x1041 || d.device == 0x1000) && d.cls == 0x020000) return new VirtioNet(d);
        return null;
    }

    private VirtioNet(Pci.Dev d) {
        regs = null;
        Pci.enable(d);
        MemorySegment notifyBase = null;
        int multiplier = 0;
        // the virtio structures are described by vendor capabilities: which BAR, where in it, how long
        int p = (Pci.rd(d, 4) & 0x00100000) == 0 ? 0 : Pci.rd(d, 0x34) & 0xfc;
        for (int guard = 0; p != 0 && guard < 48; guard++) {
            int h = Pci.rd(d, p);
            if ((h & 0xff) == 0x09) {
                int type = h >>> 24, bar = Pci.rd(d, p + 4) & 0xff;
                long off = Pci.rd(d, p + 8) & 0xffffffffL, len = Pci.rd(d, p + 12) & 0xffffffffL;
                if (bar < 6 && d.bar[bar] != 0 && off + len <= d.barSize[bar] && type >= 1 && type <= 4) {
                    MemorySegment m = Sys.mmio(d.bar[bar] + off, len);
                    if (type == 1 && common == null) common = m;
                    else if (type == 2 && notifyBase == null) { notifyBase = m; multiplier = Pci.rd(d, p + 16); }
                    else if (type == 4 && devCfg == null) devCfg = m;
                }
            }
            p = (h >>> 8) & 0xfc;
        }
        if (common == null || notifyBase == null || devCfg == null) throw new IllegalStateException("virtio-net " + d + ": no 1.0 interface");
        status(0);
        while (common.get(JAVA_BYTE, 20) != 0) Thread.onSpinWait(); // reset done
        status(1 | 2);
        common.set(JAVA_INT, 0, 0); VarHandle.fullFence();
        int lo = common.get(JAVA_INT, 4);
        common.set(JAVA_INT, 0, 1); VarHandle.fullFence();
        int high = common.get(JAVA_INT, 4);
        if ((high & 1) == 0) throw new IllegalStateException("virtio-net: VERSION_1 not offered");
        eventIdx = (lo & (1 << 29)) != 0 && !Boolean.getBoolean("jvmos.noEventIdx");
        common.set(JAVA_INT, 8, 0); VarHandle.fullFence();
        common.set(JAVA_INT, 12, lo & ((1 << 5) | (eventIdx ? 1 << 29 : 0)));
        common.set(JAVA_INT, 8, 1); VarHandle.fullFence();
        common.set(JAVA_INT, 12, high & 3); // VERSION_1, and ACCESS_PLATFORM where the machine insists on it
        status(1 | 2 | 8);           // FEATURES_OK
        if ((common.get(JAVA_BYTE, 20) & 8) == 0) throw new IllegalStateException("virtio-net: features refused");
        hdr = 12;
        for (int i = 0; i < 6; i++) mac[i] = devCfg.get(JAVA_BYTE, i);
        devIndex = Pci.msix(d); // MSI-X table entry 0: the receive queue
        if (devIndex < 0) throw new IllegalStateException("virtio-net: no MSI-X");
        rx = new Ring(QN); tx = new Ring(QN);
        Ring[] rings = { rx, tx };
        for (int q = 0; q < 2; q++) {
            common.set(JAVA_SHORT, 22, (short) q); VarHandle.fullFence();
            if ((common.get(JAVA_SHORT, 24) & 0xffff) < QN) throw new IllegalStateException("virtio-net: queue " + q + " too small");
            common.set(JAVA_SHORT, 24, (short) QN);
            common.set(JAVA_SHORT, 26, (short) (q == 0 ? 0 : 0xffff)); // transmit completions need no interrupt
            if (q == 0 && common.get(JAVA_SHORT, 26) != 0) throw new IllegalStateException("virtio-net: no interrupt vector");
            long a = rings[q].mem.address();
            long[] addr = { a + rings[q].desc, a + rings[q].avail, a + rings[q].used };
            for (int i = 0; i < 3; i++) {
                common.set(JAVA_INT, 32 + 8L * i, (int) addr[i]);
                common.set(JAVA_INT, 36 + 8L * i, (int) (addr[i] >>> 32));
            }
            long noff = (long) (common.get(JAVA_SHORT, 30) & 0xffff) * multiplier;
            notifyAddr[q] = notifyBase.asSlice(noff, 2);
            common.set(JAVA_SHORT, 28, (short) 1); // queue_enable
        }
        rxBufs = Sys.dmaAlloc((long) QN * BUF);
        txBufs = Sys.dmaAlloc((long) QN * BUF);
        fillRx();
        status(1 | 2 | 8 | 4); // DRIVER_OK
        notifyQueue(0);
        description = d.toString();
    }

    String description; // PCI: which function

    private void status(int v) { common.set(JAVA_BYTE, 20, (byte) v); VarHandle.fullFence(); }

    private void fillRx() {
        for (int i = 0; i < QN; i++) { rx.setDesc(i, rxBufs.address() + (long) i * BUF, BUF, F_WRITE); rx.push(i); }
        rx.publish();
        rx.kickedIdx = rx.availIdx;
        tx.suppressInterrupts(true); // completions are reclaimed lazily
        tx.setUsedEvent((short) (QN / 2)); // (with EVENT_IDX the flag is ignored: ask rarely)
    }

    private void notifyQueue(int q) {
        if (regs != null) w(QUEUE_NOTIFY, q);
        else Sys.SHORT.setVolatile(notifyAddr[q], 0L, (short) q);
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
        if (regs == null) return; // MSI-X: nothing to acknowledge
        int s = r(INT_STATUS);
        if (s != 0) w(INT_ACK, s);
    }

    /** Acknowledge without reading the status first: one MMIO exit instead of two. */
    void ackAll() { if (regs != null) w(INT_ACK, 3); }

    interface FrameSink { void frame(MemorySegment buf, int off, int len); }

    /** Deliver all received frames; returns how many. Buffers are recycled immediately. */
    int pollRx(FrameSink sink) {
        int n = 0;
        short used = rx.usedIdx();
        while (rx.lastUsed != used) {
            int id = rx.usedId(rx.lastUsed), len = rx.usedLen(rx.lastUsed);
            rx.lastUsed++;
            if (len > hdr) sink.frame(rxBufs, id * BUF + hdr, len - hdr);
            rx.push(id);
            n++;
            if (rx.lastUsed == used) used = rx.usedIdx();
        }
        if (n > 0) {
            rx.publish();
            rxFrames += n;
            if (rx.needKick(eventIdx)) { notifyQueue(0); notifies++; }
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
        txBufs.asSlice(off, hdr).fill((byte) 0);
        MemorySegment.copy(MemorySegment.ofArray(frame), 0, txBufs, off + hdr, len);
        tx.setDesc(slot, txBufs.address() + off, hdr + len, (short) 0);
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
        if (tx.needKick(eventIdx)) { notifyQueue(1); notifies++; }
    }
}
