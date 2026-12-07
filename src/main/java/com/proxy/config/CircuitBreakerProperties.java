package com.proxy.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuration properties for per-upstream circuit breakers.
 */
@ConfigurationProperties(prefix = "proxy.circuit-breaker")
public record CircuitBreakerProperties(
        @DefaultValue("5") int failureThreshold,
        @DefaultValue("15s") Duration cooldown
) {

    public CircuitBreakerProperties {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("Circuit breaker failureThreshold must be >= 1");
        }
        if (cooldown == null || cooldown.isNegative() || cooldown.isZero()) {
            throw new IllegalArgumentException("Circuit breaker cooldown must be positive");
        }
    }
}
