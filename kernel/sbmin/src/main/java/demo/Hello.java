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

    public static void main(String[] args) { SpringApplication.run(Hello.class, args); }
}
