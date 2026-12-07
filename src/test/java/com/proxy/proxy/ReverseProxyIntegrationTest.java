package com.proxy.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "proxy.health-check.enabled=false"
)
class ReverseProxyIntegrationTest {

    private static HttpServer upstreamServer;
    private static int upstreamPort;
    private static final AtomicReference<RecordedRequest> lastRequest = new AtomicReference<>();

    @LocalServerPort
    private int proxyPort;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeAll
    static void startEmbeddedUpstream() throws IOException {
        upstreamServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstreamServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstreamServer.createContext("/api", ReverseProxyIntegrationTest::handleUpstreamRequest);
        upstreamServer.start();
        upstreamPort = upstreamServer.getAddress().getPort();
    }

    @AfterAll
    static void stopEmbeddedUpstream() {
        if (upstreamServer != null) {
            upstreamServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void configureProxyRoutes(DynamicPropertyRegistry registry) {
        registry.add("proxy.routes[0].id", () -> "test-api");
        registry.add("proxy.routes[0].path-prefix", () -> "/api");
        registry.add("proxy.routes[0].upstreams[0]", () -> "http://localhost:" + upstreamPort);
    }

    private static void handleUpstreamRequest(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] reqBody = exchange.getRequestBody().readAllBytes();
            String bodyText = new String(reqBody, StandardCharsets.UTF_8);
            String path = exchange.getRequestURI().getPath();
            String rawQuery = exchange.getRequestURI().getRawQuery();

            lastRequest.set(new RecordedRequest(
                    exchange.getRequestMethod(),
                    path,
                    rawQuery,
                    Map.copyOf(exchange.getRequestHeaders()),
                    bodyText
            ));

            if ("/api/error/503".equals(path)) {
                byte[] errBytes = "{\"upstream\":\"unavailable\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.getResponseHeaders().set("X-Upstream-Error", "yes");
                exchange.sendResponseHeaders(503, errBytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(errBytes);
                }
                return;
            }

            int status = "POST".equals(exchange.getRequestMethod()) ? 201 : 200;
            String responseJson = "{\"method\":\"" + exchange.getRequestMethod() + "\","
                    + "\"path\":\"" + path + "\","
                    + "\"query\":" + (rawQuery == null ? "null" : "\"" + rawQuery + "\"") + ","
                    + "\"echoBody\":\"" + bodyText.replace("\"", "\\\"") + "\"}";
            byte[] respBytes = responseJson.getBytes(StandardCharsets.UTF_8);

            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("X-Upstream-Response", "preserved-value");
            exchange.getResponseHeaders().add("Connection", "X-Upstream-Hop");
            exchange.getResponseHeaders().set("X-Upstream-Hop", "must-be-stripped");
            exchange.sendResponseHeaders(status, respBytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(respBytes);
            }
        }
    }

    @Test
    void forwardsGetWithQueryParamsAndHeadersWhileFilteringUpstreamHopByHopHeaders() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/items?q=hello%20world&tag=a&tag=b"))
                .header("X-Trace-Id", "trace-123")
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("X-Upstream-Response")).contains("preserved-value");
        assertThat(response.headers().firstValue("X-Upstream-Hop")).isEmpty();

        JsonNode json = objectMapper.readTree(response.body());
        assertThat(json.get("method").asString()).isEqualTo("GET");
        assertThat(json.get("path").asString()).isEqualTo("/api/items");
        assertThat(json.get("query").asString()).isEqualTo("q=hello%20world&tag=a&tag=b");

        RecordedRequest recorded = lastRequest.get();
        assertThat(recorded.headers().get("X-trace-id")).containsExactly("trace-123");
    }

    @Test
    void stripsIncomingHopByHopHeadersBeforeForwardingToUpstream() throws Exception {
        try (Socket socket = new Socket("localhost", proxyPort)) {
            String rawRequest = "GET /api/hop-check HTTP/1.1\r\n"
                    + "Host: localhost:" + proxyPort + "\r\n"
                    + "Connection: close, X-Client-Hop\r\n"
                    + "X-Client-Hop: must-be-stripped\r\n"
                    + "Proxy-Authorization: secret-token\r\n"
                    + "X-Forwarded-Custom: keep-me\r\n"
                    + "\r\n";
            socket.getOutputStream().write(rawRequest.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String statusLine = reader.readLine();
            assertThat(statusLine).contains("200");
            // Drain response until socket closes (Connection: close)
            while (reader.readLine() != null) {
                // drain
            }
        }

        RecordedRequest recorded = lastRequest.get();
        assertThat(recorded.path()).isEqualTo("/api/hop-check");
        assertThat(recorded.headers().get("X-forwarded-custom")).containsExactly("keep-me");
        assertThat(recorded.headers().get("X-client-hop")).isNull();
        assertThat(recorded.headers().get("Proxy-authorization")).isNull();
    }

    @Test
    void forwardsPostWithRequestAndResponseBodiesAndStatusCode() throws Exception {
        String payload = "{\"name\":\"widget\",\"qty\":3}";
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/orders"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(201);
        JsonNode json = objectMapper.readTree(response.body());
        assertThat(json.get("method").asString()).isEqualTo("POST");
        assertThat(json.get("path").asString()).isEqualTo("/api/orders");
        assertThat(json.get("echoBody").asString()).isEqualTo(payload);
    }

    @Test
    void forwardsPutAndDeleteRequests() throws Exception {
        String putPayload = "{\"status\":\"updated\"}";
        HttpRequest putRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/orders/99"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(putPayload))
                .build();

        HttpResponse<String> putResponse = httpClient.send(putRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(putResponse.statusCode()).isEqualTo(200);
        JsonNode putJson = objectMapper.readTree(putResponse.body());
        assertThat(putJson.get("method").asString()).isEqualTo("PUT");
        assertThat(putJson.get("path").asString()).isEqualTo("/api/orders/99");
        assertThat(putJson.get("echoBody").asString()).isEqualTo(putPayload);

        HttpRequest deleteRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/orders/99?force=true"))
                .DELETE()
                .build();

        HttpResponse<String> deleteResponse = httpClient.send(deleteRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(deleteResponse.statusCode()).isEqualTo(200);
        JsonNode deleteJson = objectMapper.readTree(deleteResponse.body());
        assertThat(deleteJson.get("method").asString()).isEqualTo("DELETE");
        assertThat(deleteJson.get("query").asString()).isEqualTo("force=true");
    }

    @Test
    void preservesUpstreamErrorStatusCodesAndBody() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/error/503"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("X-Upstream-Error")).contains("yes");
        assertThat(response.body()).isEqualTo("{\"upstream\":\"unavailable\"}");
    }

    @Test
    void returns404JsonErrorForUnmatchedRoute() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/unknown/resource"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        JsonNode json = objectMapper.readTree(response.body());
        assertThat(json.get("status").asInt()).isEqualTo(404);
        assertThat(json.get("error").asString()).isEqualTo("Not Found");
        assertThat(json.get("path").asString()).isEqualTo("/unknown/resource");
        assertThat(json.get("message").asString()).contains("/unknown/resource");
    }

    @Test
    void actuatorHealthEndpointIsNotShadowedByProxyController() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/actuator/health"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isIn(200, 503);
        JsonNode json = objectMapper.readTree(response.body());
        assertThat(json.has("status")).isTrue();
    }

    private record RecordedRequest(
            String method,
            String path,
            String rawQuery,
            Map<String, java.util.List<String>> headers,
            String body
    ) {
    }
}
