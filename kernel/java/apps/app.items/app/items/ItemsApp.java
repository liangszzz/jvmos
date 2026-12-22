package app.items;

import jkern.api.App;
import jkern.api.Caps;

import java.nio.charset.StandardCharsets;

/** Same catalogue and JSON as V6Server (form A/B benchmark), served through the Java kernel path. */
public final class ItemsApp implements App {
    static final String[] NAMES = new String[10_000];
    static { for (int i = 0; i < NAMES.length; i++) NAMES[i] = "item-" + i + "-" + Integer.toHexString(i * 2654435761L > 0 ? i * 31 : i); }

    public void start(Caps caps) {
        caps.serveHttp(8080, path -> {
            if (!path.startsWith("/item")) return null;
            int id = 0, p = path.indexOf("id=");
            if (p >= 0) for (p += 3; p < path.length() && Character.isDigit(path.charAt(p)); p++) id = id * 10 + (path.charAt(p) - '0');
            id = Math.floorMod(id, NAMES.length);
            return ("{\"id\":" + id + ",\"name\":\"" + NAMES[id] + "\",\"price\":" + (id % 997) / 10.0 + "}").getBytes(StandardCharsets.US_ASCII);
        });
        caps.log("serving /item on 8080");
    }
}
