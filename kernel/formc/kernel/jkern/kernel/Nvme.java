package jkern.kernel;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.VarHandle;
import java.util.concurrent.locks.LockSupport;

import static java.lang.foreign.ValueLayout.*;

/**
 * NVMe driver in Java (NVM Express 1.x, PCIe): one admin queue and one I/O queue pair, one command in flight, PRP data transfer.
 * Completion by MSI-X (vector 0 of the controller, allocated from the platform) or, when the device has no MSI-X, by polling.
 * Controller memory (queues, data buffer) is platform DMA memory whose address is also its physical address.
 *
 * Not implemented: queue depth above 1, multiple I/O queues, namespaces other than 1, controller reset after a timeout
 * (the error is reported and the next command may fail too), power management, SGL.
 */
final class Nvme implements BlockDev {
    private static final int CAP = 0x00, CC = 0x14, CSTS = 0x1c, AQA = 0x24, ASQ = 0x28, ACQ = 0x30, DOORBELL = 0x1000;
    private static final int QD = 64, ADMIN_QD = 16, MAXIO = 256 * 1024, SQE = 64, CQE = 16;

    private static final boolean TRACE = Boolean.getBoolean("jkern.nvme.trace");
    private final Pci.Dev pci;
    private final MemorySegment regs;
    private final int dstrd; // doorbell stride shift
    private final int irqDev; // platform device index of the MSI-X vector, or -1 (polling)
    private final MemorySegment asq, acq, isq, icq, data, prpList, ident;
    private int asqTail, acqHead, acqPhase = 1, isqTail, icqHead, icqPhase = 1, cid = 1;
    private final long timeoutNs;
    private long nsBlocks;
    private int lbs = 512, mdtsBytes = MAXIO;
    private boolean volatileCache;
    final String model;
    long requests, bytes;

    /** The {@code skip}-th NVMe controller that the platform layer does not use for the root file system, or null. */
    static Nvme open(int skip) throws IOException {
        long root = Sys.rootDisk();
        for (Pci.Dev d : Pci.scan())
            if (d.cls == 0x010802 && ((d.bus << 8) | (d.dev << 3) | d.fn) != root && skip-- == 0) return new Nvme(d);
        return null;
    }

    Nvme(Pci.Dev d) throws IOException {
        pci = d;
        Pci.enable(d);
        if (d.bar[0] == 0) throw new IOException("NVMe " + d + " has no memory BAR 0");
        regs = Sys.mmio(d.bar[0], Math.max(0x2000, d.barSize[0]));
        long cap = r64(CAP);
        int mqes = (int) (cap & 0xffff) + 1;
        dstrd = (int) ((cap >> 32) & 0xf);
        timeoutNs = Math.max(2, ((cap >> 24) & 0xff) / 2 + 1) * 1_000_000_000L; // CAP.TO is in 500 ms units
        if (((cap >> 48) & 0xf) != 0) throw new IOException("NVMe: 4 KiB pages not supported by the controller");
        if (mqes < ADMIN_QD) throw new IOException("NVMe: queue size " + mqes + " too small");

        w32(CC, 0); // disable, wait for RDY=0
        waitReady(false);
        asq = Sys.dmaAlloc(4096); acq = Sys.dmaAlloc(4096); isq = Sys.dmaAlloc(4096); icq = Sys.dmaAlloc(4096);
        data = Sys.dmaAlloc(MAXIO); prpList = Sys.dmaAlloc(4096); ident = Sys.dmaAlloc(4096);
        w32(AQA, ((ADMIN_QD - 1) << 16) | (ADMIN_QD - 1));
        w64(ASQ, asq.address()); w64(ACQ, acq.address());
        w32(CC, 1 | (6 << 16) | (4 << 20)); // enable: 4 KiB pages, NVM command set, 64-byte SQE, 16-byte CQE
        waitReady(true);

        irqDev = Pci.msix(d);
        admin(0x09, 0, 0, 0, 0x07, 0, 0); // Set Features: number of queues (1 + 1), CDW11 = 0 means one of each
        // Identify controller
        adminIdentify(1, 0);
        model = new String(ident.asSlice(24, 40).toArray(JAVA_BYTE), java.nio.charset.StandardCharsets.US_ASCII).trim();
        int mdts = ident.get(JAVA_BYTE, 77) & 0xff;
        if (mdts != 0) mdtsBytes = (int) Math.min(MAXIO, 4096L << mdts);
        volatileCache = (ident.get(JAVA_BYTE, 525) & 1) != 0;
        // Create the I/O completion queue (interrupt vector 0 when MSI-X is in use), then the submission queue
        admin(0x05, 0, icq.address(), 0, ((QD - 1) << 16) | 1, (0 << 16) | (irqDev >= 0 ? 2 : 0) | 1, 0);
        admin(0x01, 0, isq.address(), 0, ((QD - 1) << 16) | 1, (1 << 16) | 1, 0);
        // Identify namespace 1
        adminIdentify(0, 1);
        nsBlocks = ident.get(JAVA_LONG, 0);
        int flbas = ident.get(JAVA_BYTE, 26) & 0xf;
        lbs = 1 << ((ident.get(JAVA_INT, 128 + 4 * flbas) >>> 16) & 0xff);
        if (nsBlocks == 0) throw new IOException("NVMe: namespace 1 is empty or missing");
        if (lbs != 512 && lbs != 4096) throw new IOException("NVMe: unsupported logical block size " + lbs);
    }

    public String describe() {
        return String.format("nvme %s \"%s\", %d-byte blocks, volatile cache %b, max transfer %d KiB, %s", pci, model, lbs, volatileCache, mdtsBytes >> 10,
                irqDev >= 0 ? "MSI-X" : "polled");
    }

    // ------------------------------------------------------------------ registers
    private int r32(int off) { return (int) Sys.INT.getVolatile(regs, (long) off); }
    private void w32(int off, int v) { Sys.INT.setVolatile(regs, (long) off, v); }
    private long r64(int off) { return (r32(off) & 0xffffffffL) | ((long) r32(off + 4) << 32); }
    private void w64(int off, long v) { w32(off, (int) v); w32(off + 4, (int) (v >>> 32)); }

    private void waitReady(boolean ready) throws IOException {
        long end = System.nanoTime() + timeoutNs;
        while (((r32(CSTS) & 1) != 0) != ready) {
            if ((r32(CSTS) & 2) != 0) throw new IOException("NVMe: controller fatal status");
            if (System.nanoTime() > end) throw new IOException("NVMe: controller did not become " + (ready ? "ready" : "idle"));
            LockSupport.parkNanos(100_000);
        }
    }

    private void doorbell(int qid, boolean cq, int v) { w32(DOORBELL + (((2 * qid) + (cq ? 1 : 0)) << (2 + dstrd)), v); }

    // ------------------------------------------------------------------ commands
    private void fill(MemorySegment sq, int tail, int opcode, int nsid, long prp1, long prp2, int d10, int d11, int d12) {
        long o = (long) tail * SQE;
        sq.asSlice(o, SQE).fill((byte) 0);
        sq.set(JAVA_INT, o, opcode | (cid << 16));
        sq.set(JAVA_INT, o + 4, nsid);
        sq.set(JAVA_LONG, o + 24, prp1); sq.set(JAVA_LONG, o + 32, prp2);
        sq.set(JAVA_INT, o + 40, d10); sq.set(JAVA_INT, o + 44, d11); sq.set(JAVA_INT, o + 48, d12);
    }

    /** Admin command; returns completion dword 0. */
    private synchronized int admin(int opcode, int nsid, long prp1, long prp2, int d10, int d11, int d12) throws IOException {
        fill(asq, asqTail, opcode, nsid, prp1, prp2, d10, d11, d12); cid++;
        asqTail = (asqTail + 1) % ADMIN_QD;
        VarHandle.releaseFence();
        doorbell(0, false, asqTail);
        long end = System.nanoTime() + 10_000_000_000L;
        for (;;) {
            int dw3 = (int) Sys.INT.getVolatile(acq, (long) acqHead * CQE + 12);
            if (((dw3 >>> 16) & 1) == acqPhase) {
                int dw0 = acq.get(JAVA_INT, (long) acqHead * CQE);
                acqHead = (acqHead + 1) % ADMIN_QD;
                if (acqHead == 0) acqPhase ^= 1;
                doorbell(0, true, acqHead);
                int status = dw3 >>> 17;
                if (status != 0) throw new IOException(String.format("NVMe admin command %#x failed, status %#x", opcode, status));
                return dw0;
            }
            if (System.nanoTime() > end) throw new IOException(String.format("NVMe admin command %#x timed out", opcode));
            LockSupport.parkNanos(20_000); // admin commands happen only while the driver starts: polling is fine
        }
    }

    private void adminIdentify(int cns, int nsid) throws IOException {
        admin(0x06, nsid, ident.address(), 0, cns, 0, 0);
    }

    // ------------------------------------------------------------------ I/O
    public long size() { return nsBlocks * lbs; }

    public synchronized void read(long off, byte[] b, int bo, int len) throws IOException { transfer(false, off, b, bo, len); }
    public synchronized void write(long off, byte[] b, int bo, int len) throws IOException { transfer(true, off, b, bo, len); }

    public synchronized void flush() throws IOException {
        if (volatileCache) io(0x00, 0, 0, 0);
    }

    private void transfer(boolean write, long off, byte[] b, int bo, int len) throws IOException {
        if ((off & 511) != 0 || (len & 511) != 0 || off < 0 || off + len > size()) throw new IOException("bad disk access " + off + "+" + len);
        int chunk = Math.min(MAXIO, mdtsBytes) - 2 * lbs;
        for (int done = 0; done < len; ) {
            long o = off + done;
            int n = Math.min(chunk, len - done);
            long a = o & -(long) lbs, z = (o + n + lbs - 1) & -(long) lbs; // the blocks covering [o, o+n)
            int span = (int) (z - a);
            boolean partial = a != o || z != o + n;
            if (!write || partial) io(0x02, a / lbs, span / lbs, span); // read (for a write of part of a block: the rest of it)
            if (write) {
                MemorySegment.copy(b, bo + done, data, JAVA_BYTE, o - a, n);
                io(0x01, a / lbs, span / lbs, span);
            } else {
                MemorySegment.copy(data, JAVA_BYTE, o - a, b, bo + done, n);
            }
            done += n;
        }
    }

    /** One I/O command on the data buffer: opcode 1 write, 2 read, 0 flush. */
    private void io(int opcode, long lba, int blocks, int nbytes) throws IOException {
        long prp1 = 0, prp2 = 0;
        if (nbytes > 0) {
            long a = data.address();
            prp1 = a;
            int pages = (nbytes + 4095) / 4096;
            if (pages == 2) prp2 = a + 4096;
            else if (pages > 2) {
                for (int i = 1; i < pages; i++) prpList.set(JAVA_LONG, 8L * (i - 1), a + 4096L * i);
                prp2 = prpList.address();
            }
        }
        int mycid = cid++ & 0xffff;
        long o = (long) isqTail * SQE;
        isq.asSlice(o, SQE).fill((byte) 0);
        isq.set(JAVA_INT, o, opcode | (mycid << 16));
        isq.set(JAVA_INT, o + 4, 1);
        isq.set(JAVA_LONG, o + 24, prp1); isq.set(JAVA_LONG, o + 32, prp2);
        if (opcode != 0) { isq.set(JAVA_INT, o + 40, (int) lba); isq.set(JAVA_INT, o + 44, (int) (lba >>> 32)); isq.set(JAVA_INT, o + 48, blocks - 1); }
        isqTail = (isqTail + 1) % QD;
        VarHandle.releaseFence();
        doorbell(1, false, isqTail);
        long t0 = System.nanoTime(), end = t0 + 30_000_000_000L;
        int rounds = 0;
        for (;;) {
            if (completed(mycid)) break;
            if (irqDev >= 0) {
                long seen = Sys.irqWait(irqDev, 0, 0);
                if (completed(mycid)) break; // completed between the check and the read of the interrupt count
                if (System.nanoTime() > end) throw new IOException("NVMe I/O timed out");
                Sys.irqWait(irqDev, seen, 5_000_000L); rounds++;
            } else {
                if (System.nanoTime() > end) throw new IOException("NVMe I/O timed out");
                LockSupport.parkNanos(10_000);
            }
        }
        requests++; bytes += nbytes;
        long took = System.nanoTime() - t0;
        if (TRACE && took > 2_000_000L) Kernel.log(String.format("nvme: command %#x took %.1f ms (%d waits) on %s", opcode, took / 1e6, rounds, Thread.currentThread().getName()));
        if (lastStatus != 0) throw new IOException(String.format("NVMe I/O command %#x failed, status %#x", opcode, lastStatus));
    }

    private int lastStatus;

    /** Has the I/O command {@code mycid} completed? Consumes its completion entry. */
    private boolean completed(int mycid) {
        long o = (long) icqHead * CQE;
        int dw3 = (int) Sys.INT.getVolatile(icq, o + 12);
        if (((dw3 >>> 16) & 1) != icqPhase) return false;
        VarHandle.acquireFence();
        if ((dw3 & 0xffff) != mycid) throw new IllegalStateException("NVMe: completion for command " + (dw3 & 0xffff) + ", expected " + mycid);
        lastStatus = dw3 >>> 17;
        icqHead = (icqHead + 1) % QD;
        if (icqHead == 0) icqPhase ^= 1;
        doorbell(1, true, icqHead);
        return true;
    }

    /**
     * Destructive self test (-Djkern.nvme.selftest=true, only on a scratch disk): random writes of 512 bytes up to 1.5 MiB at
     * random 512-byte offsets in a 16 MiB region checked against an in-memory copy, with read-backs along the way.
     * Covers PRP lists, splitting at the transfer limit and (with 4 KiB blocks) read-modify-write of partial blocks.
     */
    String selfTest() throws IOException {
        final int region = 16 << 20;
        long base = 1 << 20;
        if (base + region > size()) return "disk too small for the self test";
        byte[] shadow = new byte[region], tmp = new byte[2 << 20];
        java.util.Random rnd = new java.util.Random(1234);
        long t0 = System.nanoTime(), moved = 0;
        write(base, shadow, 0, region); // zeros
        int ops = 600;
        for (int i = 0; i < ops; i++) {
            int[] sizes = { 512, 1024, 3584, 4096, 4608, 8192, 12288, 65536, 131072, 262144 - 512, 262144, 262144 + 512, 1 << 20, (1 << 20) + 1536 };
            int len = rnd.nextInt(3) == 0 ? 512 * (1 + rnd.nextInt(2048)) : sizes[rnd.nextInt(sizes.length)];
            int off = 512 * rnd.nextInt((region - len) / 512 + 1);
            rnd.nextBytes(tmp);
            write(base + off, tmp, 0, len);
            System.arraycopy(tmp, 0, shadow, off, len);
            moved += len;
            if (i % 7 == 0) {
                int rl = 512 * (1 + rnd.nextInt(1500)), ro = 512 * rnd.nextInt((region - rl) / 512 + 1);
                read(base + ro, tmp, 0, rl);
                moved += rl;
                for (int k = 0; k < rl; k++)
                    if (tmp[k] != shadow[ro + k]) return String.format("MISMATCH after op %d: read %d+%d differs at byte %d", i, ro, rl, k);
            }
        }
        flush();
        byte[] all = new byte[region];
        read(base, all, 0, region);
        for (int k = 0; k < region; k++) if (all[k] != shadow[k]) return "MISMATCH in the final comparison at byte " + k;
        double s = (System.nanoTime() - t0) / 1e9;
        long i0 = irqDev >= 0 ? Sys.irqWait(irqDev, 0, 0) : 0, t1 = System.nanoTime();
        for (int i = 0; i < 200; i++) read(base, tmp, 0, 4096);
        long lat = (System.nanoTime() - t1) / 200 / 1000, irqs = (irqDev >= 0 ? Sys.irqWait(irqDev, 0, 0) : 0) - i0;
        String ltxt = String.format("; 200 sequential 4 KiB reads: %d us each, %d interrupts", lat, irqs);
        return String.format("ok: %d operations, %.0f MiB moved in %.2f s (%.0f MiB/s), %d commands%s", ops, moved / 1048576.0, s, moved / 1048576.0 / s, requests, ltxt);
    }
}
