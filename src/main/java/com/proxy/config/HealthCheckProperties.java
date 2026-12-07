package com.proxy.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties for active upstream health probing.
 */
@ConfigurationProperties(prefix = "proxy.health-check")
public record HealthCheckProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("5s") Duration interval,
        @DefaultValue("1s") Duration timeout,
        @DefaultValue("/health") String path
) {

    public HealthCheckProperties {
        if (interval == null || interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("Health check interval must be positive");
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Health check timeout must be positive");
        }
        if (path == null || !path.startsWith("/")) {
            throw new IllegalArgumentException("Health check path must start with '/': " + path);
        }
    }
}
