import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * Standalone single-file Java 21 virtual-thread mock upstream server.
 * Run with: {@code java tools/MockUpstream.java 8081}
 */
public final class MockUpstream {

    private MockUpstream() {
    }

    public static void main(String[] args) throws IOException {
        int port = parsePort(args);
        String instanceId = args.length > 1 && !args[1].isBlank() ? args[1] : "upstream-" + port;

        HttpServer server = HttpServer.create(new InetSocketAddress(port), 1024);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());

        server.createContext("/health", exchange -> handleHealth(exchange, instanceId));
        server.createContext("/api", exchange -> handleApi(exchange, instanceId));

        server.start();
        System.out.printf("MockUpstream [%s] listening on http://localhost:%d (virtual threads enabled)%n",
                instanceId, port);
    }

    private static int parsePort(String[] args) {
        if (args.length == 0) {
            return 8081;
        }
        try {
            int port = Integer.parseInt(args[0]);
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Port out of range: " + port);
            }
            return port;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("Usage: java tools/MockUpstream.java <port> [instanceId]", ex);
        }
    }

    private static void handleHealth(HttpExchange exchange, String instanceId) throws IOException {
        try (exchange) {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"error\":\"Method Not Allowed\"}");
                return;
            }
            String payload = "{\"status\":\"UP\",\"instanceId\":" + jsonString(instanceId) + "}";
            sendJson(exchange, 200, payload);
        }
    }

    private static void handleApi(HttpExchange exchange, String instanceId) throws IOException {
        try (exchange) {
            URI requestUri = exchange.getRequestURI();
            String path = requestUri.getPath();
            if (!"/api".equals(path) && !path.startsWith("/api/")) {
                sendJson(exchange, 404, "{\"error\":\"Not Found\"}");
                return;
            }

            long delayMs = extractDelayMs(requestUri.getRawQuery());
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    sendJson(exchange, 503, "{\"error\":\"Interrupted during simulated delay\"}");
                    return;
                }
            }

            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            String body = new String(requestBytes, StandardCharsets.UTF_8);
            String json = buildEchoJson(
                    instanceId,
                    exchange.getRequestMethod(),
                    path,
                    requestUri.getRawQuery(),
                    exchange.getRequestHeaders(),
                    body
            );
            sendJson(exchange, 200, json);
        }
    }

    private static long extractDelayMs(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return 0;
        }
        for (String param : rawQuery.split("&")) {
            int idx = param.indexOf('=');
            if (idx > 0 && "delayMs".equals(param.substring(0, idx))) {
                try {
                    return Math.max(0, Long.parseLong(param.substring(idx + 1)));
                } catch (NumberFormatException ignored) {
                    return 0;
                }
            }
        }
        return 0;
    }

    private static String buildEchoJson(
            String instanceId,
            String method,
            String path,
            String query,
            Headers headers,
            String body
    ) {
        String headersJson = headers.entrySet().stream()
                .sorted(Map.Entry.comparingByKey(String.CASE_INSENSITIVE_ORDER))
                .map(entry -> jsonString(entry.getKey()) + ":" + jsonStringList(entry.getValue()))
                .collect(Collectors.joining(",", "{", "}"));

        return "{"
                + "\"instanceId\":" + jsonString(instanceId) + ","
                + "\"method\":" + jsonString(method) + ","
                + "\"path\":" + jsonString(path) + ","
                + "\"query\":" + (query == null ? "null" : jsonString(query)) + ","
                + "\"headers\":" + headersJson + ","
                + "\"body\":" + jsonString(body)
                + "}";
    }

    private static String jsonStringList(List<String> values) {
        return values.stream()
                .map(MockUpstream::jsonString)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            switch (ch) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        sb.append(String.format("\\u%04x", (int) ch));
                    } else {
                        sb.append(ch);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
