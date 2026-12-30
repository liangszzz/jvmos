package jvmos.kernel;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * PCI(e) enumeration through ECAM (memory-mapped configuration space), in Java, in ring 0.
 * The ECAM base is {@code -Djvmos.pci.ecam} (default 0xe0000000, QEMU microvm with {@code acpi=on,pcie=on}); on real hardware
 * it comes from the ACPI MCFG table (not parsed yet). Without firmware nobody has assigned the BARs, so this class does it from the
 * host bridge's memory window ({@code -Djvmos.pci.mmio=0xc0000000:0xe0000000}); BARs that are already assigned are left alone.
 * Buses behind bridges are found through the bridges' bus numbers. Bridges are not configured here: they, and the BARs
 * behind them, come from the firmware.
 */
final class Pci {
    static final class Dev {
        final int bus, dev, fn;
        final int vendor, device, cls; // cls = class code << 8 | prog-if
        final long[] bar = new long[6]; // assigned base addresses (memory BARs)
        final long[] barSize = new long[6];
        Dev up; // the bridge above, or null
        Dev(int b, int d, int f, int id, int cls) { bus = b; dev = d; fn = f; vendor = id & 0xffff; device = id >>> 16; this.cls = cls; }
        public String toString() { return String.format("%02x:%02x.%d %04x:%04x class %06x", bus, dev, fn, vendor, device, cls); }
    }

    private static final long ECAM = System.getProperty("jvmos.pci.ecam") != null ? parse(System.getProperty("jvmos.pci.ecam")) : Sys.ecam();
    private static final int BUSES = Integer.getInteger("jvmos.pci.buses", Sys.pciBuses());
    private static long mmioNext, mmioEnd;
    private static MemorySegment ecam;

    private static long parse(String s) { return s.startsWith("0x") ? Long.parseUnsignedLong(s.substring(2), 16) : Long.parseLong(s); }

    private static MemorySegment ecam() {
        if (ecam == null) {
            String[] w = System.getProperty("jvmos.pci.mmio", "0xc0000000:0xe0000000").split(":");
            mmioNext = parse(w[0]); mmioEnd = parse(w[1]);
            ecam = Sys.mmio(Sys.mmioMap(ECAM, (long) BUSES << 20), (long) BUSES << 20);
        }
        return ecam;
    }

    static int cfgRead(int b, int d, int f, int off) { return (int) Sys.INT.getVolatile(ecam(), (long) ((b << 20) | (d << 15) | (f << 12) | off)); }
    static void cfgWrite(int b, int d, int f, int off, int v) { Sys.INT.setVolatile(ecam(), (long) ((b << 20) | (d << 15) | (f << 12) | off), v); }
    static int rd(Dev x, int off) { return cfgRead(x.bus, x.dev, x.fn, off); }
    static void wr(Dev x, int off, int v) { cfgWrite(x.bus, x.dev, x.fn, off, v); }

    /** All functions, bus 0 and what is behind its bridges. */
    static List<Dev> scan() {
        List<Dev> r = new ArrayList<>();
        scanBus(0, null, r);
        return r;
    }

    private static void scanBus(int b, Dev bridge, List<Dev> r) {
        for (int d = 0; d < 32; d++) {
            int id = cfgRead(b, d, 0, 0);
            if ((id & 0xffff) == 0xffff || id == 0) continue;
            int hdr = (cfgRead(b, d, 0, 0x0c) >>> 16) & 0xff;
            for (int f = 0; f < ((hdr & 0x80) != 0 ? 8 : 1); f++) {
                int fid = cfgRead(b, d, f, 0);
                if ((fid & 0xffff) == 0xffff) continue;
                Dev x = new Dev(b, d, f, fid, cfgRead(b, d, f, 8) >>> 8);
                x.up = bridge;
                r.add(x);
                if (((cfgRead(b, d, f, 0x0c) >>> 16) & 0x7f) == 1) { // PCI-PCI bridge
                    int secondary = (cfgRead(b, d, f, 0x18) >>> 8) & 0xff;
                    if (secondary > b && secondary < BUSES) scanBus(secondary, x, r);
                }
            }
        }
    }

    /** The {@code skip}-th function of class code {@code cls} (e.g. 0x010802: NVM Express), or null. */
    static Dev find(int cls, int skip) {
        for (Dev d : scan()) if (d.cls == cls && skip-- == 0) return d;
        return null;
    }

    /** Size and (if nobody did) assign the memory BARs; enable memory decoding and bus mastering. */
    static void enable(Dev x) {
        int cmd = rd(x, 4) & 0xffff;
        wr(x, 4, cmd & ~7); // decoding off while the BARs are probed
        for (int i = 0; i < 6; i++) {
            int off = 0x10 + 4 * i, old = rd(x, off);
            if ((old & 1) != 0) continue; // I/O BAR: not used
            boolean is64 = ((old >> 1) & 3) == 2;
            wr(x, off, -1);
            long mask = rd(x, off) & 0xfffffff0L;
            long hi = 0xffffffffL;
            if (is64) { int oh = rd(x, off + 4); wr(x, off + 4, -1); hi = rd(x, off + 4) & 0xffffffffL; wr(x, off + 4, oh); }
            long m = is64 ? (hi << 32) | mask : (0xffffffff00000000L | mask);
            long size = mask == 0 && (!is64 || hi == 0) ? 0 : -m;
            if (size == 0) { wr(x, off, old); if (is64) i++; continue; }
            long cur = (old & 0xfffffff0L) | (is64 ? (rd(x, off + 4) & 0xffffffffL) << 32 : 0);
            if (cur == 0 && x.bus != 0) { if (is64) i++; continue; } // behind a bridge only the firmware can have made room
            if (cur == 0) {
                mmioNext = (mmioNext + size - 1) & -size;
                if (mmioNext + size > mmioEnd) throw new IllegalStateException("PCI memory window exhausted");
                cur = mmioNext; mmioNext += size;
            }
            wr(x, off, (int) cur | (old & 0xf));
            if (is64) wr(x, off + 4, (int) (cur >>> 32));
            x.bar[i] = Sys.mmioMap(cur, size); x.barSize[i] = size;
            if (is64) i++;
        }
        wr(x, 4, (cmd | 6 | (1 << 10)) & 0xffff); // memory space, bus master, INTx off (MSI-X is used)
        for (Dev u = x.up; u != null; u = u.up) wr(u, 4, (rd(u, 4) & 0xffff) | 6); // DMA and MSIs have to get through
    }

    /** Offset of capability {@code id} in x's configuration space, or 0. */
    static int findCap(Dev x, int id) {
        if ((rd(x, 4) & 0x00100000) == 0) return 0; // status bit 4: capability list
        int p = rd(x, 0x34) & 0xfc;
        for (int guard = 0; p != 0 && guard < 48; guard++) {
            int h = rd(x, p);
            if ((h & 0xff) == id) return p;
            p = (h >>> 8) & 0xfc;
        }
        return 0;
    }

    /**
     * Route MSI-X table entry 0 to a fresh interrupt vector of the platform and enable MSI-X.
     * Returns the platform device index to wait on with {@link Sys#irqWait}, or -1 if the device has no MSI-X.
     */
    static int msix(Dev x) {
        int cap = findCap(x, 0x11);
        if (cap == 0) return -1;
        int hdr = rd(x, cap), mc = hdr >>> 16;
        int tab = rd(x, cap + 4), bir = tab & 7;
        long tabOff = tab & ~7L;
        if (x.bar[bir] == 0) return -1;
        long[] m = Sys.msiAlloc(x.bus << 8 | x.dev << 3 | x.fn);
        if (m == null) return -1;
        MemorySegment t = Sys.mmio(x.bar[bir] + tabOff, 16L * ((mc & 0x7ff) + 1));
        wr(x, cap, (hdr & 0xffff) | ((mc | 0x8000 | 0x4000) << 16)); // enable, function masked while the table is written
        Sys.INT.setVolatile(t, 0L, (int) m[1]); Sys.INT.setVolatile(t, 4L, (int) (m[1] >>> 32));
        Sys.INT.setVolatile(t, 8L, (int) m[2]); Sys.INT.setVolatile(t, 12L, 0); // vector 0 unmasked
        wr(x, cap, (hdr & 0xffff) | (((mc | 0x8000) & ~0x4000) << 16));
        return (int) m[0];
    }
}
