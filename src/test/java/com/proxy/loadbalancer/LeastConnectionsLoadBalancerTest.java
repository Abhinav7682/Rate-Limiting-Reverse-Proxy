package com.proxy.loadbalancer;

import static org.assertj.core.api.Assertions.assertThat;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.List;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class LeastConnectionsLoadBalancerTest {

    private final LeastConnectionsLoadBalancer loadBalancer = new LeastConnectionsLoadBalancer();

    @Test
    void routesToUpstreamWithFewestActiveConnectionsAndReleasesOnClose() {
        RouteConfig route = new RouteConfig(
                "lc-route", "/api", List.of("http://u1", "http://u2"), 10, 5, LoadBalancerStrategy.LEAST_CONNECTIONS
        );

        UpstreamLease first = loadBalancer.select(route, route.upstreams());
        String busyNode = first.upstream();
        String idleNode = busyNode.equals("http://u1") ? "http://u2" : "http://u1";

        assertThat(loadBalancer.activeConnections(busyNode)).isEqualTo(1);
        assertThat(loadBalancer.activeConnections(idleNode)).isEqualTo(0);

        // With busyNode holding 1 active connection, next selection must pick idleNode.
        UpstreamLease second = loadBalancer.select(route, route.upstreams());
        assertThat(second.upstream()).isEqualTo(idleNode);
        assertThat(loadBalancer.activeConnections(idleNode)).isEqualTo(1);

        // Close second twice to verify idempotent decrement, keeping busyNode at 1.
        second.close();
        second.close();
        assertThat(loadBalancer.activeConnections(idleNode)).isEqualTo(0);
        assertThat(loadBalancer.activeConnections(busyNode)).isEqualTo(1);

        // Next request must again go to idleNode while busyNode is still active.
        try (UpstreamLease third = loadBalancer.select(route, route.upstreams())) {
            assertThat(third.upstream()).isEqualTo(idleNode);
        }

        first.close();
        assertThat(loadBalancer.activeConnections("http://u1")).isZero();
        assertThat(loadBalancer.activeConnections("http://u2")).isZero();
    }

    @Test
    void releasesAllActiveCountsUnderConcurrentVirtualThreads() {
        RouteConfig route = new RouteConfig(
                "lc-concurrent", "/api", List.of("http://u1", "http://u2", "http://u3"), 10, 5,
                LoadBalancerStrategy.LEAST_CONNECTIONS
        );

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 300; i++) {
                executor.submit(() -> {
                    try (UpstreamLease ignored = loadBalancer.select(route, route.upstreams())) {
                        Thread.onSpinWait();
                    }
                });
            }
        }

        assertThat(loadBalancer.activeConnections("http://u1")).isZero();
        assertThat(loadBalancer.activeConnections("http://u2")).isZero();
        assertThat(loadBalancer.activeConnections("http://u3")).isZero();
    }
}
