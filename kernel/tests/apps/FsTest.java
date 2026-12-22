import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.*;

/** Exercises the platform file layer from Java: the read-only root (digest compared with the host),
 *  /tmp, /dev and the error codes. Prints "ok"/"FAIL" lines and a final FAILURES count. */
public class FsTest {
    static int fails;
    static void check(boolean c, String what) { System.out.println((c ? "  ok   " : "  FAIL ") + what); if (!c) fails++; }
    static String hex(byte[] b) { StringBuilder s = new StringBuilder(); for (byte x : b) s.append(String.format("%02x", x)); return s.toString(); }
    static String sha(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(p)) { byte[] b = new byte[65536]; int n; while ((n = in.read(b)) > 0) md.update(b, 0, n); }
        return hex(md.digest());
    }

    public static void main(String[] a) throws Exception {
        // ---- the root image: same digest as the host computes over the staged tree ----
        long t0 = System.nanoTime();
        MessageDigest all = MessageDigest.getInstance("SHA-256");
        long files = 0, bytes = 0, links = 0, dirs = 0;
        List<String> tops = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(Path.of("/"))) {
            for (Path p : ds) { String n = p.getFileName().toString(); if (!Set.of("tmp", "dev", "proc", "sys", "data", "lost+found").contains(n)) tops.add("/" + n); }
        }
        Collections.sort(tops);
        TreeMap<String, String> entries = new TreeMap<>();
        for (String top : tops) {
            try (Stream<Path> w = Files.walk(Path.of(top))) {
                for (Path p : (Iterable<Path>) w::iterator) {
                    if (Files.isSymbolicLink(p)) { entries.put(p.toString(), "L " + Files.readSymbolicLink(p)); links++; }
                    else if (Files.isDirectory(p)) { entries.put(p.toString(), "D"); dirs++; }
                    else { entries.put(p.toString(), "F " + Files.size(p) + " " + sha(p)); files++; bytes += Files.size(p); }
                }
            }
        }
        for (var e : entries.entrySet()) all.update((e.getKey() + "\0" + e.getValue() + "\n").getBytes());
        double secs = (System.nanoTime() - t0) / 1e9;
        System.out.println("TREE files=" + files + " dirs=" + dirs + " links=" + links + " bytes=" + bytes + " digest=" + hex(all.digest()));
        System.out.printf("tree walk and hash: %.1f s, %.1f MiB/s%n", secs, bytes / 1048576.0 / secs);

        // ---- /tmp ----
        Path d = Path.of("/tmp/fst"); Files.createDirectories(d);
        byte[] pat = new byte[1 << 20]; for (int i = 0; i < pat.length; i++) pat[i] = (byte) (i * 31 + 7);
        Path big = d.resolve("big");
        try (OutputStream o = Files.newOutputStream(big)) { for (int i = 0; i < 40; i++) o.write(pat); }
        check(Files.size(big) == 40L << 20, "write 40 MiB to /tmp, size correct");
        boolean same = true;
        try (InputStream in = Files.newInputStream(big)) { byte[] b = new byte[pat.length]; for (int i = 0; i < 40 && same; i++) { in.readNBytes(b, 0, b.length); same = Arrays.equals(b, pat); } }
        check(same, "read it back, content intact");
        try (RandomAccessFile r = new RandomAccessFile(d.resolve("ra").toFile(), "rw")) {
            r.seek(10_000_000); r.writeInt(0xcafebabe); r.seek(5); r.writeLong(42);
            check(r.length() == 10_000_004, "sparse write extends the file");
            r.seek(10_000_000); check(r.readInt() == 0xcafebabe, "read back after a hole");
            r.seek(5_000_000); check(r.readInt() == 0, "hole reads as zeros");
            r.setLength(100); check(r.length() == 100, "truncate");
            r.seek(5); check(r.readLong() == 42, "data before the cut survives");
        }
        Files.move(big, d.resolve("big2")); check(!Files.exists(big) && Files.exists(d.resolve("big2")), "rename");
        Files.createDirectories(d.resolve("x/y/z")); Files.writeString(d.resolve("x/y/z/f"), "hello");
        Files.move(d.resolve("x"), d.resolve("x2")); check(Files.readString(d.resolve("x2/y/z/f")).equals("hello"), "rename a directory tree");
        try (Stream<Path> w = Files.walk(d.resolve("x2"))) { check(w.count() == 4, "walk the moved tree"); }
        Files.createSymbolicLink(d.resolve("ln"), Path.of("x2/y")); check(Files.readString(d.resolve("ln/z/f")).equals("hello"), "symlink in /tmp resolves");
        Files.write(d.resolve("ap"), "ab".getBytes()); Files.write(d.resolve("ap"), "cd".getBytes(), StandardOpenOption.APPEND);
        check(Files.readString(d.resolve("ap")).equals("abcd"), "append");
        Files.copy(d.resolve("ap"), d.resolve("ap2")); check(Files.readString(d.resolve("ap2")).equals("abcd"), "copy");
        Path tmpf = Files.createTempFile("jv", ".t"); Files.writeString(tmpf, "t"); check(Files.exists(tmpf), "createTempFile");
        Files.delete(tmpf); check(!Files.exists(tmpf), "delete");
        try { Files.delete(d.resolve("x2")); check(false, "delete non-empty dir refused"); } catch (DirectoryNotEmptyException e) { check(true, "delete non-empty dir refused"); }
        try (Stream<Path> l = Files.list(d)) { check(l.count() >= 6, "list directory"); }
        ExecutorService ex = Executors.newFixedThreadPool(8); List<Future<Boolean>> fs = new ArrayList<>();
        for (int t = 0; t < 8; t++) { int id = t; fs.add(ex.submit(() -> { Path p = d.resolve("par" + id); byte[] b = new byte[300000]; Arrays.fill(b, (byte) id);
            for (int i = 0; i < 20; i++) Files.write(p, b, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            byte[] r = Files.readAllBytes(p); if (r.length != 6_000_000) return false; for (byte x : r) if (x != (byte) id) return false; Files.delete(p); return true; })); }
        boolean pok = true; for (var f : fs) pok &= f.get(); check(pok, "8 threads write, read and delete their own files");

        // ---- read-only root, errors ----
        try { Files.writeString(Path.of("/app/nope"), "x"); check(false, "write to the read-only root fails"); } catch (IOException e) { check(true, "write to the read-only root fails: " + e.getMessage()); }
        try { Files.createDirectory(Path.of("/jre/nope")); check(false, "mkdir on the read-only root fails"); } catch (IOException e) { check(true, "mkdir on the read-only root fails"); }
        try { Files.readString(Path.of("/nonexistent")); check(false, "missing file"); } catch (NoSuchFileException e) { check(true, "missing file -> NoSuchFileException"); }
        try { Files.newDirectoryStream(Path.of("/etc/hostname")).iterator(); check(false, "dir stream on a file"); } catch (NotDirectoryException e) { check(true, "dir stream on a file -> NotDirectoryException"); }
        check(Files.isDirectory(Path.of("/jre")) && Files.isRegularFile(Path.of("/etc/hostname")), "isDirectory / isRegularFile");
        check(Files.getLastModifiedTime(Path.of("/etc/hostname")).toMillis() > 1_000_000_000_000L, "mtime plausible");

        // ---- devices ----
        try (InputStream z = new FileInputStream("/dev/zero")) { byte[] b = new byte[1000]; Arrays.fill(b, (byte) 1); z.read(b); check(IntStream.range(0, 1000).allMatch(i -> b[i] == 0), "/dev/zero"); }
        try (InputStream z = new FileInputStream("/dev/urandom")) { byte[] b = new byte[1000]; z.read(b); check(IntStream.range(0, 1000).anyMatch(i -> b[i] != 0), "/dev/urandom"); }
        try (OutputStream z = new FileOutputStream("/dev/null")) { z.write(new byte[100]); check(true, "/dev/null"); }

        // ---- mmap and concurrent reads of one big file ----
        Path jar = Files.list(Path.of("/app")).filter(p -> p.toString().endsWith(".jar")).findFirst().orElse(null);
        if (jar == null) jar = Path.of("/jre/lib/modules");
        try (FileChannel c = FileChannel.open(jar)) {
            MappedByteBuffer m = c.map(FileChannel.MapMode.READ_ONLY, 0, c.size());
            MessageDigest md = MessageDigest.getInstance("SHA-256"); byte[] b = new byte[65536];
            while (m.hasRemaining()) { int n = Math.min(b.length, m.remaining()); m.get(b, 0, n); md.update(b, 0, n); }
            check(hex(md.digest()).equals(sha(jar)), "mmap of " + jar + " matches read()");
        }
        Path jj = jar; String want = sha(jj); ExecutorService ex2 = Executors.newFixedThreadPool(6); List<Future<String>> hs = new ArrayList<>();
        for (int t = 0; t < 6; t++) hs.add(ex2.submit(() -> sha(jj)));
        boolean hok = true; for (var f : hs) hok &= f.get().equals(want); check(hok, "6 threads read the same file concurrently");
        ex.shutdown(); ex2.shutdown();
        System.out.println("FAILURES: " + fails);
    }
}
