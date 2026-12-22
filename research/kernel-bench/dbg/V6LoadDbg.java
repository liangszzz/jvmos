import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/** V6 closed-loop HTTP/1.1 keep-alive load: java V6Load HOST[,HOST...] PORT CONNS SECONDS [WARMUP_S=5] */
public class V6LoadDbg {
    public static void main(String[] a) throws Exception {
        String[] hosts = a[0].split(",");   // several addresses: connection c goes to hosts[c % n] (LKL shards)
        int port = Integer.parseInt(a[1]), conns = Integer.parseInt(a[2]);
        double secs = Double.parseDouble(a[3]), warm = a.length > 4 ? Double.parseDouble(a[4]) : 5;
        long start = System.nanoTime(), measureFrom = start + (long) (warm * 1e9), end = measureFrom + (long) (secs * 1e9);
        List<long[]> lats = Collections.synchronizedList(new ArrayList<>());
        long[] errors = new long[1];
        var threads = new ArrayList<Thread>();
        for (int c = 0; c < conns; c++) {
            final int cid = c;
            threads.add(Thread.ofPlatform().start(() -> {
                long[] lat = new long[4_000_000]; int n = 0;
                var rnd = new Random(cid);
                try (Socket s = new Socket()) {
                    s.setTcpNoDelay(true);
                    s.connect(new InetSocketAddress(hosts[cid % hosts.length], port), 5000);
                    s.setSoTimeout(10_000);
                    OutputStream out = s.getOutputStream(); InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
                    while (true) {
                        long t = System.nanoTime();
                        if (t >= end) break;
                        out.write(("GET /item?id=" + rnd.nextInt(10_000) + " HTTP/1.1\r\nHost: v6\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        int clen = -1; String line;
                        while (!(line = readLine(in)).isEmpty()) if (line.startsWith("Content-Length:")) clen = Integer.parseInt(line.substring(15).trim());
                        in.readNBytes(clen);
                        long d = System.nanoTime() - t;
                        if (t >= measureFrom && n < lat.length) lat[n++] = d;
                    }
                } catch (Exception e) { synchronized (errors) { errors[0]++; System.err.println("conn " + cid + " after " + n + " req: " + e); } }
                lats.add(Arrays.copyOf(lat, n));
            }));
        }
        for (Thread t : threads) t.join();
        long total = lats.stream().mapToLong(x -> x.length).sum();
        long[] all = new long[(int) total]; int i = 0;
        for (long[] x : lats) { System.arraycopy(x, 0, all, i, x.length); i += x.length; }
        Arrays.sort(all);
        System.out.printf("conns=%d rps=%.0f p50=%.1fus p99=%.1fus p999=%.1fus max=%.1fms errors=%d%n", conns, total / secs,
                pct(all, 50) / 1e3, pct(all, 99) / 1e3, pct(all, 99.9) / 1e3, all.length > 0 ? all[all.length - 1] / 1e6 : 0, errors[0]);
    }

    static long pct(long[] s, double p) { return s.length == 0 ? 0 : s[Math.min(s.length - 1, (int) (s.length * p / 100))]; }

    static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(); int c;
        while ((c = in.read()) >= 0) { if (c == '\n') break; if (c != '\r') sb.append((char) c); }
        if (c < 0) throw new EOFException();
        return sb.toString();
    }
}
