import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Random;

import static java.nio.file.StandardOpenOption.*;

/** /data holding far more than the machine has memory ("write", then "verify" after a restart). Every 4 KiB page of every file
 *  says which file and page it is and in which round it was written, so a page from the wrong place is noticed. */
public class Big {
    static final int PAGE = 4096, CHUNK = 256, FILES = 4, PAGES = 300 * 256; // 4 files of 300 MiB
    static int failures;

    static void check(String name, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + name);
        if (!ok) failures++;
    }

    static void fill(ByteBuffer b, int at, int file, int page, int round) {
        long v = (long) file << 48 | (long) round << 32 | page;
        for (int i = 0; i < PAGE; i += 8) b.putLong(at + i, v * 0x9E3779B97F4A7C15L + i);
    }
    static boolean is(ByteBuffer b, int at, int file, int page, int round) {
        long v = (long) file << 48 | (long) round << 32 | page;
        for (int i = 0; i < PAGE; i += 8) if (b.getLong(at + i) != v * 0x9E3779B97F4A7C15L + i) return false;
        return true;
    }

    static Path file(int f) { return Path.of("/data/big/f" + f); }

    static void writeAll(int f, int pages, int round) throws IOException {
        var b = ByteBuffer.allocateDirect(CHUNK * PAGE);
        try (var c = FileChannel.open(file(f), CREATE, WRITE)) {
            for (int p = 0; p < pages; p += CHUNK) {
                b.clear();
                int n = Math.min(CHUNK, pages - p);
                for (int i = 0; i < n; i++) fill(b, i * PAGE, f, p + i, round);
                b.limit(n * PAGE);
                while (b.hasRemaining()) c.write(b, (long) p * PAGE + b.position());
            }
            c.force(true);
        }
    }

    /** All of a file, in order. {@code patched}: the pages that have a later round. */
    static boolean readAll(Path path, int f, int pages, int round, int[] patched) throws IOException {
        var b = ByteBuffer.allocateDirect(CHUNK * PAGE);
        try (var c = FileChannel.open(path, READ)) {
            if (c.size() != (long) pages * PAGE) { System.out.println("  size " + c.size() + " of " + path); return false; }
            for (int p = 0; p < pages; p += CHUNK) {
                b.clear();
                int n = Math.min(CHUNK, pages - p);
                b.limit(n * PAGE);
                while (b.hasRemaining()) if (c.read(b, (long) p * PAGE + b.position()) < 0) return false;
                for (int i = 0; i < n; i++) {
                    int want = patched != null && patched[p + i] != 0 ? patched[p + i] : round;
                    if (!is(b, i * PAGE, f, p + i, want)) { System.out.println("  wrong page " + (p + i) + " of " + path); return false; }
                }
            }
        }
        return true;
    }

    /** Which pages of file 0 get rewritten, in which round: the same list in both runs. */
    static int[] patches() {
        int[] p = new int[PAGES];
        var r = new Random(7);
        for (int i = 0; i < 3000; i++) p[r.nextInt(PAGES)] = 9;
        return p;
    }

    public static void main(String[] args) throws Exception {
        long t0 = System.nanoTime();
        var dir = Path.of("/data/big");
        if (args[0].equals("write")) {
            Files.createDirectories(dir);
            System.out.println("  usable " + (dir.toFile().getUsableSpace() >> 20) + " MiB");
            for (int f = 0; f < FILES; f++) writeAll(f, PAGES, 1);
            System.out.printf("  wrote %d MiB in %.1f s%n", FILES * PAGES >> 8, (System.nanoTime() - t0) / 1e9);
            check("1.2 GiB written to /data", true);
            boolean all = true;
            for (int f = 0; f < FILES; f++) all &= readAll(file(f), f, PAGES, 1, null);
            check("all of it reads back", all);
            // random single pages, most of them no longer in memory
            var r = new Random(1);
            var b = ByteBuffer.allocateDirect(PAGE);
            boolean ok = true;
            long t = System.nanoTime();
            for (int i = 0; i < 4000 && ok; i++) {
                int f = r.nextInt(FILES), p = r.nextInt(PAGES);
                try (var c = FileChannel.open(file(f), READ)) { b.clear(); while (b.hasRemaining()) c.read(b, (long) p * PAGE + b.position()); }
                ok = is(b, 0, f, p, 1);
            }
            System.out.printf("  4000 random reads in %.1f s%n", (System.nanoTime() - t) / 1e9);
            check("random reads", ok);
            // rewrite pages, and part of a page, of data that is only on the disk
            int[] patched = patches();
            try (var c = FileChannel.open(file(0), WRITE, READ)) {
                for (int p = 0; p < PAGES; p++) if (patched[p] != 0) { b.clear(); fill(b, 0, 0, p, patched[p]); c.write(b, (long) p * PAGE); }
                var four = ByteBuffer.wrap(new byte[] { 1, 2, 3, 4 });
                c.write(four, 100L * PAGE + 10);
                b.clear(); while (b.hasRemaining()) c.read(b, 100L * PAGE + b.position());
                boolean part = b.get(10) == 1 && b.get(13) == 4;
                b.clear(); fill(b, 0, 0, 100, patched[100] != 0 ? patched[100] : 1); c.write(b, 100L * PAGE);
                check("a few bytes written into a page on the disk", part);
                c.force(true);
            }
            check("rewritten pages", readAll(file(0), 0, PAGES, 1, patched));
            // shorter, then longer again: what was cut off reads as zero
            try (var c = FileChannel.open(file(3), WRITE, READ)) {
                c.truncate(1000L * PAGE + 17);
                c.write(ByteBuffer.wrap(new byte[] { 5 }), 1002L * PAGE);
                b.clear(); while (b.hasRemaining()) c.read(b, 1000L * PAGE + b.position());
                boolean cut = b.get(16) != 0 || b.get(0) != 0;
                for (int i = 17; i < PAGE; i++) cut &= b.get(i) == 0;
                b.clear(); while (b.hasRemaining()) c.read(b, 1001L * PAGE + b.position());
                for (int i = 0; i < PAGE; i++) cut &= b.get(i) == 0;
                check("truncate and extend", cut);
                c.truncate(1000L * PAGE);
                c.force(true);
            }
            // overwriting everything several times fills a half of the disk and moves to the other one
            for (int round = 2; round <= 4; round++) writeAll(1, PAGES, round);
            check("rewritten three times over (the log was compacted)", readAll(file(1), 1, PAGES, 4, null));
            check("untouched file is intact after that", readAll(file(2), 2, PAGES, 1, null));
            // a file without a name stays readable while it is open, also across a compaction
            try (var c = FileChannel.open(file(2), READ)) {
                Files.delete(file(2));
                for (int round = 5; round <= 7; round++) writeAll(1, PAGES, round);
                ok = true;
                for (int p = 0; p < PAGES && ok; p += 97) { b.clear(); while (b.hasRemaining()) c.read(b, (long) p * PAGE + b.position()); ok = is(b, 0, 2, p, 1); }
                check("a deleted file that is still open", ok);
            }
            Files.move(file(1), dir.resolve("renamed"), StandardCopyOption.ATOMIC_MOVE);
        } else {
            check("patched file after the restart", readAll(file(0), 0, PAGES, 1, patches()));
            check("renamed file after the restart", readAll(dir.resolve("renamed"), 1, PAGES, 7, null));
            check("truncated file after the restart", readAll(file(3), 3, 1000, 1, null));
            check("the deleted file is gone", !Files.exists(file(2)));
        }
        System.out.printf("  %.1f s%n", (System.nanoTime() - t0) / 1e9);
        System.out.println("FAILURES: " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }
}
