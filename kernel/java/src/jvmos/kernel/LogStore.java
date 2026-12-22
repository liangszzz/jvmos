package jvmos.kernel;

import jvmos.api.Store;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32;

/**
 * Crash-safe log-structured key-value store on a {@link BlockDev}.
 *
 * <p>The disk is two equal halves. The active half starts with a header sector (magic, generation,
 * first sequence number, CRC) followed by records: each starts on a 512-byte sector, has a CRC and a
 * sequence number, and is padded to whole sectors. A record is written, then the disk is flushed,
 * then the call returns, so acknowledged data never shares a sector with data that is still being
 * written. Mounting replays the active half until the first record that is torn, damaged or out of
 * sequence. When the log is full, compaction writes the live data into the other half, flushes it and
 * only then writes that half's header: until then the old half stays authoritative.
 */
final class LogStore implements Store {
    static final int SEC = 512, REC_HDR = 32, MAX_KEY = 255, MAX_VAL = 16 << 20;
    static final long HDR_MAGIC = 0x314552_4F54534B4AL; // "JVSTORE1"
    static final int REC_MAGIC = 0x4A4B5231, PUT = 1, DEL = 2;

    private static final class Ent { long off; int klen, vlen; Ent(long o, int k, int v) { off = o; klen = k; vlen = v; } }

    private final BlockDev dev;
    private final long region;       // size of one half
    private int active;
    private long gen, nextSeq, tail; // tail: bytes of the active half in use (including the header sector)
    private final TreeMap<String, Ent> index = new TreeMap<>();
    private long live, quota;
    long compactions, replayed, discarded;

    LogStore(BlockDev dev) throws IOException {
        this.dev = dev;
        this.region = (dev.size() / 2) & ~4095L;
        if (region < 16 * SEC) throw new IOException("data disk too small");
        mount();
    }

    void setQuota(long bytes) { quota = bytes; }
    private long base() { return active * region; }

    // ---------------------------------------------------------------- mount
    private long[] readHeader(int half) throws IOException {
        byte[] b = new byte[SEC];
        dev.read(half * region, b, 0, SEC);
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        if (bb.getLong(0) != HDR_MAGIC || bb.getLong(16) != region) return null;
        CRC32 c = new CRC32(); c.update(b, 0, 32);
        if ((int) c.getValue() != bb.getInt(32)) return null;
        return new long[] { bb.getLong(8), bb.getLong(24) }; // generation, first sequence number
    }

    private void writeHeader(int half, long gen, long startSeq) throws IOException {
        byte[] b = new byte[SEC];
        ByteBuffer bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(0, HDR_MAGIC); bb.putLong(8, gen); bb.putLong(16, region); bb.putLong(24, startSeq);
        CRC32 c = new CRC32(); c.update(b, 0, 32);
        bb.putInt(32, (int) c.getValue());
        dev.write(half * region, b, 0, SEC);
    }

    /**
     * Whether nothing seems to live on the disk: the first and last MiB (partition tables, file system superblocks, the
     * backup GPT) and the MiB where the second half starts are all zero.
     */
    static boolean blank(BlockDev dev) throws IOException {
        long size = dev.size() & ~4095L;
        byte[] b = new byte[(int) Math.min(1 << 20, size)];
        for (long off : new long[] { 0, (size / 2) & ~4095L, size - b.length }) {
            int n = (int) Math.min(b.length, size - off);
            dev.read(off, b, 0, n);
            for (int i = 0; i < n; i++) if (b[i] != 0) return false;
        }
        return true;
    }

    private void mount() throws IOException {
        long[] h0 = readHeader(0), h1 = readHeader(1);
        int half;
        if (h0 == null && h1 == null) { // no store yet: only ever create one on an empty disk
            if (!Boolean.getBoolean("jvmos.store.format") && !blank(dev))
                throw new IOException("the data disk holds other data (no jvmos store header, not all zero): refusing to write to it"
                        + " (-Djvmos.store.format=true overwrites it)");
            writeHeader(0, 1, 1); dev.flush();
            half = 0; gen = 1; nextSeq = 1;
        } else if (h1 == null || (h0 != null && h0[0] > h1[0])) { half = 0; gen = h0[0]; nextSeq = h0[1]; }
        else { half = 1; gen = h1[0]; nextSeq = h1[1]; }
        active = half;
        replay();
    }

    private void replay() throws IOException {
        long pos = SEC, end = region;
        byte[] first = new byte[SEC];
        while (pos + SEC <= end) {
            dev.read(base() + pos, first, 0, SEC);
            ByteBuffer h = ByteBuffer.wrap(first).order(ByteOrder.LITTLE_ENDIAN);
            if (h.getInt(0) != REC_MAGIC) break;
            int type = first[4], klen = h.getShort(6) & 0xffff, vlen = h.getInt(8);
            long seq = h.getLong(12);
            int crc = h.getInt(20);
            if ((type != PUT && type != DEL) || klen < 1 || klen > MAX_KEY || vlen < 0 || vlen > MAX_VAL || (type == DEL && vlen != 0)) break;
            if (seq != nextSeq) break;
            long total = recSize(klen, vlen);
            if (pos + total > end) break;
            byte[] rec = new byte[(int) total];
            System.arraycopy(first, 0, rec, 0, SEC);
            if (total > SEC) dev.read(base() + pos + SEC, rec, SEC, (int) total - SEC);
            ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN).putInt(20, 0);
            CRC32 c = new CRC32(); c.update(rec, 0, REC_HDR + klen + vlen);
            if ((int) c.getValue() != crc) break;
            String key = new String(rec, REC_HDR, klen, StandardCharsets.UTF_8);
            if (type == PUT) apply(key, new Ent(base() + pos, klen, vlen)); else apply(key, null);
            pos += total; nextSeq++; replayed++;
        }
        tail = pos;
        // what follows the last valid record may be a torn write: the next append simply overwrites it
    }

    private static long recSize(int klen, int vlen) { return (REC_HDR + klen + (long) vlen + SEC - 1) / SEC * SEC; }

    private void apply(String key, Ent e) {
        Ent old = e == null ? index.remove(key) : index.put(key, e);
        if (old != null) live -= old.klen + old.vlen;
        if (e != null) live += e.klen + e.vlen;
    }

    // ---------------------------------------------------------------- records
    private byte[] encode(int type, byte[] key, byte[] val, long seq) {
        int total = (int) recSize(key.length, val.length);
        byte[] rec = new byte[total];
        ByteBuffer b = ByteBuffer.wrap(rec).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0, REC_MAGIC); rec[4] = (byte) type; b.putShort(6, (short) key.length); b.putInt(8, val.length); b.putLong(12, seq);
        System.arraycopy(key, 0, rec, REC_HDR, key.length);
        System.arraycopy(val, 0, rec, REC_HDR + key.length, val.length);
        CRC32 c = new CRC32(); c.update(rec, 0, REC_HDR + key.length + val.length);
        b.putInt(20, (int) c.getValue());
        return rec;
    }

    private long append(int type, byte[] key, byte[] val) throws IOException {
        long total = recSize(key.length, val.length);
        if (tail + total > region) {
            compact(total);
            if (tail + total > region) throw new IOException("store full");
        }
        byte[] rec = encode(type, key, val, nextSeq);
        long off = base() + tail;
        dev.write(off, rec, 0, rec.length);
        dev.flush();
        tail += total; nextSeq++;
        return off;
    }

    /** Copies the live records into the other half; that half only becomes authoritative when its header is written. */
    private void compact(long needed) throws IOException {
        long liveSize = SEC;
        for (Map.Entry<String, Ent> e : index.entrySet()) liveSize += recSize(e.getValue().klen, e.getValue().vlen);
        if (liveSize + needed > region) return; // compaction would not help
        int target = 1 - active;
        long tbase = target * region;
        dev.write(tbase, new byte[SEC], 0, SEC); // the target's old header must not survive a crash half way
        dev.flush();
        long startSeq = nextSeq, seq = startSeq, pos = SEC;
        Map<String, Long> moved = new LinkedHashMap<>();
        java.io.ByteArrayOutputStream batch = new java.io.ByteArrayOutputStream();
        long batchStart = pos;
        for (Map.Entry<String, Ent> e : index.entrySet()) {
            byte[] key = e.getKey().getBytes(StandardCharsets.UTF_8);
            Ent old = e.getValue();
            byte[] val = readValue(old);
            byte[] rec = encode(PUT, key, val, seq++);
            moved.put(e.getKey(), tbase + pos);
            batch.write(rec, 0, rec.length);
            pos += rec.length;
            if (batch.size() >= (1 << 20)) { dev.write(tbase + batchStart, batch.toByteArray(), 0, batch.size()); batchStart = pos; batch.reset(); }
        }
        if (batch.size() > 0) dev.write(tbase + batchStart, batch.toByteArray(), 0, batch.size());
        dev.flush();
        writeHeader(target, gen + 1, startSeq);
        dev.flush();
        // the new half is now authoritative
        active = target; gen++; tail = pos; nextSeq = seq;
        for (Map.Entry<String, Long> m : moved.entrySet()) index.get(m.getKey()).off = m.getValue();
        compactions++;
    }

    private byte[] readValue(Ent e) throws IOException {
        if (e.vlen == 0) return new byte[0];
        long abs = e.off + REC_HDR + e.klen, start = abs & ~511L, end = (abs + e.vlen + 511) & ~511L;
        byte[] buf = new byte[(int) (end - start)];
        dev.read(start, buf, 0, buf.length);
        return Arrays.copyOfRange(buf, (int) (abs - start), (int) (abs - start) + e.vlen);
    }

    // ---------------------------------------------------------------- Store
    private static byte[] keyBytes(String key) {
        byte[] k = key.getBytes(StandardCharsets.UTF_8);
        if (k.length < 1 || k.length > MAX_KEY) throw new IllegalArgumentException("key must be 1 to " + MAX_KEY + " UTF-8 bytes");
        return k;
    }

    public synchronized byte[] get(String key) throws IOException {
        keyBytes(key);
        Ent e = index.get(key);
        return e == null ? null : readValue(e);
    }

    public synchronized void put(String key, byte[] value) throws IOException {
        byte[] k = keyBytes(key);
        if (value.length > MAX_VAL) throw new IOException("value too large");
        Ent old = index.get(key);
        long after = live - (old == null ? 0 : old.klen + old.vlen) + k.length + value.length;
        if (quota > 0 && after > quota) throw new IOException("store quota exceeded (" + quota + " bytes)");
        long off = append(PUT, k, value);
        apply(key, new Ent(off, k.length, value.length));
    }

    public synchronized boolean delete(String key) throws IOException {
        byte[] k = keyBytes(key);
        if (!index.containsKey(key)) return false;
        append(DEL, k, new byte[0]);
        apply(key, null);
        return true;
    }

    public synchronized List<String> keys(String prefix) {
        List<String> r = new ArrayList<>();
        for (String k : index.tailMap(prefix, true).keySet()) { if (!k.startsWith(prefix)) break; r.add(k); }
        return r;
    }

    public synchronized long liveBytes() { return live; }
    public long capacity() { return region - SEC; }
    synchronized long generation() { return gen; }
    synchronized int count() { return index.size(); }
    synchronized long used() { return tail; }
}
