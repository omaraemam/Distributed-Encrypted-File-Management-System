import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.time.LocalDateTime;

public class LbServer {
    public static void main(String[] args) throws Exception {
        int port = 1234;
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);

        // /ping → print to console and return "ok"
        server.createContext("/ping", LbServer::handlePing);

        // default root handler (optional)
        server.createContext("/", exchange -> {
            byte[] body = "LB alive".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
        });

        server.setExecutor(null); // default executor
        System.out.println("[LB] HTTP server listening on 0.0.0.0:" + port);
        server.start();
    }

    private static void handlePing(HttpExchange exchange) throws IOException {
        String msg = "[LB] Received /ping at " + LocalDateTime.now();
        System.out.println(msg); // THIS prints to container console/logs

        byte[] body = "pong".getBytes();
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) { os.write(body); }
    }
}
