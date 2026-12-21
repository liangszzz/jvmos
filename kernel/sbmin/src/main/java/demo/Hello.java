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

    public static void main(String[] args) { SpringApplication.run(Hello.class, args); }
}
