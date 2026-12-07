package com.proxy.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Type-safe configuration properties for reverse proxy routes and defaults.
 */
@ConfigurationProperties(prefix = "proxy")
public record ProxyProperties(
        @DefaultValue List<RouteConfig> routes
) {

    public enum LoadBalancerStrategy {
        ROUND_ROBIN,
        LEAST_CONNECTIONS
    }

    public record RouteConfig(
            String id,
            String pathPrefix,
            List<String> upstreams,
            @DefaultValue("100") int rateLimitCapacity,
            @DefaultValue("50") int rateLimitRefillPerSecond,
            @DefaultValue("ROUND_ROBIN") LoadBalancerStrategy loadBalancerStrategy
    ) {

        public RouteConfig {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("Route id must not be blank");
            }
            if (pathPrefix == null || !pathPrefix.startsWith("/")) {
                throw new IllegalArgumentException("Route pathPrefix must start with '/': " + pathPrefix);
            }
            if (upstreams == null || upstreams.isEmpty()) {
                throw new IllegalArgumentException("Route upstreams must not be empty for route: " + id);
            }
            upstreams = List.copyOf(upstreams);
        }
    }
}
