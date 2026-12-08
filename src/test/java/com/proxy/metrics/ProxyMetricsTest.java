package com.proxy.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.proxy.config.CircuitBreakerProperties;
import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.ratelimit.RateLimiterMode;
import com.proxy.ratelimit.ResilientRateLimiter;
import com.proxy.resilience.CircuitBreaker;
import com.proxy.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ProxyMetricsTest {

    private SimpleMeterRegistry meterRegistry;
    private UpstreamHealthRegistry healthRegistry;
    private CircuitBreakerRegistry circuitBreakerRegistry;
    private ResilientRateLimiter resilientRateLimiter;
    private ProxyMetrics proxyMetrics;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        healthRegistry = new UpstreamHealthRegistry();
        circuitBreakerRegistry = new CircuitBreakerRegistry(new CircuitBreakerProperties(2, Duration.ofSeconds(10)));
        resilientRateLimiter = mock(ResilientRateLimiter.class);
        when(resilientRateLimiter.activeMode()).thenReturn(RateLimiterMode.REDIS);

        ProxyProperties properties = new ProxyProperties(List.of(
                new RouteConfig(
                        "orders",
                        "/orders",
                        List.of("http://localhost:8081/", "http://localhost:8082"),
                        100,
                        50,
                        LoadBalancerStrategy.ROUND_ROBIN
                )
        ));

        proxyMetrics = new ProxyMetrics(
                meterRegistry,
                properties,
                healthRegistry,
                circuitBreakerRegistry,
                resilientRateLimiter
        );
    }

    @Test
    void recordsForwardedRateLimitedAndLatencyMetrics() {
        proxyMetrics.recordForwardedRequest("orders", 200);
        proxyMetrics.recordForwardedRequest("orders", 200);
        proxyMetrics.recordForwardedRequest("orders", 502);
        proxyMetrics.recordRateLimited("orders");

        for (int i = 1; i <= 20; i++) {
            proxyMetrics.recordUpstreamLatency("orders", Duration.ofMillis(i * 5L));
        }

        assertThat(meterRegistry.get("proxy.requests.forwarded").tags("route", "orders", "status", "200").counter().count())
                .isEqualTo(2.0);
        assertThat(meterRegistry.get("proxy.requests.forwarded").tags("route", "orders", "status", "502").counter().count())
                .isEqualTo(1.0);
        assertThat(meterRegistry.get("proxy.requests.rate_limited").tags("route", "orders").counter().count())
                .isEqualTo(1.0);
        assertThat(meterRegistry.get("proxy.upstream.latency").tags("route", "orders").timer().count())
                .isEqualTo(20L);

        assertThat(proxyMetrics.totalForwardedRequests()).isEqualTo(3L);
        assertThat(proxyMetrics.totalRateLimitedRequests()).isEqualTo(1L);
        assertThat(proxyMetrics.totalRequests()).isEqualTo(4L);
        assertThat(proxyMetrics.forwardedRequestsForRoute("orders")).isEqualTo(3L);
        assertThat(proxyMetrics.rateLimitedRequestsForRoute("orders")).isEqualTo(1L);

        // Mean of 5,10,...,100 is 52.5 ms; 95th percentile of 20 items is 95 ms.
        assertThat(proxyMetrics.averageLatencyMs()).isEqualTo(52.5);
        assertThat(proxyMetrics.p95LatencyMs()).isEqualTo(95.0);
    }

    @Test
    void tracksHealthyUpstreamsCircuitBreakerStatesAndRateLimiterModeGauges() {
        assertThat(meterRegistry.get("proxy.upstreams.healthy").gauge().value()).isEqualTo(2.0);
        assertThat(meterRegistry.get("proxy.upstream.health").tag("upstream", "http://localhost:8081").gauge().value())
                .isEqualTo(1.0);
        assertThat(meterRegistry.get("proxy.circuit_breaker.state").tag("upstream", "http://localhost:8081").gauge().value())
                .isEqualTo(0.0);
        assertThat(meterRegistry.get("proxy.rate_limiter.fallback").gauge().value()).isEqualTo(0.0);

        healthRegistry.setHealthy("http://localhost:8081", false);
        assertThat(meterRegistry.get("proxy.upstreams.healthy").gauge().value()).isEqualTo(1.0);
        assertThat(meterRegistry.get("proxy.upstream.health").tag("upstream", "http://localhost:8081").gauge().value())
                .isEqualTo(0.0);

        CircuitBreaker breaker = circuitBreakerRegistry.getOrCreate("http://localhost:8081");
        breaker.recordFailure();
        breaker.recordFailure();
        assertThat(meterRegistry.get("proxy.circuit_breaker.state").tag("upstream", "http://localhost:8081").gauge().value())
                .isEqualTo(2.0);

        when(resilientRateLimiter.activeMode()).thenReturn(RateLimiterMode.IN_MEMORY_FALLBACK);
        assertThat(meterRegistry.get("proxy.rate_limiter.fallback").gauge().value()).isEqualTo(1.0);
    }
}
