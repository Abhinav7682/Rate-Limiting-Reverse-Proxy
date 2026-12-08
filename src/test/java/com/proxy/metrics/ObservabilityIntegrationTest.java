package com.proxy.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.ratelimit.RateLimiterMode;
import com.proxy.resilience.CircuitState;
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
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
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
class ObservabilityIntegrationTest {

    private static HttpServer upstream1;
    private static HttpServer upstream2;
    private static int port1;
    private static int port2;
    private static final AtomicBoolean upstream2Fail = new AtomicBoolean(false);

    @LocalServerPort
    private int proxyPort;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UpstreamHealthRegistry healthRegistry;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeAll
    static void startUpstreams() throws IOException {
        upstream1 = startUpstream("node-1", new AtomicBoolean(false));
        upstream2 = startUpstream("node-2", upstream2Fail);
        port1 = upstream1.getAddress().getPort();
        port2 = upstream2.getAddress().getPort();
    }

    @AfterAll
    static void stopUpstreams() {
        if (upstream1 != null) {
            upstream1.stop(0);
        }
        if (upstream2 != null) {
            upstream2.stop(0);
        }
    }

    private static HttpServer startUpstream(String instanceId, AtomicBoolean failFlag) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api", exchange -> handleRequest(exchange, instanceId, failFlag));
        server.start();
        return server;
    }

    private static void handleRequest(HttpExchange exchange, String instanceId, AtomicBoolean failFlag) throws IOException {
        try (exchange) {
            if (failFlag.get()) {
                byte[] err = "{\"error\":\"boom\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(500, err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }
            byte[] body = ("{\"instance\":\"" + instanceId + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("proxy.circuit-breaker.failure-threshold", () -> "2");
        registry.add("proxy.circuit-breaker.cooldown", () -> "30s");

        registry.add("proxy.routes[0].id", () -> "obs-api");
        registry.add("proxy.routes[0].path-prefix", () -> "/api");
        registry.add("proxy.routes[0].upstreams[0]", () -> "http://localhost:" + port1);
        registry.add("proxy.routes[0].upstreams[1]", () -> "http://localhost:" + port2);
        registry.add("proxy.routes[0].rate-limit-capacity", () -> "3");
        registry.add("proxy.routes[0].rate-limit-refill-per-second", () -> "0");
        registry.add("proxy.routes[0].load-balancer-strategy", () -> "ROUND_ROBIN");
    }

    @Test
    void exposesActuatorMetricsAdminStatsAndMonochromeDashboard() throws Exception {
        // 1. Trigger 2 successful forwarded requests via Redis mode
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, 3L, 2L, 0L));

        assertThat(get("/api/ping", "obs-redis").statusCode()).isEqualTo(200);
        assertThat(get("/api/ping", "obs-redis").statusCode()).isEqualTo(200);

        JsonNode redisStats = getJson("/admin/stats");
        assertThat(redisStats.get("rateLimiterMode").asString()).isEqualTo(RateLimiterMode.REDIS.name());
        assertThat(redisStats.get("virtualThreadsEnabled").asBoolean()).isTrue();

        // 2. Simulate Redis failure -> IN_MEMORY_FALLBACK + trip upstream2 circuit breaker + trigger 429
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Simulated Redis outage"));

        // Mark upstream1 unhealthy temporarily so requests route deterministically to upstream2 and trip its breaker
        String url1 = "http://localhost:" + port1;
        String url2 = "http://localhost:" + port2;
        healthRegistry.setHealthy(url1, false);
        upstream2Fail.set(true);

        // Client key "obs-fallback" has capacity 3: 2 failures (500) + 1 fast-fail (503) + 1 rate-limited (429)
        assertThat(get("/api/work", "obs-fallback").statusCode()).isEqualTo(500);
        assertThat(get("/api/work", "obs-fallback").statusCode()).isEqualTo(500);
        assertThat(get("/api/work", "obs-fallback").statusCode()).isEqualTo(503);
        assertThat(get("/api/work", "obs-fallback").statusCode()).isEqualTo(429);

        // 3. Verify /admin/stats payload reflects live gateway state
        JsonNode stats = getJson("/admin/stats");
        assertThat(stats.get("forwardedRequests").asLong()).isEqualTo(5L);
        assertThat(stats.get("rateLimitedCount").asLong()).isEqualTo(1L);
        assertThat(stats.get("totalRequests").asLong()).isEqualTo(6L);
        assertThat(stats.get("averageLatencyMs").asDouble()).isGreaterThanOrEqualTo(0.0);
        assertThat(stats.get("p95LatencyMs").asDouble()).isGreaterThanOrEqualTo(stats.get("averageLatencyMs").asDouble());
        assertThat(stats.get("rateLimiterMode").asString()).isEqualTo(RateLimiterMode.IN_MEMORY_FALLBACK.name());
        assertThat(stats.get("virtualThreadsEnabled").asBoolean()).isTrue();
        assertThat(stats.get("healthyUpstreams").asInt()).isEqualTo(1);
        assertThat(stats.get("totalUpstreams").asInt()).isEqualTo(2);
        assertThat(stats.hasNonNull("timestamp")).isTrue();

        JsonNode routeNode = stats.get("routes").get(0);
        assertThat(routeNode.get("id").asString()).isEqualTo("obs-api");
        assertThat(routeNode.get("forwardedRequests").asLong()).isEqualTo(5L);
        assertThat(routeNode.get("rateLimitedCount").asLong()).isEqualTo(1L);

        JsonNode upstreamNodes = routeNode.get("upstreams");
        assertThat(upstreamNodes.size()).isEqualTo(2);
        assertThat(upstreamNodes.get(0).get("url").asString()).isEqualTo(url1);
        assertThat(upstreamNodes.get(0).get("healthy").asBoolean()).isFalse();
        assertThat(upstreamNodes.get(0).get("circuitBreakerState").asString()).isEqualTo(CircuitState.CLOSED.name());

        assertThat(upstreamNodes.get(1).get("url").asString()).isEqualTo(url2);
        assertThat(upstreamNodes.get(1).get("healthy").asBoolean()).isTrue();
        assertThat(upstreamNodes.get(1).get("circuitBreakerState").asString()).isEqualTo(CircuitState.OPEN.name());
        assertThat(upstreamNodes.get(1).get("consecutiveFailures").asInt()).isEqualTo(2);

        // 4. Verify Actuator endpoints expose required Micrometer metrics
        JsonNode actuatorIndex = getJson("/actuator/metrics");
        List<String> metricNames = new java.util.ArrayList<>();
        actuatorIndex.get("names").forEach(n -> metricNames.add(n.asString()));
        assertThat(metricNames).contains(
                "proxy.requests.forwarded",
                "proxy.requests.rate_limited",
                "proxy.upstream.latency",
                "proxy.upstreams.healthy",
                "proxy.circuit_breaker.state"
        );

        JsonNode forwardedMetric = getJson("/actuator/metrics/proxy.requests.forwarded?tag=route:obs-api&tag=status:200");
        assertThat(forwardedMetric.get("measurements").get(0).get("value").asDouble()).isEqualTo(2.0);

        JsonNode rateLimitedMetric = getJson("/actuator/metrics/proxy.requests.rate_limited?tag=route:obs-api");
        assertThat(rateLimitedMetric.get("measurements").get(0).get("value").asDouble()).isEqualTo(1.0);

        JsonNode latencyMetric = getJson("/actuator/metrics/proxy.upstream.latency?tag=route:obs-api");
        assertThat(latencyMetric.get("measurements").get(0).get("value").asDouble()).isEqualTo(4.0);

        JsonNode healthyMetric = getJson("/actuator/metrics/proxy.upstreams.healthy");
        assertThat(healthyMetric.get("measurements").get(0).get("value").asDouble()).isEqualTo(1.0);

        JsonNode cbMetric = getJson("/actuator/metrics/proxy.circuit_breaker.state?tag=upstream:" + url2);
        assertThat(cbMetric.get("measurements").get(0).get("value").asDouble()).isEqualTo(2.0);

        // 5. Verify /dashboard serves HTML without being rate-limited or shadowed by ProxyController
        HttpResponse<String> dashboardResponse = get("/dashboard", null);
        assertThat(dashboardResponse.statusCode()).isEqualTo(200);
        assertThat(dashboardResponse.headers().firstValue("Content-Type").orElse("")).contains("text/html");
        assertThat(dashboardResponse.headers().firstValue("X-RateLimit-Limit")).isEmpty();
        assertThat(dashboardResponse.body())
                .contains("cdn.tailwindcss.com")
                .contains("/admin/stats")
                .contains("Reverse Proxy Telemetry");
    }

    private HttpResponse<String> get(String path, String apiKey) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + path))
                .GET();
        if (apiKey != null) {
            builder.header("X-API-Key", apiKey);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode getJson(String path) throws IOException, InterruptedException {
        HttpResponse<String> response = get(path, null);
        assertThat(response.statusCode()).isEqualTo(200);
        return objectMapper.readTree(response.body());
    }
}
