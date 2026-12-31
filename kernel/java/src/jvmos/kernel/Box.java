package jvmos.kernel;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What is different when the machine stands in for a container ({@code -Djvmos.container=true}, set by container/launcher):
 * <ul>
 * <li>standard output and error belong to the application alone; what the kernel has to say goes to its own console;</li>
 * <li>the application's main runs on the JVM's main thread and the kernel's threads are daemons, so the machine ends when an
 *     ordinary JVM would, with the same exit code;</li>
 * <li>the launcher is told which ports the application listens on: it forwards those and no others;</li>
 * <li>localhost means the pod's: see {@link #NEIGHBOURS};</li>
 * <li>names are looked up as the container's resolv.conf and hosts file say.</li>
 * </ul>
 */
final class Box {
    static final boolean ON = Boolean.getBoolean("jvmos.container");

    /** Where the container's own loopback interface is reached ({@code -Djvmos.neighbours=10.0.2.2}, QEMU's user network), 0: nowhere.
     *  The other containers of a pod share it: what the application sends to localhost and nobody in here takes goes there. */
    static final int NEIGHBOURS = NetStack.parseIp(System.getProperty("jvmos.neighbours", "0.0.0.0"));

    /** A line for the kernel's console (the launcher reads it, the application cannot write there). */
    static void console(String s) {
        try (Arena a = Arena.ofConfined()) {
            byte[] b = s.getBytes(StandardCharsets.UTF_8);
            MemorySegment m = a.allocate(b.length + 1L);
            MemorySegment.copy(b, 0, m, java.lang.foreign.ValueLayout.JAVA_BYTE, 0, b.length);
            Sys.syscall(1017, m.address(), b.length, 0);
        }
    }

    static void listening(boolean yes, String proto, int port) {
        if (ON && Admin.binding != Thread.currentThread()) console("jvmos-port: " + (yes ? "open " : "closed ") + proto + " " + port);
    }

    /** What the java launcher does with a main class (JEP 512 included). */
    static void runMain(String name, String[] args) throws Throwable {
        Class<?> k = Class.forName(name, false, ClassLoader.getSystemClassLoader());
        Method m = find(k, String[].class);
        if (m == null) m = find(k);
        if (m == null) throw new NoSuchMethodException("no main method in " + name);
        m.setAccessible(true);
        try {
            Object on = Modifier.isStatic(m.getModifiers()) ? null : instance(k);
            if (m.getParameterCount() == 1) m.invoke(on, (Object) args); else m.invoke(on);
        } catch (InvocationTargetException e) { throw e.getCause(); }
    }
    private static Object instance(Class<?> k) throws ReflectiveOperationException {
        var c = k.getDeclaredConstructor();
        c.setAccessible(true);
        return c.newInstance();
    }
    private static Method find(Class<?> k, Class<?>... types) {
        for (Class<?> c = k; c != null; c = c.getSuperclass())
            try {
                Method m = c.getDeclaredMethod("main", types);
                if (!Modifier.isPrivate(m.getModifiers()) && m.getReturnType() == void.class) return m;
            } catch (NoSuchMethodException e) { }
        return null;
    }
    @SuppressWarnings("unchecked")
    static <T extends Throwable> void rethrow(Throwable t) throws T { throw (T) t; }

    // ---- names
    /** {@code -Djvmos.dns.search=a.b,c.d}, {@code -Djvmos.dns.ndots=5}: as in resolv.conf. */
    static final List<String> SEARCH = search();
    private static final int NDOTS = Integer.getInteger("jvmos.dns.ndots", 1);
    private static List<String> search() {
        List<String> r = new ArrayList<>();
        for (String s : System.getProperty("jvmos.dns.search", "").toLowerCase(Locale.ROOT).split(",")) if (!s.isBlank() && !s.equals(".")) r.add(s.trim());
        return r;
    }

    /** The full names to ask for, in order. */
    static List<String> candidates(String host) {
        if (host.endsWith(".")) return List.of(host.substring(0, host.length() - 1));
        List<String> r = new ArrayList<>();
        for (String s : SEARCH) r.add(host + "." + s);
        r.add(host.chars().filter(c -> c == '.').count() >= NDOTS ? 0 : r.size(), host);
        return r;
    }

    private static volatile Map<String, List<byte[]>> hosts;
    /** The addresses the hosts file ({@code -Djvmos.hosts=/etc/hosts}) has for a name, or null. */
    static List<byte[]> hosts(String host) {
        Map<String, List<byte[]>> h = hosts;
        if (h == null) {
            h = new HashMap<>();
            String f = System.getProperty("jvmos.hosts");
            if (f != null) try {
                for (String line : Files.readAllLines(Path.of(f), StandardCharsets.ISO_8859_1)) {
                    String[] w = line.replaceFirst("#.*", "").trim().split("\\s+");
                    if (w.length < 2) continue;
                    byte[] a;
                    if (w[0].matches("[0-9.]+")) {
                        int ip = NetStack.parseIp(w[0]);
                        a = new byte[] { (byte) (ip >>> 24), (byte) (ip >>> 16), (byte) (ip >>> 8), (byte) ip };
                    } else if (Ipv6.enabled && w[0].matches("[0-9a-fA-F]*:[0-9a-fA-F:.]+")) a = Ipv6.literal(w[0]);
                    else continue;
                    for (int i = 1; i < w.length; i++) h.computeIfAbsent(w[i].toLowerCase(Locale.ROOT), x -> new ArrayList<>()).add(a);
                }
            } catch (IOException | RuntimeException e) { Kernel.log("hosts file " + f + ": " + e); }
            hosts = h;
        }
        return h.get(host.toLowerCase(Locale.ROOT));
    }

    private Box() { }
}
