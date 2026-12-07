package com.proxy.loadbalancer;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * Thread-safe Round-Robin load balancer maintaining an independent {@link AtomicInteger} cursor per route.
 */
@Component
public class RoundRobinLoadBalancer implements LoadBalancer {

    private final ConcurrentHashMap<String, AtomicInteger> routeCursors = new ConcurrentHashMap<>();

    @Override
    public LoadBalancerStrategy strategy() {
        return LoadBalancerStrategy.ROUND_ROBIN;
    }

    @Override
    public UpstreamLease select(RouteConfig route, List<String> availableUpstreams) {
        if (availableUpstreams == null || availableUpstreams.isEmpty()) {
            throw new IllegalArgumentException("availableUpstreams must not be empty");
        }
        AtomicInteger cursor = routeCursors.computeIfAbsent(route.id(), id -> new AtomicInteger(0));
        // floorMod prevents negative indices when AtomicInteger wraps past Integer.MAX_VALUE.
        int index = Math.floorMod(cursor.getAndIncrement(), availableUpstreams.size());
        return new UpstreamLease(availableUpstreams.get(index));
    }
}
