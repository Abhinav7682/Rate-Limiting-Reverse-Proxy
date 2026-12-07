package com.proxy.resilience;

import com.proxy.config.CircuitBreakerProperties;
import com.proxy.loadbalancer.UpstreamHealthRegistry;
import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Maintains one {@link CircuitBreaker} instance per normalized upstream URL.
 */
@Component
public class CircuitBreakerRegistry {

    private final CircuitBreakerProperties properties;
    private final Clock clock;
    private final ConcurrentHashMap<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    @Autowired
    public CircuitBreakerRegistry(CircuitBreakerProperties properties) {
        this(properties, Clock.systemUTC());
    }

    CircuitBreakerRegistry(CircuitBreakerProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public CircuitBreaker getOrCreate(String upstream) {
        String key = UpstreamHealthRegistry.normalize(upstream);
        return breakers.computeIfAbsent(
                key,
                ignored -> new CircuitBreaker(properties.failureThreshold(), properties.cooldown(), clock)
        );
    }
}
