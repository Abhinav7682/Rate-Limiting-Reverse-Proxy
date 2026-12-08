package com.proxy.metrics;

import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.metrics.AdminStatsResponse.RouteStats;
import com.proxy.metrics.AdminStatsResponse.UpstreamStats;
import com.proxy.ratelimit.ResilientRateLimiter;
import com.proxy.resilience.CircuitBreaker;
import com.proxy.resilience.CircuitBreakerRegistry;
import java.time.Instant;
import java.util.List;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes live gateway telemetry as JSON at {@code GET /admin/stats}.
 */
@RestController
public class AdminStatsController {

    private final ProxyMetrics proxyMetrics;
    private final ProxyProperties proxyProperties;
    private final UpstreamHealthRegistry healthRegistry;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final ResilientRateLimiter resilientRateLimiter;
    private final Environment environment;

    public AdminStatsController(
            ProxyMetrics proxyMetrics,
            ProxyProperties proxyProperties,
            UpstreamHealthRegistry healthRegistry,
            CircuitBreakerRegistry circuitBreakerRegistry,
            ResilientRateLimiter resilientRateLimiter,
            Environment environment
    ) {
        this.proxyMetrics = proxyMetrics;
        this.proxyProperties = proxyProperties;
        this.healthRegistry = healthRegistry;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.resilientRateLimiter = resilientRateLimiter;
        this.environment = environment;
    }

    @GetMapping(value = "/admin/stats", produces = MediaType.APPLICATION_JSON_VALUE)
    public AdminStatsResponse stats() {
        boolean virtualThreadsEnabled = Boolean.TRUE.equals(
                environment.getProperty("spring.threads.virtual.enabled", Boolean.class, Boolean.FALSE)
        );

        List<RouteStats> routeStats = proxyProperties.routes().stream()
                .map(this::buildRouteStats)
                .toList();

        return new AdminStatsResponse(
                proxyMetrics.totalRequests(),
                proxyMetrics.totalForwardedRequests(),
                proxyMetrics.totalRateLimitedRequests(),
                proxyMetrics.averageLatencyMs(),
                proxyMetrics.p95LatencyMs(),
                resilientRateLimiter.activeMode(),
                virtualThreadsEnabled,
                proxyMetrics.healthyUpstreamCount(),
                proxyMetrics.totalUpstreamCount(),
                routeStats,
                Instant.now()
        );
    }

    private RouteStats buildRouteStats(RouteConfig route) {
        List<UpstreamStats> upstreams = route.upstreams().stream()
                .map(rawUrl -> {
                    String normalized = UpstreamHealthRegistry.normalize(rawUrl);
                    boolean healthy = healthRegistry.isHealthy(normalized);
                    CircuitBreaker breaker = circuitBreakerRegistry.getOrCreate(normalized);
                    return new UpstreamStats(
                            normalized,
                            healthy,
                            breaker.state(),
                            breaker.consecutiveFailures()
                    );
                })
                .toList();

        return new RouteStats(
                route.id(),
                route.pathPrefix(),
                route.loadBalancerStrategy(),
                route.rateLimitCapacity(),
                route.rateLimitRefillPerSecond(),
                proxyMetrics.forwardedRequestsForRoute(route.id()),
                proxyMetrics.rateLimitedRequestsForRoute(route.id()),
                upstreams
        );
    }
}
