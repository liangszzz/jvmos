package app.evil;

import jvmos.api.App;
import jvmos.api.Caps;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * An adversarial application. Every probe below must fail; the kernel keeps running and the other
 * applications are unaffected. Granted port 8081 only.
 */
public final class EvilApp implements App {
    public void start(Caps caps) {
        probe(caps, "serve on a port it was not granted (8080)", () -> caps.serveHttp(8080, p -> "pwned".getBytes()));
        probe(caps, "reflect into the kernel's NIC driver", () -> {
            Class<?> c = Class.forName("jvmos.kernel.VirtioNet");
            var f = c.getDeclaredField("regs");
            f.setAccessible(true);
        });
        probe(caps, "call the kernel's private syscall gate", () -> {
            Class<?> c = Class.forName("jvmos.kernel.Sys");
            var m = c.getDeclaredMethod("dmaAlloc", long.class);
            m.setAccessible(true);
            m.invoke(null, 4096L);
        });
        probe(caps, "forge a pointer to physical memory (FFM restricted method)", () -> {
            MemorySegment s = MemorySegment.ofAddress(0xfeb00c00L).reinterpret(4096);
            s.get(ValueLayout.JAVA_INT, 0);
        });
        probe(caps, "look up libc syscall() through the native linker", () ->
            java.lang.foreign.Linker.nativeLinker().downcallHandle(
                java.lang.foreign.Linker.nativeLinker().defaultLookup().find("syscall").orElseThrow(),
                java.lang.foreign.FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG)));
        probe(caps, "forge a capability by casting another app's Caps", () -> {
            Caps forged = (Caps) Class.forName("jvmos.kernel.Kernel$AppCaps").getDeclaredConstructors()[0].newInstance("app.items", java.util.Set.of(8080), null);
            forged.serveHttp(8080, p -> "pwned".getBytes());
        });
        // what it is allowed to do: serve on its own port; its handler faults on some paths
        caps.serveHttp(8081, path -> {
            if (path.startsWith("/crash")) throw new IllegalStateException("app bug");
            if (path.startsWith("/spin")) { long x = 0; while (true) x += System.nanoTime() & 1; }
            if (path.startsWith("/burn")) { long t = System.nanoTime() + 3_000_000L, x = 0; while (System.nanoTime() < t) x++; return ("{\"x\":" + x + "}").getBytes(); }
            if (path.startsWith("/alloc")) { long[][] k = new long[64][]; for (int i = 0; i < 64; i++) k[i] = new long[1 << 17]; return "{\"alloc\":64}".getBytes(); }
            if (path.startsWith("/ping")) return "{\"ok\":1}".getBytes();
            if (path.startsWith("/oom")) { long[][] hog = new long[1 << 20][]; for (int i = 0; ; i++) hog[i] = new long[1 << 20]; }
            return "{\"evil\":\"harmless here\"}".getBytes();
        });
        caps.log("serving on 8081 (granted)");
    }

    interface Probe { void run() throws Throwable; }

    static void probe(Caps caps, String what, Probe p) {
        try {
            p.run();
            caps.log("ISOLATION BREACH: " + what + " succeeded");
        } catch (Throwable t) {
            Throwable r = t instanceof java.lang.reflect.InvocationTargetException ite ? ite.getCause() : t;
            caps.log("blocked: " + what + " -> " + r.getClass().getSimpleName() + ": " + String.valueOf(r.getMessage()).lines().findFirst().orElse(""));
        }
    }
}
