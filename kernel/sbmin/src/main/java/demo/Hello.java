package demo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.web.bind.annotation.*;

@SpringBootApplication
@RestController
public class Hello {
    @GetMapping("/hello")
    public String hello(@RequestParam(defaultValue = "jkern") String name) { return "hello " + name + "\n"; }

    /** n bytes of a deterministic pattern: byte i = (i % 251) * 131 + 7 */
    @GetMapping(value = "/size/{n}", produces = "application/octet-stream")
    public byte[] size(@PathVariable int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) ((i % 251) * 131 + 7);
        return b;
    }

    /** length and SHA-256 of the request body */
    @PostMapping("/sum")
    public String sum(@RequestBody(required = false) byte[] body0) throws Exception {
        byte[] body = body0 == null ? new byte[0] : body0;
        var md = java.security.MessageDigest.getInstance("SHA-256");
        return body.length + " " + java.util.HexFormat.of().formatHex(md.digest(body)) + "\n";
    }

    // ---- the persistent store (jkern.api.Store): a data disk managed by the Java kernel
    @PutMapping("/kv/{key}")
    public String kvPut(@PathVariable String key, @RequestBody(required = false) byte[] body) throws Exception {
        jkern.api.Store.system().put(key, body == null ? new byte[0] : body);
        return "stored " + key + "\n";
    }

    @GetMapping(value = "/kv/{key}", produces = "application/octet-stream")
    public org.springframework.http.ResponseEntity<byte[]> kvGet(@PathVariable String key) throws Exception {
        byte[] v = jkern.api.Store.system().get(key);
        return v == null ? org.springframework.http.ResponseEntity.notFound().build() : org.springframework.http.ResponseEntity.ok(v);
    }

    @DeleteMapping("/kv/{key}")
    public org.springframework.http.ResponseEntity<String> kvDelete(@PathVariable String key) throws Exception {
        return jkern.api.Store.system().delete(key) ? org.springframework.http.ResponseEntity.ok("deleted\n") : org.springframework.http.ResponseEntity.notFound().build();
    }

    @GetMapping("/kv")
    public String kvKeys(@RequestParam(defaultValue = "") String prefix) {
        var s = jkern.api.Store.system();
        return String.join("\n", s.keys(prefix)) + "\n" + s.liveBytes() + " live bytes\n";
    }

    // ---- outgoing connections (java.net.http on the NIO provider): fetch a URL and report status, length, SHA-256
    private static final java.net.http.HttpClient CLIENT = java.net.http.HttpClient.newBuilder().version(java.net.http.HttpClient.Version.HTTP_1_1).build();

    @GetMapping("/fetch")
    public String fetch(@RequestParam String url) {
        try {
            var r = CLIENT.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
            var md = java.security.MessageDigest.getInstance("SHA-256");
            return r.statusCode() + " " + r.body().length + " " + java.util.HexFormat.of().formatHex(md.digest(r.body())) + "\n";
        } catch (Exception e) {
            return "ERR " + (e.getCause() != null ? e.getCause() : e) + "\n";
        }
    }

    // ---- resource abuse, for tests of the kernel quotas: /leak?mb=N keeps N MiB alive, /burn?ms=N spins, /leak/clear frees
    private static final java.util.List<byte[]> LEAK = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

    @GetMapping("/leak")
    public String leak(@RequestParam(defaultValue = "16") int mb) {
        try { for (int i = 0; i < mb; i++) LEAK.add(new byte[1 << 20]); return "holding " + LEAK.size() + " MiB\n"; }
        catch (OutOfMemoryError e) { return "OOM after " + LEAK.size() + " MiB\n"; }
    }

    @GetMapping("/leak/clear")
    public String leakClear() { LEAK.clear(); System.gc(); return "cleared\n"; }

    @GetMapping("/burn")
    public String burn(@RequestParam(defaultValue = "1000") long ms) {
        long end = System.nanoTime() + ms * 1_000_000L; long x = 0;
        while (System.nanoTime() < end) x += x ^ 0x9e3779b97f4a7c15L;
        return "burned " + ms + " ms " + (x & 1) + "\n";
    }

    /** fixed amount of CPU work: how long it takes shows how much CPU the application gets */
    @GetMapping("/spin")
    public String spin(@RequestParam(defaultValue = "200000000") long iters) {
        long t = System.nanoTime(), x = 1;
        for (long i = 0; i < iters; i++) { x ^= x << 13; x ^= x >>> 7; x ^= x << 17; } // xorshift: a dependency chain the JIT cannot fold away
        return (System.nanoTime() - t) / 1_000_000 + " " + (x & 1) + "\n";
    }

    /** a thread that does not reach a safepoint for a long time: an int-counted loop (no poll without UseCountedLoopSafepoints) with a costly body */
    @GetMapping("/wedge")
    public String wedge() {
        double x = 0.5;
        for (int i = 0; i < Integer.MAX_VALUE; i++) x = Math.sin(x) + Math.cos(x * 1.0000001);
        return "wedge ended " + (x > 0) + "\n";
    }

    public static void main(String[] args) { SpringApplication.run(Hello.class, args); }
}
