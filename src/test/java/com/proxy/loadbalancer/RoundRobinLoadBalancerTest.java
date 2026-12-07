package com.proxy.loadbalancer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RoundRobinLoadBalancerTest {

    private final RoundRobinLoadBalancer loadBalancer = new RoundRobinLoadBalancer();

    @Test
    void distributesRequestsSequentiallyAndIndependentlyPerRoute() {
        RouteConfig routeA = new RouteConfig(
                "route-a", "/a", List.of("http://u1", "http://u2", "http://u3"), 10, 5, LoadBalancerStrategy.ROUND_ROBIN
        );
        RouteConfig routeB = new RouteConfig(
                "route-b", "/b", List.of("http://x1", "http://x2"), 10, 5, LoadBalancerStrategy.ROUND_ROBIN
        );

        List<String> routeASelections = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            try (UpstreamLease lease = loadBalancer.select(routeA, routeA.upstreams())) {
                routeASelections.add(lease.upstream());
            }
        }
        assertThat(routeASelections).containsExactly(
                "http://u1", "http://u2", "http://u3",
                "http://u1", "http://u2", "http://u3"
        );

        try (UpstreamLease firstB = loadBalancer.select(routeB, routeB.upstreams());
             UpstreamLease secondB = loadBalancer.select(routeB, routeB.upstreams())) {
            assertThat(firstB.upstream()).isEqualTo("http://x1");
            assertThat(secondB.upstream()).isEqualTo("http://x2");
        }
    }

    @Test
    void distributesEvenlyAcrossConcurrentVirtualThreads() {
        RouteConfig route = new RouteConfig(
                "concurrent-rr", "/api", List.of("http://u1", "http://u2"), 10, 5, LoadBalancerStrategy.ROUND_ROBIN
        );
        Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        counts.put("http://u1", new AtomicInteger());
        counts.put("http://u2", new AtomicInteger());

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                executor.submit(() -> {
                    try (UpstreamLease lease = loadBalancer.select(route, route.upstreams())) {
                        counts.get(lease.upstream()).incrementAndGet();
                    }
                });
            }
        }

        assertThat(counts.get("http://u1").get()).isEqualTo(100);
        assertThat(counts.get("http://u2").get()).isEqualTo(100);
    }

    @Test
    void rejectsEmptyCandidateList() {
        RouteConfig route = new RouteConfig(
                "empty-check", "/api", List.of("http://u1"), 10, 5, LoadBalancerStrategy.ROUND_ROBIN
        );
        assertThatThrownBy(() -> loadBalancer.select(route, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
