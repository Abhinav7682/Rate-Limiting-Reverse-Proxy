package com.proxy.ratelimit;

/**
 * Shared validation helpers for rate-limiter implementations.
 */
final class RateLimitArguments {

    private RateLimitArguments() {
    }

    static void validate(String key, long capacity, double refillPerSecond) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Rate limit key must not be blank");
        }
        if (capacity <= 0) {
            throw new IllegalArgumentException("Rate limit capacity must be positive: " + capacity);
        }
        if (Double.isNaN(refillPerSecond) || Double.isInfinite(refillPerSecond) || refillPerSecond < 0) {
            throw new IllegalArgumentException("Rate limit refillPerSecond must be finite and non-negative: " + refillPerSecond);
        }
    }
}
