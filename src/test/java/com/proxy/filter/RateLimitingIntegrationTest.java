package com.proxy.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "proxy.health-check.enabled=false"
)
class RateLimitingIntegrationTest {

    private static HttpServer upstreamServer;
    private static int upstreamPort;
    private static final AtomicInteger upstreamHits = new AtomicInteger();

    @LocalServerPort
    private int proxyPort;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeAll
    static void startUpstream() throws IOException {
        upstreamServer = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstreamServer.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstreamServer.createContext("/api", RateLimitingIntegrationTest::handleUpstream);
        upstreamServer.start();
        upstreamPort = upstreamServer.getAddress().getPort();
    }

    @AfterAll
    static void stopUpstream() {
        if (upstreamServer != null) {
            upstreamServer.stop(0);
        }
    }

    @DynamicPropertySource
    static void configureRoute(DynamicPropertyRegistry registry) {
        registry.add("proxy.routes[0].id", () -> "limited-api");
        registry.add("proxy.routes[0].path-prefix", () -> "/api");
        registry.add("proxy.routes[0].upstreams[0]", () -> "http://localhost:" + upstreamPort);
        registry.add("proxy.routes[0].rate-limit-capacity", () -> 5);
        registry.add("proxy.routes[0].rate-limit-refill-per-second", () -> 0);
    }

    @BeforeEach
    void resetMocksAndCounters() {
        upstreamHits.set(0);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Simulated unreachable Redis"));
    }

    private static void handleUpstream(HttpExchange exchange) throws IOException {
        try (exchange) {
            upstreamHits.incrementAndGet();
            byte[] payload = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        }
    }

    @Test
    void fallsBackToInMemoryLimiterAndEnforcesRateLimitsEndToEnd() throws Exception {
        for (int i = 0; i < 5; i++) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + proxyPort + "/api/orders"))
                    .header("X-API-Key", "client-alpha")
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("X-RateLimit-Limit")).contains("5");
            assertThat(response.headers().firstValue("X-RateLimit-Remaining")).contains(String.valueOf(4 - i));
        }
        assertThat(upstreamHits.get()).isEqualTo(5);

        // 6th request for same X-API-Key must be rejected before reaching upstream
        HttpRequest exhaustedRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/orders"))
                .header("X-API-Key", "client-alpha")
                .GET()
                .build();
        HttpResponse<String> rejected = httpClient.send(exhaustedRequest, HttpResponse.BodyHandlers.ofString());

        assertThat(rejected.statusCode()).isEqualTo(429);
        assertThat(rejected.headers().firstValue("X-RateLimit-Limit")).contains("5");
        assertThat(rejected.headers().firstValue("X-RateLimit-Remaining")).contains("0");
        assertThat(rejected.headers().firstValue("Retry-After")).contains("1");
        assertThat(rejected.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        assertThat(upstreamHits.get()).isEqualTo(5);

        JsonNode errorJson = objectMapper.readTree(rejected.body());
        assertThat(errorJson.get("status").asInt()).isEqualTo(429);
        assertThat(errorJson.get("error").asString()).isEqualTo("Too Many Requests");
        assertThat(errorJson.get("path").asString()).isEqualTo("/api/orders");

        // Different X-API-Key has its own independent bucket
        HttpRequest otherClientRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/api/orders"))
                .header("X-API-Key", "client-beta")
                .GET()
                .build();
        HttpResponse<String> otherResponse = httpClient.send(otherClientRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(otherResponse.statusCode()).isEqualTo(200);
        assertThat(otherResponse.headers().firstValue("X-RateLimit-Limit")).contains("5");
        assertThat(otherResponse.headers().firstValue("X-RateLimit-Remaining")).contains("4");
        assertThat(upstreamHits.get()).isEqualTo(6);

        // Actuator endpoints bypass rate limiting
        HttpRequest actuatorRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + "/actuator/health"))
                .GET()
                .build();
        HttpResponse<String> actuatorResponse = httpClient.send(actuatorRequest, HttpResponse.BodyHandlers.ofString());
        assertThat(actuatorResponse.statusCode()).isIn(200, 503);
        assertThat(actuatorResponse.headers().firstValue("X-RateLimit-Limit")).isEmpty();
    }
}
