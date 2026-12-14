import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.Arrays;

import static java.lang.foreign.ValueLayout.*;

/**
 * V5 (form B feasibility): run file I/O and TCP through LKL (Linux kernel as a user-space library) from Java
 * via FFM only (no JNI, no C glue). One process: the JVM plus a Linux kernel in its address space.
 *
 *   java --enable-native-access=ALL-UNNAMED LklDemo.java LIBLKL EXT4_IMAGE [MiB=256]
 *
 * file: the host file EXT4_IMAGE is an LKL virtio-blk disk; LKL's ext4 driver mounts it; Java writes,
 *       fsyncs and reads files through LKL syscalls (lkl_syscall with asm-generic numbers).
 * tcp : LKL loopback; a server thread and a client thread stream data through LKL's TCP stack.
 * Each test is also run with the plain JDK on the host for reference.
 */
public class LklDemo {
    static final Linker L = Linker.nativeLinker();
    static final Arena A = Arena.global();
    static SymbolLookup lkl;
    static MethodHandle SYSCALL;

    // asm-generic syscall numbers (tools/lkl/include/lkl/asm-generic/unistd.h)
    static final long NR_openat = 56, NR_close = 57, NR_read = 63, NR_write = 64, NR_fsync = 82,
            NR_socket = 198, NR_bind = 200, NR_listen = 201, NR_accept = 202, NR_connect = 203,
            NR_sendto = 206, NR_recvfrom = 207, NR_uname = 160, NR_unlinkat = 35;
    static final long AT_FDCWD = -100, O_RDONLY = 0, O_WRONLY = 1, O_CREAT = 0100, O_TRUNC = 01000;

    static MethodHandle fn(String name, FunctionDescriptor d, Linker.Option... o) {
        return L.downcallHandle(lkl.find(name).orElseThrow(() -> new IllegalStateException(name)), d, o);
    }

    static long sys(long nr, long... args) throws Throwable {
        MemorySegment p = A.allocate(JAVA_LONG, 6);
        for (int i = 0; i < args.length; i++) p.setAtIndex(JAVA_LONG, i, args[i]);
        return (long) SYSCALL.invokeExact(nr, p);
    }

    static MemorySegment sockaddr(int ip, int port) {
        MemorySegment sa = A.allocate(16);
        sa.set(JAVA_SHORT, 0, (short) 2);
        sa.set(JAVA_SHORT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 2, (short) port);
        sa.set(JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 4, ip);
        return sa;
    }

    /** LKL at 10.99.0.2/24 on the TAP, host at 10.99.0.1: host->LKL and LKL->host streams, and request/response RTT. */
    static void externalNet(int netId, MemorySegment buf, int chunk, long total) throws Throwable {
        int LKL_IP = 0x0a630002, HOST_IP = 0x0a630001;
        int ifidx = (int) fn("lkl_netdev_get_ifindex", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(netId);
        check((int) fn("lkl_if_up", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(ifidx), "if_up eth");
        check((int) fn("lkl_if_set_ipv4", FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT))
                .invokeExact(ifidx, Integer.reverseBytes(LKL_IP), 24), "set_ipv4");   // struct in_addr = network order
        Thread.sleep(200);

        // host -> LKL: LKL server, JDK client on the host (through the host kernel and the TAP)
        long srv = sys(NR_socket, 2, 1, 0);
        check(sys(NR_bind, srv, sockaddr(LKL_IP, 9000).address(), 16), "bind ext");
        check(sys(NR_listen, srv, 16), "listen ext");
        long[] got = {0};
        Thread t = Thread.ofPlatform().start(() -> {
            try {
                long c = sys(NR_accept, srv, 0, 0); check(c, "accept ext");
                MemorySegment b = Arena.ofAuto().allocate(chunk); long k;
                while ((k = sys(NR_recvfrom, c, b.address(), chunk, 0, 0, 0)) > 0) got[0] += k;
                sys(NR_close, c);
            } catch (Throwable e) { throw new RuntimeException(e); }
        });
        long t0 = System.nanoTime();
        try (SocketChannel c = SocketChannel.open(new InetSocketAddress("10.99.0.2", 9000))) {
            ByteBuffer hb = ByteBuffer.allocateDirect(chunk); long s = 0;
            while (s < total) { hb.clear(); s += c.write(hb); }
        }
        t.join();
        double sec = (System.nanoTime() - t0) / 1e9;
        System.out.printf("ext tcp  : host -> LKL %d MiB in %.2f s = %.0f MiB/s, received %s%n",
                total >> 20, sec, (total >> 20) / sec, got[0] == total ? "all" : got[0]);

        // LKL -> host: JDK server on the host, LKL client
        try (ServerSocketChannel ss = ServerSocketChannel.open().bind(new InetSocketAddress("10.99.0.1", 9001))) {
            long[] hgot = {0};
            Thread h = Thread.ofPlatform().start(() -> {
                try (SocketChannel c = ss.accept()) { ByteBuffer d = ByteBuffer.allocateDirect(chunk); int k;
                    while ((k = c.read(d)) > 0) { hgot[0] += k; d.clear(); } }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            long cli = sys(NR_socket, 2, 1, 0);
            check(sys(NR_connect, cli, sockaddr(HOST_IP, 9001).address(), 16), "connect ext");
            long t1 = System.nanoTime(), sent = 0;
            while (sent < total) { long k = sys(NR_sendto, cli, buf.address(), chunk, 0, 0, 0); check(k, "send ext"); sent += k; }
            sys(NR_close, cli); h.join();
            double s2 = (System.nanoTime() - t1) / 1e9;
            System.out.printf("ext tcp  : LKL -> host %d MiB in %.2f s = %.0f MiB/s, received %s%n",
                    total >> 20, s2, (total >> 20) / s2, hgot[0] == total ? "all" : hgot[0]);
        }

        // request/response: host JDK client, LKL echo server, 1 byte, N round trips
        int rounds = 20_000;
        long es = sys(NR_socket, 2, 1, 0);
        check(sys(NR_bind, es, sockaddr(LKL_IP, 9002).address(), 16), "bind echo");
        check(sys(NR_listen, es, 4), "listen echo");
        Thread echo = Thread.ofPlatform().start(() -> {
            try {
                long c = sys(NR_accept, es, 0, 0);
                MemorySegment b = Arena.ofAuto().allocate(64); long k;
                while ((k = sys(NR_recvfrom, c, b.address(), 64, 0, 0, 0)) > 0) sys(NR_sendto, c, b.address(), k, 0, 0, 0);
                sys(NR_close, c);
            } catch (Throwable e) { throw new RuntimeException(e); }
        });
        System.out.println("ext rtt  : host client <-> LKL echo server: " + pingPong("10.99.0.2", 9002, rounds));
        echo.join();
        try (ServerSocketChannel ss = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0))) {
            Thread e2 = Thread.ofPlatform().start(() -> {
                try (SocketChannel c = ss.accept()) { c.socket().setTcpNoDelay(true); ByteBuffer d = ByteBuffer.allocateDirect(64);
                    while (c.read(d) > 0) { d.flip(); c.write(d); d.clear(); } }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            System.out.println("host rtt : host client <-> host echo server (loopback): "
                    + pingPong("127.0.0.1", ((InetSocketAddress) ss.getLocalAddress()).getPort(), rounds));
            e2.join();
        }
    }

    static String pingPong(String host, int port, int rounds) throws Exception {
        long[] lat = new long[rounds];
        try (SocketChannel c = SocketChannel.open(new InetSocketAddress(host, port))) {
            c.socket().setTcpNoDelay(true);
            ByteBuffer o = ByteBuffer.allocateDirect(1), in = ByteBuffer.allocateDirect(1);
            for (int i = 0; i < rounds; i++) {
                o.clear(); o.put((byte) i); o.flip(); in.clear();
                long t = System.nanoTime();
                c.write(o);
                while (in.position() < 1) if (c.read(in) < 0) throw new IllegalStateException("closed");
                lat[i] = System.nanoTime() - t;
            }
        }
        long[] w = Arrays.copyOfRange(lat, rounds / 10, rounds);   // skip warm-up
        Arrays.sort(w);
        return String.format("%d round trips, p50 %.1f us, p99 %.1f us", w.length, w[w.length / 2] / 1e3, w[w.length * 99 / 100] / 1e3);
    }

    static String readLkl(String path) throws Throwable {
        long fd = sys(NR_openat, AT_FDCWD, A.allocateFrom(path).address(), O_RDONLY, 0);
        if (fd < 0) return "err" + fd;
        MemorySegment b = A.allocate(128);
        long n = sys(NR_read, fd, b.address(), 127);
        sys(NR_close, fd);
        return n > 0 ? b.getString(0).trim() : "empty";
    }

    static void check(long r, String what) {
        if (r < 0) throw new IllegalStateException(what + " failed: " + r);
    }

    public static void main(String[] a) throws Throwable {
        String libPath = a[0], img = a[1];
        int mib = a.length > 2 ? Integer.parseInt(a[2]) : 256;
        lkl = SymbolLookup.libraryLookup(Path.of(libPath), A);
        SYSCALL = fn("lkl_syscall", FunctionDescriptor.of(JAVA_LONG, JAVA_LONG, ADDRESS));

        // ---- disk: struct lkl_disk { void *dev; union { int fd; void *handle; }; struct lkl_dev_blk_ops *ops; }
        MethodHandle open = L.downcallHandle(L.defaultLookup().find("open").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT), Linker.Option.firstVariadicArg(2));
        int hostFd = (int) open.invokeExact(A.allocateFrom(img), 2 /* O_RDWR */);
        check(hostFd, "open " + img);
        MemorySegment disk = A.allocate(24, 8);
        disk.set(JAVA_INT, 8, hostFd);
        disk.set(ADDRESS, 16, lkl.find("lkl_dev_blk_ops").orElseThrow());

        long t0 = System.nanoTime();
        int r = (int) fn("lkl_init", FunctionDescriptor.of(JAVA_INT, ADDRESS))
                .invokeExact(lkl.find("lkl_host_ops").orElseThrow());
        check(r, "lkl_init");
        int diskId = (int) fn("lkl_disk_add", FunctionDescriptor.of(JAVA_INT, ADDRESS)).invokeExact(disk);
        check(diskId, "lkl_disk_add");
        // external network (env LKL_TAP=ifname): a host TAP device becomes an LKL virtio-net device
        String tap = System.getenv("LKL_TAP");
        int netId = -1;
        if (tap != null) {
            MemorySegment nd = (MemorySegment) fn("lkl_netdev_tap_create", FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT))
                    .invokeExact(A.allocateFrom(tap), (int) Integer.decode(System.getenv().getOrDefault("LKL_OFFLOAD", "0")));
            if (nd.address() == 0) throw new IllegalStateException("lkl_netdev_tap_create " + tap);
            netId = (int) fn("lkl_netdev_add", FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)).invokeExact(nd, MemorySegment.NULL);
            check(netId, "lkl_netdev_add");
        }
        r = (int) fn("lkl_start_kernel", FunctionDescriptor.of(JAVA_INT, ADDRESS), Linker.Option.firstVariadicArg(1))
                .invokeExact(A.allocateFrom("mem=128M loglevel=3"));
        check(r, "lkl_start_kernel");
        double bootMs = (System.nanoTime() - t0) / 1e6;
        // LKL starts at the epoch: set its wall clock from the host (clock_settime(CLOCK_REALTIME), nr 112)
        java.time.Instant now = java.time.Instant.now();
        MemorySegment ts = A.allocate(16, 8);
        ts.set(JAVA_LONG, 0, now.getEpochSecond()); ts.set(JAVA_LONG, 8, now.getNano());
        check(sys(112, 0, ts.address()), "clock_settime");
        MemorySegment uts = A.allocate(6 * 65);
        check(sys(NR_uname, uts.address()), "uname");
        System.out.printf("LKL kernel %s %s booted in %.1f ms inside the JVM (pid %d)%n",
                uts.getString(0), uts.getString(2 * 65), bootMs, ProcessHandle.current().pid());

        // ---- file through LKL ext4
        MemorySegment mnt = A.allocate(256);
        long mr = (long) fn("lkl_mount_dev", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, ADDRESS, JAVA_INT,
                ADDRESS, ADDRESS, JAVA_INT)).invokeExact(diskId, 0, A.allocateFrom("ext4"), 0,
                A.allocateFrom(""), mnt, 256);
        check(mr, "lkl_mount_dev");
        String m = mnt.getString(0);
        System.out.println("ext4 mounted by LKL at " + m);
        // what does the LKL kernel think of the disk's cache? (needs sysfs)
        sys(34 /* mkdirat */, AT_FDCWD, A.allocateFrom("/sys").address(), 0755);
        sys(40 /* mount */, A.allocateFrom("sysfs").address(), A.allocateFrom("/sys").address(),
                A.allocateFrom("sysfs").address(), 0, 0);
        System.out.println("LKL disk: write_cache=" + readLkl("/sys/block/vda/queue/write_cache")
                + " fua=" + readLkl("/sys/block/vda/queue/fua"));

        String hello = "hello from Java through LKL ext4\n";
        long fd = sys(NR_openat, AT_FDCWD, A.allocateFrom(m + "/hello.txt").address(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        check(fd, "openat");
        MemorySegment hs = A.allocateFrom(hello);
        check(sys(NR_write, fd, hs.address(), hello.length()), "write");
        check(sys(NR_fsync, fd), "fsync"); sys(NR_close, fd);
        if (System.getenv("V5_CRASH") != null) {   // durability test: die right after fsync, no unmount, no halt
            System.out.println("FSYNC_RETURNED " + System.nanoTime());
            Runtime.getRuntime().halt(9);
        }

        int chunk = 1 << 20;
        MemorySegment buf = A.allocate(chunk, 4096);
        for (int i = 0; i < chunk; i += 8) buf.set(JAVA_LONG, i, i * 31L);
        String big = m + "/big.bin";
        fd = sys(NR_openat, AT_FDCWD, A.allocateFrom(big).address(), O_WRONLY | O_CREAT | O_TRUNC, 0644);
        long tw = System.nanoTime();
        for (int i = 0; i < mib; i++) check(sys(NR_write, fd, buf.address(), chunk), "write big");
        check(sys(NR_fsync, fd), "fsync big"); sys(NR_close, fd);
        double wS = (System.nanoTime() - tw) / 1e9;
        fd = sys(NR_openat, AT_FDCWD, A.allocateFrom(big).address(), O_RDONLY, 0);
        MemorySegment rb = A.allocate(chunk, 4096);
        long tr = System.nanoTime(), got = 0, n;
        while ((n = sys(NR_read, fd, rb.address(), chunk)) > 0) got += n;
        sys(NR_close, fd);
        double rS = (System.nanoTime() - tr) / 1e9;
        boolean same = rb.asSlice(0, 4096).mismatch(buf.asSlice(0, 4096)) == -1;
        System.out.printf("LKL file : write+fsync %d MiB %.0f MiB/s, read %.0f MiB/s (page cache in LKL), data %s%n",
                mib, mib / wS, got / 1048576.0 / rS, same ? "ok" : "MISMATCH");

        // ---- TCP over LKL loopback
        int lo = (int) fn("lkl_ifname_to_ifindex", FunctionDescriptor.of(JAVA_INT, ADDRESS)).invokeExact(A.allocateFrom("lo"));
        check((int) fn("lkl_if_up", FunctionDescriptor.of(JAVA_INT, JAVA_INT)).invokeExact(lo), "if_up lo");
        MemorySegment sa = A.allocate(16);
        sa.set(JAVA_SHORT, 0, (short) 2);                                  // AF_INET
        sa.set(JAVA_SHORT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 2, (short) 8080);
        sa.set(JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 4, 0x7f000001);
        long srv = sys(NR_socket, 2, 1, 0); check(srv, "socket");
        check(sys(NR_bind, srv, sa.address(), 16), "bind");
        check(sys(NR_listen, srv, 16), "listen");
        long total = (long) mib * 4 << 20;
        long[] recvd = {0};
        Thread server = Thread.ofPlatform().start(() -> {
            try {
                long c = sys(NR_accept, srv, 0, 0); check(c, "accept");
                MemorySegment b = Arena.ofAuto().allocate(chunk);
                long k;
                while ((k = sys(NR_recvfrom, c, b.address(), chunk, 0, 0, 0)) > 0) recvd[0] += k;
                sys(NR_close, c);
            } catch (Throwable e) { throw new RuntimeException(e); }
        });
        long cli = sys(NR_socket, 2, 1, 0);
        check(sys(NR_connect, cli, sa.address(), 16), "connect");
        long tt = System.nanoTime(), sent = 0;
        while (sent < total) { long k = sys(NR_sendto, cli, buf.address(), chunk, 0, 0, 0); check(k, "send"); sent += k; }
        sys(NR_close, cli); server.join();
        double tS = (System.nanoTime() - tt) / 1e9;
        System.out.printf("LKL tcp  : %d MiB over loopback in %.2f s = %.0f MiB/s, received %s%n",
                total >> 20, tS, (total >> 20) / tS, recvd[0] == total ? "all" : recvd[0]);

        // Clean shutdown of the filesystem: a read-only remount makes ext4 commit and checkpoint its journal and
        // clear needs_recovery synchronously; the unmount alone leaves that to deferred work that may not run
        // before halt.
        if (netId >= 0) externalNet(netId, buf, chunk, total);
        sys(81 /* sync */);
        check(sys(40 /* mount */, 0, A.allocateFrom(m).address(), 0, 32 | 1 /* MS_REMOUNT | MS_RDONLY */, 0), "remount ro");
        long um = (long) fn("lkl_umount_dev", FunctionDescriptor.of(JAVA_LONG, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG))
                .invokeExact(diskId, 0, 0, 1000L);
        System.out.println("lkl_umount_dev -> " + um);
        if (System.getenv("V5_CHECK") != null)   // host view of the image right after the unmount, before halt
            new ProcessBuilder("sh", "-c", "/usr/sbin/dumpe2fs -h " + img + " 2>/dev/null | grep -c needs_recovery; "
                    + "/usr/sbin/debugfs -R 'cat /hello.txt' " + img + " 2>/dev/null").inheritIO().start().waitFor();
        long halted = (long) fn("lkl_sys_halt", FunctionDescriptor.of(JAVA_LONG)).invokeExact();

        // ---- the same through the plain JDK on the host (reference)
        Path hp = Path.of(img).toAbsolutePath().resolveSibling("v5-host.bin");   // same disk as the image
        ByteBuffer hb = buf.asByteBuffer();
        long hw = System.nanoTime();
        try (FileChannel ch = FileChannel.open(hp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
            for (int i = 0; i < mib; i++) { hb.clear(); ch.write(hb); }
            ch.force(true);
        }
        double hwS = (System.nanoTime() - hw) / 1e9;
        long hr = System.nanoTime();
        try (FileChannel ch = FileChannel.open(hp)) { ByteBuffer d = ByteBuffer.allocateDirect(chunk); while (ch.read(d) > 0) d.clear(); }
        double hrS = (System.nanoTime() - hr) / 1e9;
        Files.delete(hp);
        System.out.printf("host file: write+fsync %d MiB %.0f MiB/s, read %.0f MiB/s%n", mib, mib / hwS, mib / hrS);
        try (ServerSocketChannel ss = ServerSocketChannel.open().bind(new InetSocketAddress("127.0.0.1", 0))) {
            Thread s = Thread.ofPlatform().start(() -> {
                try (SocketChannel c = ss.accept()) { ByteBuffer d = ByteBuffer.allocateDirect(chunk); while (c.read(d) > 0) d.clear(); }
                catch (Exception e) { throw new RuntimeException(e); }
            });
            long ht = System.nanoTime();
            try (SocketChannel c = SocketChannel.open(ss.getLocalAddress())) {
                long s2 = 0; while (s2 < total) { hb.clear(); s2 += c.write(hb); }
            }
            s.join();
            double htS = (System.nanoTime() - ht) / 1e9;
            System.out.printf("host tcp : %d MiB over loopback %.0f MiB/s%n", total >> 20, (total >> 20) / htS);
        }
        System.out.println("process RSS: " + Files.readAllLines(Path.of("/proc/self/status")).stream()
                .filter(l -> l.startsWith("VmRSS")).findFirst().orElse("?"));
    }
}
