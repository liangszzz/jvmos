package jkern.api;

/**
 * Capabilities handed to one application. Holding this object is the only way to reach kernel
 * services; the policy (which ports an app may serve) is decided by the kernel, not by the app.
 */
public interface Caps {
    String appName();

    /** Serve HTTP on a TCP port. Throws SecurityException if the port was not granted. */
    void serveHttp(int port, HttpHandler handler);

    /** Kernel log, attributed to this app. */
    void log(String msg);

    interface HttpHandler {
        /** Returns the response body for a GET path; null means 404. Runs on the kernel's packet loop. */
        byte[] get(String path);
    }
}
