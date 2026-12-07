package com.proxy.ratelimit;

/**
 * Result of a rate limit check and token consumption attempt.
 */
public record RateLimitResult(
        boolean allowed,
        long limit,
        long remaining,
        long retryAfterSeconds
) {
}
