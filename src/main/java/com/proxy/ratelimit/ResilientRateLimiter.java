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
            return redisRateLimiter.tryConsume(key, capacity, refillPerSecond);
        } catch (RuntimeException ex) {
            log.warn("Redis rate limiter unavailable for key '{}'; falling back to in-memory limiter: {}",
                    key, ex.getMessage());
            return inMemoryRateLimiter.tryConsume(key, capacity, refillPerSecond);
        }
    }
}
