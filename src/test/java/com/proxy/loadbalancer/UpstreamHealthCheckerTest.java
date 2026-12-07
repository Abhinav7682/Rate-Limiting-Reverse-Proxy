package com.proxy.loadbalancer;

import static org.assertj.core.api.Assertions.assertThat;

import com.proxy.config.HealthCheckProperties;
import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.config.RestClientConfig;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class UpstreamHealthCheckerTest {

    private HttpServer serverOne;
    private HttpServer serverTwo;

    @AfterEach
    void tearDown() {
        if (serverOne != null) {
            serverOne.stop(0);
        }
        if (serverTwo != null) {
            serverTwo.stop(0);
        }
    }

    @Test
    void marksFailingAndTimedOutUpstreamsUnhealthyAndRestoresOnRecovery() throws IOException {
        AtomicInteger serverOneStatus = new AtomicInteger(200);
        AtomicInteger serverTwoDelayMs = new AtomicInteger(0);

        serverOne = startHealthServer(serverOneStatus, new AtomicInteger(0));
        serverTwo = startHealthServer(new AtomicInteger(200), serverTwoDelayMs);

        String urlOne = "http://localhost:" + serverOne.getAddress().getPort();
        String urlTwo = "http://localhost:" + serverTwo.getAddress().getPort();

        HealthCheckProperties hcProps = new HealthCheckProperties(
                true, Duration.ofSeconds(5), Duration.ofMillis(200), "/health"
        );
        ProxyProperties proxyProps = new ProxyProperties(List.of(
                new RouteConfig("api", "/api", List.of(urlOne, urlTwo), 10, 5, LoadBalancerStrategy.ROUND_ROBIN)
        ));
        RestClient healthClient = new RestClientConfig().healthCheckRestClient(RestClient.builder(), hcProps);
        UpstreamHealthRegistry registry = new UpstreamHealthRegistry();
        UpstreamHealthChecker checker = new UpstreamHealthChecker(proxyProps, hcProps, healthClient, registry);

        // Both healthy initially and after 200 OK probe
        checker.probeAllUpstreams();
        assertThat(registry.isHealthy(urlOne)).isTrue();
        assertThat(registry.isHealthy(urlTwo)).isTrue();

        // Fail serverOne with 503 and make serverTwo exceed 200ms probe timeout
        serverOneStatus.set(503);
        serverTwoDelayMs.set(450);
        checker.probeAllUpstreams();
        assertThat(registry.isHealthy(urlOne)).isFalse();
        assertThat(registry.isHealthy(urlTwo)).isFalse();

        // Restore both nodes -> health checker restores them to healthy
        serverOneStatus.set(200);
        serverTwoDelayMs.set(0);
        checker.probeAllUpstreams();
        assertThat(registry.isHealthy(urlOne)).isTrue();
        assertThat(registry.isHealthy(urlTwo)).isTrue();
    }

    private static HttpServer startHealthServer(AtomicInteger statusCode, AtomicInteger delayMs) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/health", exchange -> {
            try (exchange) {
                int delay = delayMs.get();
                if (delay > 0) {
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                int status = statusCode.get();
                byte[] body = ("{\"status\":" + status + "}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
        });
        server.start();
        return server;
    }
}
