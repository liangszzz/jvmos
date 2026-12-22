package jkern.kernel;

/**
 * The first Java agent of every run (-javaagent:/formc/jkern-net.jar, a jar that holds only the manifest naming this
 * class): other agents run before main and may open sockets right there (metrics exporters, control channels), so the
 * network has to be up by then.
 */
public final class NetAgent {
    public static void premain(String args) throws Exception {
        Kernel.network();
        Kernel.startLoop();
    }
}
