public class Hello {
    public static void main(String[] args) throws Exception {
        System.out.println("Hello from a JVM running in ring 0 (jkern, form B)");
        System.out.println("os.name=" + System.getProperty("os.name") + " os.version=" + System.getProperty("os.version")
                + " cpus=" + Runtime.getRuntime().availableProcessors() + " maxMemory=" + (Runtime.getRuntime().maxMemory() >> 20) + "M");
        long t0 = System.nanoTime();
        java.nio.file.Path p = java.nio.file.Path.of("/tmp/hello.txt");
        java.nio.file.Files.writeString(p, "written by java through LKL ext4\n");
        System.out.print("read back: " + java.nio.file.Files.readString(p));
        long sum = 0;
        for (int i = 0; i < 50_000_000; i++) sum += i % 7;
        System.out.println("loop sum=" + sum + " in " + (System.nanoTime() - t0) / 1_000_000 + " ms");
        Thread[] ts = new Thread[4];
        for (int i = 0; i < ts.length; i++) { final int id = i; ts[i] = new Thread(() -> System.out.println("thread " + id + " tid ok")); ts[i].start(); }
        for (Thread t : ts) t.join();
        System.out.println("done");
    }
}
