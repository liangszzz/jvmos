package jvmos.kernel;

import jvmos.api.App;
import jvmos.api.Caps;

import java.lang.module.Configuration;
import java.lang.module.ModuleFinder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The kernel path in Java, in ring 0: owns the NIC (virtio-net driver + TCP/IP in this module)
 * and runs every application in its own module layer. Applications see only the exported
 * {@code jvmos.api} package and the {@link Caps} object they are handed.
 *
 * System properties:
 *   jvmos.ip      guest address (default 10.98.0.2)
 *   jvmos.apps    directory with one sub-directory (exploded module or jars) per application
 *   jvmos.grant   policy, e.g. "app.items=8080;app.evil=" (app -> TCP ports it may serve)
 *   jvmos.spinUs  busy-poll time before sleeping on the interrupt (default 30)
 *   jvmos.main    main class of an ordinary Java application to run on the class path, on top of the NIO
 *                 provider (-Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider), e.g. Spring Boot's
 *                 org.springframework.boot.loader.launch.JarLauncher; jvmos.args = its arguments (space separated)
 *   jvmos.container  the machine stands in for a container: see {@link Box}
 *   jvmos.ip4=off the network has no IPv4: jvmos.ip is an address between the machine and the container around it only
 *   jvmos.ip6, jvmos.gw6  see {@link Ipv6}
 *   jvmos.mtu     largest IP packet of the network (default 1500)
 */
public final class Kernel {
    /** Something that answers HTTP GETs on one port. */
    interface Service {
        byte[] handle(String path);
        /** A new connection wants this service; false refuses it (quota). */
        default boolean admit() { return true; }
        /** A connection admitted earlier is gone. */
        default void release() { }
    }

    static void log(String s) { if (Box.ON) Box.console("[jvmos] " + s); else System.out.println("[jvmos] " + s); }

    // ---- shared with the NIO provider: other threads hand work to the packet loop through this queue
    static volatile NetStack net;
    static volatile int localIp;
    /** The address the application is told it has: localIp, or with {@code -Djvmos.ip.shown} the one others reach it at. */
    static volatile int shownIp;
    private static final java.util.concurrent.ConcurrentLinkedQueue<Runnable> cmds = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static volatile boolean loopSleeping;
    private static volatile Thread loop;
    static boolean onLoop() { return Thread.currentThread() == loop; }

    /** Run {@code r} on the packet loop (the only thread that may touch the network stack) and wake the loop. */
    static void post(Runnable r) {
        cmds.add(r);
        if (loopSleeping) Sys.kick(netDev);
    }

    private static void runCommands() {
        Runnable r;
        while ((r = cmds.poll()) != null) {
            NioProvider.tr("cmd");
            try { r.run(); } catch (Throwable t) { log("command failed: " + t); }
        }
    }
    static final Map<String, Quotas.Spec> quotas = new HashMap<>();
    static final List<Quotas.App> apps = new ArrayList<>();
    static volatile int netDev;

    /** An application disk (deploy.inc): a tar archive that begins with jvmos.conf. */
    private static boolean isApplicationDisk(BlockDev blk) throws java.io.IOException {
        byte[] h = new byte[512];
        blk.read(0, h, 0, h.length);
        return new String(h, 0, 11, java.nio.charset.StandardCharsets.ISO_8859_1).equals("jvmos.conf\0")
                && new String(h, 257, 5, java.nio.charset.StandardCharsets.ISO_8859_1).equals("ustar");
    }

    /** The data disk (a second virtio-blk device reserved for Java) becomes the persistent store. */
    static void openStore() {
        try {
            if ("off".equals(System.getProperty("jvmos.main.store"))) StoreHolder.allowed = false;
            // the data disk: a virtio-blk device reserved for Java, or an NVMe controller on PCI (-Djvmos.store.dev=virtio|nvme|auto)
            String want = System.getProperty("jvmos.store.dev", "auto");
            BlockDev blk = null;
            long[] d = want.equals("nvme") ? null : Sys.deviceByType(2, 0);
            if (d != null) blk = new VirtioBlk(d[0], (int) d[2]);
            else if (!want.equals("virtio")) blk = Nvme.open(0);
            if (blk != null && isApplicationDisk(blk)) blk = null; // never the store, not even to format
            if (blk == null) { log("store: no data disk"); return; }
            if (blk instanceof Nvme nv && Boolean.getBoolean("jvmos.nvme.selftest")) // destructive: only ever on an empty disk
                log("nvme selftest (destroys the disk's contents): " + (LogStore.blank(blk) ? nv.selfTest() : "refused, the disk is not empty"));
            long t = System.nanoTime();
            LogStore s = new LogStore(blk);
            for (String kv : System.getProperty("jvmos.main.quota", "").split(","))
                if (kv.trim().startsWith("store:")) s.setQuota(Quotas.Spec.size(kv.trim().substring(6)));
            StoreHolder.store = s;
            log(String.format("store: %d MiB disk (%s), generation %d, %d keys (%d records replayed), %d live bytes, mounted in %.1f ms",
                    blk.size() >> 20, blk.describe(), s.generation(), s.count(), s.replayed, s.liveBytes(), (System.nanoTime() - t) / 1e6));
        } catch (Throwable e) {
            log("store: not available: " + e);
        }
    }

    record Network(VirtioNet nic, NetStack net, Dhcp.Lease lease) { }
    private static Network network;
    private static volatile boolean loopStarted;

    /** The NIC and the stack, brought up once: by {@link NetAgent} before any other Java agent, else by main. */
    static synchronized Network network() throws Exception {
        if (network != null) return network;
        long t0 = System.nanoTime();
        long[] dev = Sys.deviceByType(1, 0); // virtio-mmio (the direct-boot machine), else virtio on PCI
        VirtioNet nic = dev != null ? new VirtioNet(dev[0], (int) dev[2]) : VirtioNet.pci();
        if (nic == null) throw new IllegalStateException("no network device (virtio-mmio reserved with jv.javadev=net, or virtio-net on PCI)");
        netDev = nic.devIndex;
        Dhcp.Lease lease = "dhcp".equals(System.getProperty("jvmos.ip")) ? Dhcp.acquire(nic) : null;
        int ip = lease != null ? lease.ip() : NetStack.parseIp(System.getProperty("jvmos.ip", "10.98.0.2"));
        NetStack net = new NetStack(nic::send, nic.mac, ip, System::nanoTime);
        Kernel.net = net; Kernel.localIp = ip;
        net.v4 = !"off".equals(System.getProperty("jvmos.ip4"));
        shownIp = System.getProperty("jvmos.ip.shown") == null ? ip : NetStack.parseIp(System.getProperty("jvmos.ip.shown"));
        net.gw = NetStack.parseIp(System.getProperty("jvmos.gw", "0.0.0.0")); // next hop for off-link destinations (QEMU user networking: 10.0.2.2)
        net.mask = NetStack.parseIp(System.getProperty("jvmos.mask", "255.255.255.0"));
        if (lease != null) { // what was set by hand wins
            if (System.getProperty("jvmos.gw") == null) net.gw = lease.gw();
            if (System.getProperty("jvmos.mask") == null) net.mask = lease.mask();
            if (System.getProperty("jvmos.dns") == null && !lease.dns().isEmpty())
                System.setProperty("jvmos.dns", String.join(",", lease.dns().stream().map(Dhcp::text).toList()));
            log("dhcp: " + Dhcp.text(ip) + " mask " + Dhcp.text(net.mask) + " gateway " + Dhcp.text(net.gw) + " dns " + System.getProperty("jvmos.dns", "-")
                    + ", lease " + lease.leaseSec() + " s");
        }
        Sys.netif(net.v4 ? shownIp : 0, net.mask, nic.mac); // what the platform reports to NetworkInterface
        net.v6 = Ipv6.start(net);
        if (!net.v4 && net.v6 != null && Ipv6.shownHandle() != 0) shownIp = Ipv6.shownHandle();
        if (net.v6 != null) { net.v6.solicitRouter(); log(net.v6.describe()); }
        if (NioProvider.class.getName().equals(System.getProperty("java.nio.channels.spi.SelectorProvider"))) {
            SocketImpls.install((NioProvider) java.nio.channels.spi.SelectorProvider.provider());
            // Netty would otherwise prefer its native epoll library, whose sockets bypass this stack
            if (System.getProperty("io.netty.transport.noNative") == null) System.setProperty("io.netty.transport.noNative", "true");
        }
        log(String.format("virtio-net %s mac %s event_idx %b ip %s, driver up in %.1f ms",
                dev != null ? String.format("mmio @%x gsi %d", dev[0], dev[1]) : "pci " + nic.description,
                hex(nic.mac), nic.eventIdx, Dhcp.text(ip), (System.nanoTime() - t0) / 1e6));

        return network = new Network(nic, net, lease);
    }

    /** Run the packet loop on a thread of its own (before main); without this, main runs it itself. */
    static synchronized void startLoop() {
        if (loopStarted) return;
        loopStarted = true;
        Thread.ofPlatform().name("jvmos-net").daemon(Box.ON).start(() -> runLoop(network.nic(), network.net()));
    }

    private static void runLoop(VirtioNet nic, NetStack net) {
        loop = Thread.currentThread();
        for (;;) { // the packet loop must never die: anything it throws is logged and the round is dropped
            try { packetLoop(nic, net); }
            catch (Throwable t) {
                if (t instanceof OutOfMemoryError) Guard.oom(t); else log("packet loop: " + t);
                try { Thread.sleep(1); } catch (InterruptedException e) { }
            }
        }
    }

    public static void main(String[] args) throws Exception {
        long t0 = System.nanoTime();
        Network up = network();
        VirtioNet nic = up.nic();
        NetStack net = up.net();
        Dhcp.Lease lease = up.lease();
        openStore();
        for (String kv : System.getProperty("jvmos.main.quota", "").split(","))
            if (kv.trim().startsWith("cpu:")) { // percent of one CPU for the whole application, over a 10 ms period
                long pct = Long.parseLong(kv.trim().substring(4)), period = 10_000;
                Sys.groupCap(Math.max(1, pct * period / 100), period);
                log("cpu quota: the application may use " + pct + "% of one CPU");
            }
        Map<String, Set<Integer>> policy = parsePolicy(System.getProperty("jvmos.grant", ""));
        for (String e : System.getProperty("jvmos.quota", "").split(";")) {
            int eq = e.indexOf('=');
            if (eq > 0) quotas.put(e.substring(0, eq).trim(), Quotas.Spec.parse(e.substring(eq + 1)));
        }
        Path appsDir = Path.of(System.getProperty("jvmos.apps", "/jvmos/apps"));
        List<String> names = new ArrayList<>();
        if (Files.isDirectory(appsDir)) try (var s = Files.list(appsDir)) { s.sorted().forEach(p -> names.add(p.getFileName().toString())); }
        for (String name : names) {
            try {
                loadApp(appsDir.resolve(name), name, policy.getOrDefault(name, Set.of()), net);
            } catch (Throwable e) {
                log("app " + name + " failed to start (contained): " + e);
            }
        }
        log(String.format("JVMOS_C_READY %.1f ms after kernel main (JVM uptime %d ms), %d services", (System.nanoTime() - t0) / 1e6,
                java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime(), net.services.size()));
        long exitAfter = Long.getLong("jvmos.exitAfterMs", 0); // AOT training runs end themselves
        if (exitAfter > 0) Thread.ofPlatform().daemon().start(() -> {
            try { Thread.sleep(exitAfter); } catch (InterruptedException e) { }
            log("exiting after " + exitAfter + " ms (training run)");
            System.exit(0);
        });
        String mainClass = System.getProperty("jvmos.main");
        if (lease != null) Dhcp.keep(net, nic.mac, lease);
        boolean nio = NioProvider.class.getName().equals(System.getProperty("java.nio.channels.spi.SelectorProvider"));
        List<Sntp.Server> ntp = Sntp.servers(lease != null ? lease.ntp() : List.of());
        // What needs the packet loop to be running comes first on its own thread, then the application.
        Runnable services = () -> {
            Sntp.start(net, ntp);
            if (nio) Admin.start();
            else if (Integer.getInteger("jvmos.admin.port", 0) > 0) log("admin: needs -Djava.nio.channels.spi.SelectorProvider=jvmos.kernel.NioProvider");
        };
        if (Box.ON && mainClass != null) {
            startLoop();
            Thread s = Thread.ofPlatform().daemon().name("jvmos-services").start(services); // its threads are daemons too
            s.join();
            heapLimit();
            Sys.groupJoin();
            try { Box.runMain(mainClass, args); }
            catch (Throwable t) { Box.<RuntimeException>rethrow(t); } // the java launcher reports it: exit code 1
            return;
        }
        if (mainClass == null) Thread.ofPlatform().name("jvmos-services").start(services);
        else {
            String a = System.getProperty("jvmos.args", "").trim();
            String[] margs = a.isEmpty() ? new String[0] : a.split(" +");
            Thread.ofPlatform().name("jvmos-main").start(() -> {
                services.run();
                Sys.groupJoin(); // the application and every thread it creates share one CPU budget (jvmos.main.quota=cpu:N)
                try {
                    Class<?> k = Class.forName(mainClass, true, ClassLoader.getSystemClassLoader());
                    log("starting " + mainClass + " on the class path");
                    k.getMethod("main", String[].class).invoke(null, (Object) margs);
                } catch (Throwable t) {
                    log("main " + mainClass + " failed: " + (t.getCause() != null ? t.getCause() : t));
                    (t.getCause() != null ? t.getCause() : t).printStackTrace();
                }
            });
        }
        if (Boolean.getBoolean("jvmos.looplat")) Thread.ofPlatform().daemon().name("jvmos-looplat").start(() -> { // how long the packet loop takes to run a command
            double max = 0; long lastLog = System.nanoTime();
            for (;;) {
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
                java.util.concurrent.atomic.AtomicLong done = new java.util.concurrent.atomic.AtomicLong();
                long t = System.nanoTime();
                post(() -> done.set(System.nanoTime()));
                while (done.get() == 0 && System.nanoTime() - t < 30_000_000_000L) Thread.onSpinWait();
                max = Math.max(max, ((done.get() == 0 ? System.nanoTime() : done.get()) - t) / 1e6);
                if (System.nanoTime() - lastLog > 1_000_000_000L) { log(String.format("looplat: max %.1f ms in the last second", max)); max = 0; lastLog = System.nanoTime(); }
            }
        });
        if (Boolean.getBoolean("jvmos.cpudebug")) Thread.ofPlatform().daemon().name("jvmos-cpudebug").start(() -> { // CPU the application group used, once a second
            long[] last = Sys.groupStat(); long lt = System.nanoTime();
            for (;;) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
                long[] g = Sys.groupStat(); long t = System.nanoTime();
                log(String.format("cpudebug: group used %.0f%% of one CPU over %.0f ms, %d throttle events", (g[0] - last[0]) * 100.0 / (t - lt), (t - lt) / 1e6, g[1] - last[1]));
                if ("dump".equals(System.getProperty("jvmos.cpudebug.mode"))) // what the application's threads are doing
                    for (var e : Thread.getAllStackTraces().entrySet()) {
                        String n = e.getKey().getName();
                        if (!n.startsWith("http-nio") && !n.startsWith("Catalina")) continue;
                        StringBuilder sb = new StringBuilder(n + " " + e.getKey().getState());
                        StackTraceElement[] st = e.getValue();
                        for (int i = 0; i < Math.min(5, st.length); i++) sb.append(" < ").append(st[i].getClassName().replaceAll("^.*\\.", "")).append('.').append(st[i].getMethodName());
                        log("dump: " + sb);
                    }
                last = g; lt = t;
            }
        });
        if (Boolean.getBoolean("jvmos.kicktest")) Thread.ofPlatform().daemon().name("kicktest").start(() -> { // wake-up latency of the packet loop
            try { Thread.sleep(500); } catch (InterruptedException e) { }
            for (int i = 0; i < 12; i++) {
                java.util.concurrent.atomic.AtomicLong done = new java.util.concurrent.atomic.AtomicLong();
                long t = System.nanoTime();
                post(() -> done.set(System.nanoTime()));
                while (done.get() == 0) Thread.onSpinWait();
                log(String.format("kicktest: loop ran the command after %.1f us", (done.get() - t) / 1e3));
                try { Thread.sleep(50); } catch (InterruptedException e) { }
            }
        });
        heapLimit();
        if (!loopStarted) runLoop(nic, net);
    }

    private static void heapLimit() {
        for (String kv : System.getProperty("jvmos.main.quota", "").split(","))
            if (kv.trim().startsWith("heap:")) Guard.limitPct = Integer.parseInt(kv.trim().substring(5));
    }

    static void loadApp(Path dir, String name, Set<Integer> ports, NetStack net) throws Exception {
        ModuleFinder finder = ModuleFinder.of(dir);
        ModuleLayer boot = ModuleLayer.boot();
        Configuration cf = boot.configuration().resolve(finder, ModuleFinder.of(), Set.of(name));
        // one class loader per application layer
        ModuleLayer layer = boot.defineModulesWithOneLoader(cf, ClassLoader.getPlatformClassLoader());
        for (App app : ServiceLoader.load(layer, App.class)) {
            if (app.getClass().getModule().getLayer() != layer) continue;
            log("starting " + name + " (module " + app.getClass().getModule().getName() + ", ports " + ports + ")");
            app.start(new AppCaps(name, ports, net));
        }
    }

    /** The capability object one app receives. */
    static final class AppCaps implements Caps {
        final String name; final Set<Integer> ports; final NetStack net;
        final AtomicLong requests = new AtomicLong(), failures = new AtomicLong();
        final Quotas.App acct;
        AppCaps(String name, Set<Integer> ports, NetStack net) {
            this.name = name; this.ports = Set.copyOf(ports); this.net = net;
            this.acct = new Quotas.App(name, quotas.getOrDefault(name, new Quotas.Spec()));
            apps.add(acct);
        }
        public String appName() { return name; }
        public void log(String msg) { Kernel.log(name + ": " + msg); }
        public void serveHttp(int port, HttpHandler h) {
            if (!ports.contains(port)) throw new SecurityException(name + " holds no capability for port " + port);
            Objects.requireNonNull(h);
            if (net.services.putIfAbsent(port, new Service() {
                public byte[] handle(String path) { requests.incrementAndGet(); return acct.handle(h, path); } // faults and limits are handled there
                public boolean admit() { return acct.admit(); }
                public void release() { acct.release(); }
            }) != null) throw new IllegalStateException("port " + port + " already served");
        }
    }

    static void packetLoop(VirtioNet nic, NetStack net) {
        long spinNs = Long.getLong("jvmos.spinUs", 30) * 1000;
        long lastTimers = System.nanoTime(), lastStats = lastTimers, sleeps = 0;
        for (;;) {
            long seen = Sys.irqWait(netDev, 0, 0); // current interrupt count
            long tw = System.nanoTime();
            int n = nic.pollRx((buf, off, len) -> { // a frame that cannot be handled is dropped, but its buffer must go back to the ring
                try { net.input(buf, off, len); } catch (OutOfMemoryError e) { Guard.oom(e); } catch (RuntimeException e) { log("frame dropped: " + e); }
            });
            long tf = System.nanoTime();
            net.loopback();
            nic.flushTx();
            long now = System.nanoTime();
            if (n > 0) { long d = now - tf; txHist[Math.min(63, 64 - Long.numberOfLeadingZeros(d))]++; }
            if (n > 0) { long d = now - tw; workHist[Math.min(63, 64 - Long.numberOfLeadingZeros(d))]++; }
            Guard.check(now);
            runCommands();
            try { net.pump(); } catch (OutOfMemoryError e) { Guard.oom(e); }
            net.loopback();
            nic.flushTx(); // frames queued by commands and pump go out now, not on the next round
            if (now - lastTimers > 10_000_000L) { try { net.timers(now); } catch (OutOfMemoryError e) { Guard.oom(e); } nic.flushTx(); lastTimers = now; }
            if (now - lastStats > 5_000_000_000L && Boolean.getBoolean("jvmos.stats")) {
                long[] s = Sys.stats();
                log(String.format("rx %d tx %d notify %d segs %d/%d req %d conns %d rexmit %d rst %d | sleeps %d irqs %d syscalls %d switches %d",
                        nic.rxFrames, nic.txFrames, nic.notifies, net.segsIn, net.segsOut, net.requests, net.connections(),
                        net.retransmits, net.resets, sleeps, s[6], s[0], s[3]));
                for (Quotas.App a : apps) log(a.stats());
                long[] g = Sys.groupStat();
                if (g[3] > 0) log(String.format("app cpu group: %d ms used, %d throttle events, quota %d us per period", g[0] / 1_000_000, g[1], g[3] / 1000));
                log("work  log2ns hist: " + hist(workHist));
                log("sleep log2ns hist: " + hist(sleepHist));
                log("flushTx log2ns hist: " + hist(txHist));
                lastStats = now;
            }
            if (n > 0 || !cmds.isEmpty() || net.loopbackPending()) continue;
            // nothing arrived: poll briefly, then sleep until the device interrupts
            long until = now + spinNs;
            boolean got = false;
            while (System.nanoTime() < until) if (nic.rxPending() || !cmds.isEmpty()) { got = true; break; } else Thread.onSpinWait();
            if (got) continue;
            // edge-triggered line: acknowledge (line drops), then re-check the ring; a frame that
            // lands after the check raises a new edge, which ends the wait
            nic.ackAll();
            if (nic.rxPending()) continue;
            loopSleeping = true;
            if (!cmds.isEmpty()) { loopSleeping = false; continue; } // a command raced with the flag
            sleeps++;
            long ts = System.nanoTime();
            Sys.irqWait(netDev, seen, 20_000_000L);
            loopSleeping = false;
            long d = System.nanoTime() - ts;
            sleepHist[Math.min(63, 64 - Long.numberOfLeadingZeros(d))]++;
        }
    }

    static final long[] workHist = new long[64], sleepHist = new long[64], txHist = new long[64];
    static String hist(long[] h) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 64; i++) if (h[i] > 0) sb.append(" <").append(i >= 20 ? (1L << i) / 1_000_000 + "ms" : i >= 10 ? (1L << i) / 1000 + "us" : (1L << i) + "ns").append(':').append(h[i]);
        return sb.toString();
    }

    static Map<String, Set<Integer>> parsePolicy(String s) {
        Map<String, Set<Integer>> m = new HashMap<>();
        for (String e : s.split(";")) {
            int eq = e.indexOf('=');
            if (eq <= 0) continue;
            Set<Integer> ports = new HashSet<>();
            for (String p : e.substring(eq + 1).split(",")) if (!p.isBlank()) ports.add(Integer.parseInt(p.trim()));
            m.put(e.substring(0, eq).trim(), ports);
        }
        return m;
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(sb.isEmpty() ? "" : ":").append(String.format("%02x", x));
        return sb.toString();
    }

    private Kernel() {}
}
