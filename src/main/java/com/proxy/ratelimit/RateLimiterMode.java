package com.proxy.ratelimit;

/**
 * Active operational mode of the {@link ResilientRateLimiter}.
 */
public enum RateLimiterMode {
    REDIS,
    IN_MEMORY_FALLBACK
}
