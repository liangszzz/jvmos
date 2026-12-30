import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** An ordinary HTTP application (the JDK's own server, a virtual thread per request): / says where it runs, POST /echo sends the body back. */
public class HttpHello {
    public static void main(String[] a) throws Exception {
        AtomicLong n = new AtomicLong();
        HttpServer s = HttpServer.create(new InetSocketAddress(8080), 0);
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.createContext("/", x -> {
            byte[] b = ("Hello from " + System.getProperty("os.arch") + ", " + System.getProperty("os.version") + ", request "
                    + n.incrementAndGet() + "\n").getBytes();
            x.sendResponseHeaders(200, b.length);
            try (var o = x.getResponseBody()) { o.write(b); }
        });
        s.createContext("/echo", x -> {
            byte[] b = x.getRequestBody().readAllBytes();
            x.sendResponseHeaders(200, b.length == 0 ? -1 : b.length);
            try (var o = x.getResponseBody()) { o.write(b); }
        });
        s.start();
        System.out.println("HTTP server on port 8080");
    }
}
