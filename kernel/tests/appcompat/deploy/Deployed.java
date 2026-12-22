import com.sun.net.httpserver.HttpServer;

import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** What deploy-test.sh puts on an application disk: reports what reached it. */
public class Deployed {
    public static void main(String[] args) throws Exception {
        var props = new Properties();
        var conf = Path.of("/deploy/config/app.properties");
        if (Files.exists(conf)) try (var in = new FileInputStream(conf.toFile())) { props.load(in); }
        var secret = Path.of("/deploy/secrets/token");
        var s = HttpServer.create(new InetSocketAddress(8080), 0);
        s.createContext("/", x -> {
            byte[] b = ("greeting=" + props.getProperty("greeting") + " env=" + System.getenv("API_KEY") + " file="
                    + (Files.exists(secret) ? Files.readString(secret).strip() : null) + " opt=" + System.getProperty("demo.opt")).getBytes();
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        s.start();
        System.out.println("DEPLOYED");
    }
}
