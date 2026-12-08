package com.proxy.metrics;

import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.ratelimit.RateLimiterMode;
import com.proxy.ratelimit.ResilientRateLimiter;
import com.proxy.resilience.CircuitBreakerRegistry;
import com.proxy.resilience.CircuitState;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.stereotype.Component;

/**
 * Central Micrometer instrumentation and live telemetry aggregator for the reverse proxy.
 */
@Component
public class ProxyMetrics {

    private static final int LATENCY_WINDOW_SIZE = 2048;

    private final MeterRegistry meterRegistry;
    private final UpstreamHealthRegistry healthRegistry;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final List<String> configuredUpstreams;

    private final ConcurrentHashMap<RouteStatusKey, Counter> forwardedCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Counter> rateLimitedCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Timer> latencyTimers = new ConcurrentHashMap<>();

    private final LongAdder totalForwardedRequests = new LongAdder();
    private final LongAdder totalRateLimitedRequests = new LongAdder();
    private final ConcurrentHashMap<String, LongAdder> forwardedByRoute = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, LongAdder> rateLimitedByRoute = new ConcurrentHashMap<>();
    private final LatencyTracker latencyTracker = new LatencyTracker(LATENCY_WINDOW_SIZE);

    public ProxyMetrics(
            MeterRegistry meterRegistry,
            ProxyProperties proxyProperties,
            UpstreamHealthRegistry healthRegistry,
            CircuitBreakerRegistry circuitBreakerRegistry,
            ResilientRateLimiter resilientRateLimiter
    ) {
        this.meterRegistry = meterRegistry;
        this.healthRegistry = healthRegistry;
        this.circuitBreakerRegistry = circuitBreakerRegistry;

        Set<String> uniqueUpstreams = new LinkedHashSet<>();
        for (RouteConfig route : proxyProperties.routes()) {
            for (String upstream : route.upstreams()) {
                uniqueUpstreams.add(UpstreamHealthRegistry.normalize(upstream));
            }
        }
        this.configuredUpstreams = List.copyOf(uniqueUpstreams);

        Gauge.builder("proxy.upstreams.healthy", this, ProxyMetrics::healthyUpstreamCount)
                .description("Number of configured upstreams currently marked healthy")
                .register(meterRegistry);

        Gauge.builder(
                        "proxy.rate_limiter.fallback",
                        resilientRateLimiter,
                        limiter -> limiter.activeMode() == RateLimiterMode.IN_MEMORY_FALLBACK ? 1.0 : 0.0
                )
                .description("Rate limiter mode indicator (0 = REDIS, 1 = IN_MEMORY_FALLBACK)")
                .register(meterRegistry);

        for (String upstream : configuredUpstreams) {
            circuitBreakerRegistry.getOrCreate(upstream);

            Gauge.builder("proxy.upstream.health", this, metrics -> metrics.isUpstreamHealthy(upstream) ? 1.0 : 0.0)
                    .description("Upstream health state (1 = healthy, 0 = unhealthy)")
                    .tag("upstream", upstream)
                    .register(meterRegistry);

            Gauge.builder("proxy.circuit_breaker.state", this, metrics -> metrics.circuitBreakerStateCode(upstream))
                    .description("Per-upstream circuit breaker state (0 = CLOSED, 1 = HALF_OPEN, 2 = OPEN)")
                    .tag("upstream", upstream)
                    .register(meterRegistry);
        }
    }

    public void recordForwardedRequest(String routeId, int statusCode) {
        String normalizedRoute = normalizeRoute(routeId);
        totalForwardedRequests.increment();
        forwardedByRoute.computeIfAbsent(normalizedRoute, ignored -> new LongAdder()).increment();

        RouteStatusKey key = new RouteStatusKey(normalizedRoute, String.valueOf(statusCode));
        Counter counter = forwardedCounters.computeIfAbsent(
                key,
                k -> Counter.builder("proxy.requests.forwarded")
                        .description("Total forwarded requests tagged by route and HTTP status code")
                        .tag("route", k.route())
                        .tag("status", k.status())
                        .register(meterRegistry)
        );
        counter.increment();
    }

    public void recordRateLimited(String routeId) {
        String normalizedRoute = normalizeRoute(routeId);
        totalRateLimitedRequests.increment();
        rateLimitedByRoute.computeIfAbsent(normalizedRoute, ignored -> new LongAdder()).increment();

        Counter counter = rateLimitedCounters.computeIfAbsent(
                normalizedRoute,
                route -> Counter.builder("proxy.requests.rate_limited")
                        .description("Total requests rejected with HTTP 429 Too Many Requests")
                        .tag("route", route)
                        .register(meterRegistry)
        );
        counter.increment();
    }

    public void recordUpstreamLatency(String routeId, Duration duration) {
        if (duration == null) {
            return;
        }
        String normalizedRoute = normalizeRoute(routeId);
        long nanos = Math.max(0L, duration.toNanos());

        Timer timer = latencyTimers.computeIfAbsent(
                normalizedRoute,
                route -> Timer.builder("proxy.upstream.latency")
                        .description("Upstream request forwarding latency")
                        .tag("route", route)
                        .publishPercentiles(0.5, 0.95)
                        .register(meterRegistry)
        );
        timer.record(Duration.ofNanos(nanos));
        latencyTracker.record(nanos);
    }

    public long totalForwardedRequests() {
        return totalForwardedRequests.sum();
    }

    public long totalRateLimitedRequests() {
        return totalRateLimitedRequests.sum();
    }

    public long totalRequests() {
        return totalForwardedRequests() + totalRateLimitedRequests();
    }

    public long forwardedRequestsForRoute(String routeId) {
        LongAdder adder = forwardedByRoute.get(normalizeRoute(routeId));
        return adder != null ? adder.sum() : 0L;
    }

    public long rateLimitedRequestsForRoute(String routeId) {
        LongAdder adder = rateLimitedByRoute.get(normalizeRoute(routeId));
        return adder != null ? adder.sum() : 0L;
    }

    public double averageLatencyMs() {
        return latencyTracker.averageMs();
    }

    public double p95LatencyMs() {
        return latencyTracker.p95Ms();
    }

    public int healthyUpstreamCount() {
        int healthy = 0;
        for (String upstream : configuredUpstreams) {
            if (healthRegistry.isHealthy(upstream)) {
                healthy++;
            }
        }
        return healthy;
    }

    public int totalUpstreamCount() {
        return configuredUpstreams.size();
    }

    private boolean isUpstreamHealthy(String upstream) {
        return healthRegistry.isHealthy(upstream);
    }

    private double circuitBreakerStateCode(String upstream) {
        CircuitState state = circuitBreakerRegistry.getOrCreate(upstream).state();
        return switch (state) {
            case CLOSED -> 0.0;
            case HALF_OPEN -> 1.0;
            case OPEN -> 2.0;
        };
    }

    private static String normalizeRoute(String routeId) {
        return (routeId == null || routeId.isBlank()) ? "default" : routeId;
    }

    private record RouteStatusKey(String route, String status) {
    }

    /**
     * Thread-safe latency aggregator maintaining exact overall mean and a bounded circular buffer
     * for live p95 computation without pinning Java 21 virtual threads.
     */
    private static final class LatencyTracker {

        private final ReentrantLock lock = new ReentrantLock();
        private final long[] window;
        private int writeIndex = 0;
        private int filled = 0;
        private long sampleCount = 0L;
        private double totalNanos = 0.0;

        private LatencyTracker(int windowSize) {
            this.window = new long[windowSize];
        }

        void record(long nanos) {
            lock.lock();
            try {
                sampleCount++;
                totalNanos += nanos;
                window[writeIndex] = nanos;
                writeIndex = (writeIndex + 1) % window.length;
                if (filled < window.length) {
                    filled++;
                }
            } finally {
                lock.unlock();
            }
        }

        double averageMs() {
            lock.lock();
            try {
                if (sampleCount == 0L) {
                    return 0.0;
                }
                double ms = (totalNanos / sampleCount) / 1_000_000.0;
                return roundToThreeDecimals(ms);
            } finally {
                lock.unlock();
            }
        }

        double p95Ms() {
            long[] snapshot;
            lock.lock();
            try {
                if (filled == 0) {
                    return 0.0;
                }
                snapshot = Arrays.copyOf(window, filled);
            } finally {
                lock.unlock();
            }
            Arrays.sort(snapshot);
            int index = (int) Math.ceil(0.95 * snapshot.length) - 1;
            int clampedIndex = Math.max(0, Math.min(index, snapshot.length - 1));
            return roundToThreeDecimals(snapshot[clampedIndex] / 1_000_000.0);
        }

        private static double roundToThreeDecimals(double value) {
            return Math.round(value * 1000.0) / 1000.0;
        }
    }
}
