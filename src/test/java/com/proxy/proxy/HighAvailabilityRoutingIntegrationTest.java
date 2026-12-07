package com.proxy.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.resilience.CircuitBreakerRegistry;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class HighAvailabilityRoutingIntegrationTest {

    private static TestUpstream rrNode1;
    private static TestUpstream rrNode2;
    private static TestUpstream lcNode1;
    private static TestUpstream lcNode2;
    private static TestUpstream foNode1;
    private static TestUpstream foNode2;
    private static TestUpstream cbNode;

    private static volatile CountDownLatch lcHoldEntered;
    private static volatile CountDownLatch lcReleaseHold;

    @LocalServerPort
    private int proxyPort;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private UpstreamHealthRegistry healthRegistry;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @MockitoBean
    private StringRedisTemplate redisTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeAll
    static void startUpstreams() throws IOException {
        rrNode1 = TestUpstream.start("rr-1");
        rrNode2 = TestUpstream.start("rr-2");
        lcNode1 = TestUpstream.start("lc-1");
        lcNode2 = TestUpstream.start("lc-2");
        foNode1 = TestUpstream.start("fo-1");
        foNode2 = TestUpstream.start("fo-2");
        cbNode = TestUpstream.start("cb-1");
    }

    @AfterAll
    static void stopUpstreams() {
        for (TestUpstream node : List.of(rrNode1, rrNode2, lcNode1, lcNode2, foNode1, foNode2, cbNode)) {
            if (node != null) {
                node.stop();
            }
        }
    }

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("proxy.health-check.enabled", () -> "true");
        registry.add("proxy.health-check.interval", () -> "100ms");
        registry.add("proxy.health-check.timeout", () -> "300ms");
        registry.add("proxy.health-check.path", () -> "/health");
        registry.add("proxy.circuit-breaker.failure-threshold", () -> "3");
        registry.add("proxy.circuit-breaker.cooldown", () -> "300ms");

        registry.add("proxy.routes[0].id", () -> "rr-route");
        registry.add("proxy.routes[0].path-prefix", () -> "/rr");
        registry.add("proxy.routes[0].upstreams[0]", rrNode1::url);
        registry.add("proxy.routes[0].upstreams[1]", rrNode2::url);
        registry.add("proxy.routes[0].rate-limit-capacity", () -> 1000);
        registry.add("proxy.routes[0].load-balancer-strategy", () -> "ROUND_ROBIN");

        registry.add("proxy.routes[1].id", () -> "lc-route");
        registry.add("proxy.routes[1].path-prefix", () -> "/lc");
        registry.add("proxy.routes[1].upstreams[0]", lcNode1::url);
        registry.add("proxy.routes[1].upstreams[1]", lcNode2::url);
        registry.add("proxy.routes[1].rate-limit-capacity", () -> 1000);
        registry.add("proxy.routes[1].load-balancer-strategy", () -> "LEAST_CONNECTIONS");

        registry.add("proxy.routes[2].id", () -> "failover-route");
        registry.add("proxy.routes[2].path-prefix", () -> "/failover");
        registry.add("proxy.routes[2].upstreams[0]", foNode1::url);
        registry.add("proxy.routes[2].upstreams[1]", foNode2::url);
        registry.add("proxy.routes[2].rate-limit-capacity", () -> 1000);
        registry.add("proxy.routes[2].load-balancer-strategy", () -> "ROUND_ROBIN");

        registry.add("proxy.routes[3].id", () -> "cb-route");
        registry.add("proxy.routes[3].path-prefix", () -> "/cb");
        registry.add("proxy.routes[3].upstreams[0]", cbNode::url);
        registry.add("proxy.routes[3].rate-limit-capacity", () -> 1000);
        registry.add("proxy.routes[3].load-balancer-strategy", () -> "ROUND_ROBIN");
    }

    private void stubRedisFallback() {
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Simulated unreachable Redis"));
    }

    @Test
    void roundRobinDistributesRequestsEvenlyAcrossUpstreams() throws Exception {
        stubRedisFallback();
        rrNode1.resetHits();
        rrNode2.resetHits();

        List<String> responders = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            HttpResponse<String> response = get("/rr/items");
            assertThat(response.statusCode()).isEqualTo(200);
            responders.add(objectMapper.readTree(response.body()).get("instance").asString());
        }

        assertThat(responders).containsExactly("rr-1", "rr-2", "rr-1", "rr-2", "rr-1", "rr-2");
        assertThat(rrNode1.hits()).isEqualTo(3);
        assertThat(rrNode2.hits()).isEqualTo(3);
    }

    @Test
    void leastConnectionsRoutesAwayFromInFlightSlowRequest() throws Exception {
        stubRedisFallback();
        lcHoldEntered = new CountDownLatch(1);
        lcReleaseHold = new CountDownLatch(1);

        // Start one slow in-flight request that holds whichever node gets picked first.
        CompletableFuture<HttpResponse<String>> slowFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return get("/lc/hold");
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        assertThat(lcHoldEntered.await(3, TimeUnit.SECONDS)).isTrue();

        // While one node holds the active connection, subsequent fast requests must all route to the other node.
        List<String> fastResponders = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            HttpResponse<String> fastResponse = get("/lc/fast");
            assertThat(fastResponse.statusCode()).isEqualTo(200);
            fastResponders.add(objectMapper.readTree(fastResponse.body()).get("instance").asString());
        }

        assertThat(fastResponders).hasSize(4);
        assertThat(fastResponders.stream().distinct().count()).isEqualTo(1);

        lcReleaseHold.countDown();
        HttpResponse<String> slowResponse = slowFuture.get(3, TimeUnit.SECONDS);
        assertThat(slowResponse.statusCode()).isEqualTo(200);
        String slowInstance = objectMapper.readTree(slowResponse.body()).get("instance").asString();
        assertThat(fastResponders).doesNotContain(slowInstance);
    }

    @Test
    void healthCheckerFailsOverWhenUpstreamStopsRestoresWhenHealthyAndReturns503WhenAllDown() throws Exception {
        stubRedisFallback();

        // Both nodes start healthy and serve requests
        awaitCondition(() -> healthRegistry.isHealthy(foNode1.url()) && healthRegistry.isHealthy(foNode2.url()),
                Duration.ofSeconds(3));

        // Simulate foNode2 failing health check (503) -> automatically excluded by LoadBalancer
        foNode2.setHealthy(false);
        awaitCondition(() -> !healthRegistry.isHealthy(foNode2.url()), Duration.ofSeconds(3));

        foNode1.resetHits();
        foNode2.resetHits();
        for (int i = 0; i < 4; i++) {
            HttpResponse<String> response = get("/failover/ping");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(objectMapper.readTree(response.body()).get("instance").asString()).isEqualTo("fo-1");
        }
        assertThat(foNode1.hits()).isEqualTo(4);
        assertThat(foNode2.hits()).isZero();

        // Restore foNode2 health -> automatically restored into rotation
        foNode2.setHealthy(true);
        awaitCondition(() -> healthRegistry.isHealthy(foNode2.url()), Duration.ofSeconds(3));

        foNode1.resetHits();
        foNode2.resetHits();
        for (int i = 0; i < 4; i++) {
            assertThat(get("/failover/ping").statusCode()).isEqualTo(200);
        }
        assertThat(foNode1.hits()).isEqualTo(2);
        assertThat(foNode2.hits()).isEqualTo(2);

        // Stop foNode2 completely and mark foNode1 unhealthy -> all upstreams down -> 503 JSON error
        foNode2.stop();
        foNode1.setHealthy(false);
        awaitCondition(() -> !healthRegistry.isHealthy(foNode1.url()) && !healthRegistry.isHealthy(foNode2.url()),
                Duration.ofSeconds(3));

        HttpResponse<String> unavailable = get("/failover/ping");
        assertThat(unavailable.statusCode()).isEqualTo(503);
        assertThat(unavailable.headers().firstValue("Content-Type").orElse("")).contains("application/json");
        JsonNode errJson = objectMapper.readTree(unavailable.body());
        assertThat(errJson.get("status").asInt()).isEqualTo(503);
        assertThat(errJson.get("error").asString()).isEqualTo("Service Unavailable");
        assertThat(errJson.get("path").asString()).isEqualTo("/failover/ping");
        assertThat(errJson.get("message").asString()).contains("failover-route");
    }

    @Test
    void circuitBreakerFastFailsWhileOpenAndRecoversAfterCooldown() throws Exception {
        stubRedisFallback();
        cbNode.resetHits();
        cbNode.setFailTraffic(true);

        // 3 consecutive 500 failures trip the circuit breaker to OPEN
        for (int i = 0; i < 3; i++) {
            HttpResponse<String> res = get("/cb/work");
            assertThat(res.statusCode()).isEqualTo(500);
        }
        assertThat(cbNode.hits()).isEqualTo(3);
        assertThat(circuitBreakerRegistry.getOrCreate(cbNode.url()).state()).isEqualTo(CircuitState.OPEN);

        // While OPEN, proxy short-circuits immediately with 503 and does NOT hit cbNode
        HttpResponse<String> fastFail = get("/cb/work");
        assertThat(fastFail.statusCode()).isEqualTo(503);
        assertThat(cbNode.hits()).isEqualTo(3);
        JsonNode fastFailJson = objectMapper.readTree(fastFail.body());
        assertThat(fastFailJson.get("status").asInt()).isEqualTo(503);
        assertThat(fastFailJson.get("error").asString()).isEqualTo("Service Unavailable");

        // Restore upstream and wait for 300ms cooldown -> HALF_OPEN probe succeeds -> CLOSED
        cbNode.setFailTraffic(false);
        Thread.sleep(360);

        HttpResponse<String> probeResponse = get("/cb/work");
        assertThat(probeResponse.statusCode()).isEqualTo(200);
        assertThat(cbNode.hits()).isEqualTo(4);
        assertThat(circuitBreakerRegistry.getOrCreate(cbNode.url()).state()).isEqualTo(CircuitState.CLOSED);

        HttpResponse<String> normalResponse = get("/cb/work");
        assertThat(normalResponse.statusCode()).isEqualTo(200);
        assertThat(cbNode.hits()).isEqualTo(5);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + proxyPort + path))
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, Duration timeout)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static final class TestUpstream {
        private final String instanceId;
        private final HttpServer server;
        private final int port;
        private final AtomicInteger requestHits = new AtomicInteger();
        private final AtomicBoolean healthy = new AtomicBoolean(true);
        private final AtomicBoolean failTraffic = new AtomicBoolean(false);
        private final AtomicBoolean stopped = new AtomicBoolean(false);

        private TestUpstream(String instanceId, HttpServer server) {
            this.instanceId = instanceId;
            this.server = server;
            this.port = server.getAddress().getPort();
        }

        static TestUpstream start(String instanceId) throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            TestUpstream upstream = new TestUpstream(instanceId, server);
            server.createContext("/health", upstream::handleHealth);
            server.createContext("/", upstream::handleTraffic);
            server.start();
            return upstream;
        }

        String url() {
            return "http://localhost:" + port;
        }

        int hits() {
            return requestHits.get();
        }

        void resetHits() {
            requestHits.set(0);
        }

        void setHealthy(boolean value) {
            healthy.set(value);
        }

        void setFailTraffic(boolean value) {
            failTraffic.set(value);
        }

        void stop() {
            if (stopped.compareAndSet(false, true)) {
                server.stop(0);
            }
        }

        private void handleHealth(HttpExchange exchange) throws IOException {
            try (exchange) {
                int status = healthy.get() ? 200 : 503;
                byte[] bytes = ("{\"status\":" + (healthy.get() ? "\"UP\"" : "\"DOWN\"") + "}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            }
        }

        private void handleTraffic(HttpExchange exchange) throws IOException {
            try (exchange) {
                requestHits.incrementAndGet();
                String path = exchange.getRequestURI().getPath();
                if ("/lc/hold".equals(path) && lcHoldEntered != null && lcReleaseHold != null) {
                    lcHoldEntered.countDown();
                    try {
                        lcReleaseHold.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (failTraffic.get()) {
                    byte[] err = "{\"error\":\"upstream-failure\"}".getBytes(StandardCharsets.UTF_8);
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
    }
}
