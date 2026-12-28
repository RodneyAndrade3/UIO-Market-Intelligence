package ec.uio.audit.runtime;

import com.sun.net.httpserver.HttpServer;
import io.grpc.Server;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/** The host publishes this port exclusively on 127.0.0.1, independently of private gRPC. */
public final class Readiness {
    private static final String PATH = "/actuator/health/readiness";

    private Readiness() {}

    static HttpServer start(Server service, Journal[] stores) throws IOException {
        var http = HttpServer.create(new InetSocketAddress("0.0.0.0", 8080), 4);
        http.createContext(PATH, exchange -> {
            try (exchange) {
                if (!exchange.getRequestMethod().equals("GET") || !exchange.getRequestURI().toString().equals(PATH)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                boolean ready;
                try {
                    for (var store : stores) store.execute((view, at) -> null);
                    ready = !service.isShutdown();
                } catch (RuntimeException unavailable) {
                    ready = false;
                }
                byte[] status = (ready ? "{\"status\":\"UP\"}" : "{\"status\":\"DOWN\"}")
                        .getBytes(StandardCharsets.US_ASCII);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(ready ? 200 : 503, status.length);
                exchange.getResponseBody().write(status);
            }
        });
        http.start();
        return http;
    }

    public static void main(String[] args) throws IOException {
        var probe = (HttpURLConnection) URI.create("http://127.0.0.1:8080" + PATH).toURL().openConnection();
        probe.setConnectTimeout(1000);
        probe.setReadTimeout(3000);
        probe.setInstanceFollowRedirects(false);
        try {
            if (probe.getResponseCode() != 200) throw new IOException("Not ready");
        } finally {
            probe.disconnect();
        }
    }
}
