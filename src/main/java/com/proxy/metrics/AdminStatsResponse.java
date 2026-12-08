package com.proxy.metrics;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.ratelimit.RateLimiterMode;
import com.proxy.resilience.CircuitState;
import java.time.Instant;
import java.util.List;

/**
 * Live telemetry payload returned by {@code GET /admin/stats}.
 */
public record AdminStatsResponse(
        long totalRequests,
        long forwardedRequests,
        long rateLimitedCount,
        double averageLatencyMs,
        double p95LatencyMs,
        RateLimiterMode rateLimiterMode,
        boolean virtualThreadsEnabled,
        int healthyUpstreams,
        int totalUpstreams,
        List<RouteStats> routes,
        Instant timestamp
) {

    public record RouteStats(
            String id,
            String pathPrefix,
            LoadBalancerStrategy loadBalancerStrategy,
            int rateLimitCapacity,
            int rateLimitRefillPerSecond,
            long forwardedRequests,
            long rateLimitedCount,
            List<UpstreamStats> upstreams
    ) {
    }

    public record UpstreamStats(
            String url,
            boolean healthy,
            CircuitState circuitBreakerState,
            int consecutiveFailures
    ) {
    }
}
