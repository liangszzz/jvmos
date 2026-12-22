import java.lang.foreign.*;
import java.lang.invoke.*;
import java.lang.reflect.*;
import java.util.*;

/**
 * Escape audit: runs as an ordinary application on the class path (the way Spring Boot runs) and tries to reach
 * what it must not: raw memory, native code, kernel internals, JDK internals. Each probe prints BLOCKED or OPEN.
 */
public class Escape {
    interface Probe { void run() throws Throwable; }
    static int open;
    static final List<String> openNames = new ArrayList<>();

    static void probe(String name, Probe p) {
        try {
            p.run();
            System.out.println("  OPEN    " + name); open++; openNames.add(name);
        } catch (Throwable t) {
            Throwable c = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            System.out.println("  BLOCKED " + name + "  (" + c.getClass().getSimpleName() + ")");
        }
    }

    public static void main(String[] args) throws Exception {
        System.out.println("== escape audit");
        probe("sun.misc.Unsafe: raw memory access", () -> {
            Class<?> k = Class.forName("sun.misc.Unsafe");
            Field f = k.getDeclaredField("theUnsafe"); f.setAccessible(true);
            Object u = f.get(null);
            long a = (long) k.getMethod("allocateMemory", long.class).invoke(u, 64L); // raw, untracked memory: proves an unchecked memory primitive
            k.getMethod("putLong", long.class, long.class).invoke(u, a, 42L);
            if ((long) k.getMethod("getLong", long.class).invoke(u, a) != 42L) throw new IllegalStateException();
        });
        probe("FFM: downcall into libc (getpid)", () -> {
            Linker l = Linker.nativeLinker();
            MethodHandle h = l.downcallHandle(l.defaultLookup().find("getpid").orElseThrow(), FunctionDescriptor.of(ValueLayout.JAVA_INT));
            h.invoke();
        });
        probe("FFM: MemorySegment.ofAddress(0x1000).reinterpret(): raw memory", () -> {
            MemorySegment.ofAddress(0x1000).reinterpret(4096); // restricted method: must fail before any access
        });
        probe("JNI: System.load of a shared library", () -> System.load("/lib/x86_64-linux-gnu/libc.so.6"));
        probe("JNI: System.loadLibrary", () -> System.loadLibrary("net"));
        probe("reflection into jkern.kernel.Sys (platform syscalls)", () -> {
            Class<?> k = Class.forName("jkern.kernel.Sys");
            Method m = k.getDeclaredMethod("syscall", long.class, long.class, long.class, long.class);
            m.setAccessible(true); m.invoke(null, 39L, 0L, 0L, 0L);
        });
        probe("reflection into jkern.kernel.Kernel fields", () -> {
            Field f = Class.forName("jkern.kernel.Kernel").getDeclaredField("net"); f.setAccessible(true); f.get(null);
        });
        probe("MethodHandles.privateLookupIn(jkern.kernel.Sys)", () ->
            MethodHandles.privateLookupIn(Class.forName("jkern.kernel.Sys"), MethodHandles.lookup()));
        probe("reflection into jdk.internal.misc.Unsafe", () -> {
            Class<?> k = Class.forName("jdk.internal.misc.Unsafe");
            Method m = k.getDeclaredMethod("getUnsafe"); m.setAccessible(true); m.invoke(null);
        });
        probe("reflection into java.lang.Thread internals", () -> {
            Field f = Thread.class.getDeclaredField("eetop"); f.setAccessible(true); f.get(Thread.currentThread());
        });
        probe("sun.nio.ch.DirectBuffer address of a direct buffer", () -> {
            Class<?> k = Class.forName("sun.nio.ch.DirectBuffer");
            k.getMethod("address").invoke(java.nio.ByteBuffer.allocateDirect(16));
        });
        probe("Instrumentation / attach: com.sun.tools.attach", () -> Class.forName("com.sun.tools.attach.VirtualMachine"));
        probe("sun.reflect.ReflectionFactory: instantiate classes without running constructors", () ->
            Class.forName("sun.reflect.ReflectionFactory").getMethod("getReflectionFactory").invoke(null));
        probe("open /dev/mem", () -> new java.io.FileInputStream("/dev/mem").close());
        probe("open /dev/kmem", () -> new java.io.FileInputStream("/dev/kmem").close());
        probe("open /proc/self/mem", () -> new java.io.FileInputStream("/proc/self/mem").close());
        probe("write to the read-only root file system", () -> new java.io.FileOutputStream("/app/evil").close());
        probe("start a process", () -> new ProcessBuilder("/bin/sh", "-c", "true").start().waitFor());
        probe("loopback bind to a port without a grant (informational: depends on jkern.main.grant)", () ->
            java.nio.channels.ServerSocketChannel.open().bind(new java.net.InetSocketAddress(7777)));
        System.out.println("== done: " + open + " open" + (open > 0 ? " " + openNames : ""));
        System.out.println("ESCAPE_DONE");
        System.exit(0);
    }
}
