package com.proxy.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Resilient {@link RateLimiter} facade that delegates to Redis by default and transparently falls back
 * to the in-memory token bucket if Redis is unreachable or throws an operational error.
 */
@Component
@Primary
public class ResilientRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(ResilientRateLimiter.class);

    private final RedisTokenBucketRateLimiter redisRateLimiter;
    private final InMemoryTokenBucketRateLimiter inMemoryRateLimiter;
    private volatile RateLimiterMode activeMode = RateLimiterMode.REDIS;

    public ResilientRateLimiter(
            RedisTokenBucketRateLimiter redisRateLimiter,
            InMemoryTokenBucketRateLimiter inMemoryRateLimiter
    ) {
        this.redisRateLimiter = redisRateLimiter;
        this.inMemoryRateLimiter = inMemoryRateLimiter;
    }

    @Override
    public RateLimitResult tryConsume(String key, long capacity, double refillPerSecond) {
        RateLimitArguments.validate(key, capacity, refillPerSecond);
        try {
            RateLimitResult result = redisRateLimiter.tryConsume(key, capacity, refillPerSecond);
            activeMode = RateLimiterMode.REDIS;
            return result;
        } catch (RuntimeException ex) {
            activeMode = RateLimiterMode.IN_MEMORY_FALLBACK;
            log.warn("Redis rate limiter unavailable for key '{}'; falling back to in-memory limiter: {}",
                    key, ex.getMessage());
            return inMemoryRateLimiter.tryConsume(key, capacity, refillPerSecond);
        }
    }

    public RateLimiterMode activeMode() {
        return activeMode;
    }
}
