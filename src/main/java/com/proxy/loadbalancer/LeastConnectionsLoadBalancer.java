package com.proxy.loadbalancer;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Thread-safe Least-Connections load balancer tracking active in-flight requests per upstream node.
 * Callers must close the returned {@link UpstreamLease} in a {@code finally} block.
 */
@Component
public class LeastConnectionsLoadBalancer implements LoadBalancer {

    private final ConcurrentHashMap<String, AtomicInteger> activeCounts = new ConcurrentHashMap<>();
    private final AtomicInteger tieBreaker = new AtomicInteger(0);

    @Override
    public LoadBalancerStrategy strategy() {
        return LoadBalancerStrategy.LEAST_CONNECTIONS;
    }

    @Override
    public UpstreamLease select(RouteConfig route, List<String> availableUpstreams) {
        if (availableUpstreams == null || availableUpstreams.isEmpty()) {
            throw new IllegalArgumentException("availableUpstreams must not be empty");
        }

        int size = availableUpstreams.size();
        // Rotating scan offset distributes concurrent requests evenly when counts are tied (e.g., all 0).
        int start = Math.floorMod(tieBreaker.getAndIncrement(), size);

        String bestUpstream = availableUpstreams.get(start);
        AtomicInteger bestCounter = counterFor(bestUpstream);
        int minCount = bestCounter.get();

        for (int offset = 1; offset < size; offset++) {
            String candidate = availableUpstreams.get((start + offset) % size);
            AtomicInteger candidateCounter = counterFor(candidate);
            int count = candidateCounter.get();
            if (count < minCount) {
                minCount = count;
                bestUpstream = candidate;
                bestCounter = candidateCounter;
            }
        }

        bestCounter.incrementAndGet();
        final AtomicInteger acquiredCounter = bestCounter;
        return new UpstreamLease(bestUpstream, acquiredCounter::decrementAndGet);
    }

    public int activeConnections(String upstream) {
        AtomicInteger counter = activeCounts.get(UpstreamHealthRegistry.normalize(upstream));
        return counter != null ? counter.get() : 0;
    }

    private AtomicInteger counterFor(String upstream) {
        return activeCounts.computeIfAbsent(UpstreamHealthRegistry.normalize(upstream), key -> new AtomicInteger(0));
    }
}
