package com.proxy.ratelimit;

/**
 * Token bucket rate limiter abstraction for per-key request throttling.
 */
public interface RateLimiter {

    /**
     * Attempts to consume a single token from the bucket identified by {@code key}.
     *
     * @param key             unique rate-limit bucket key (e.g., route + client identity)
     * @param capacity        maximum burst capacity of the bucket (must be &gt; 0)
     * @param refillPerSecond token refill rate per second (must be &gt;= 0)
     * @return outcome containing allowance decision, limit, remaining tokens, and retry delay
     */
    RateLimitResult tryConsume(String key, long capacity, double refillPerSecond);
}
