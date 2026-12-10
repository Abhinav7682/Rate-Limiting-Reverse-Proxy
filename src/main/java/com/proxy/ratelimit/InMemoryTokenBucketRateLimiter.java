package com.proxy.ratelimit;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Thread-safe in-memory Token Bucket rate limiter used as an automatic fallback when Redis is unavailable.
 */
@Component
public class InMemoryTokenBucketRateLimiter implements RateLimiter {

    private final ConcurrentHashMap<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Clock clock;

    @Autowired
    public InMemoryTokenBucketRateLimiter() {
        this(Clock.systemUTC());
    }

    public InMemoryTokenBucketRateLimiter(Clock clock) {
        this.clock = clock;
    }

    @Override
    public RateLimitResult tryConsume(String key, long capacity, double refillPerSecond) {
        RateLimitArguments.validate(key, capacity, refillPerSecond);

        long nowMillis = clock.millis();
        TokenBucket bucket = buckets.computeIfAbsent(key, ignored -> new TokenBucket(capacity, nowMillis));
        return bucket.tryConsume(capacity, refillPerSecond, nowMillis);
    }

    private static final class TokenBucket {

        private final ReentrantLock lock = new ReentrantLock();
        private double tokens;
        private long lastRefillMillis;

        private TokenBucket(long initialCapacity, long nowMillis) {
            this.tokens = initialCapacity;
            this.lastRefillMillis = nowMillis;
        }

        private RateLimitResult tryConsume(long capacity, double refillPerSecond, long nowMillis) {
            lock.lock();
            try {
                long elapsedMillis = Math.max(0L, nowMillis - lastRefillMillis);
                if (refillPerSecond > 0 && elapsedMillis > 0) {
                    double refilled = (elapsedMillis / 1000.0) * refillPerSecond;
                    tokens = Math.min(capacity, tokens + refilled);
                } else {
                    tokens = Math.min(capacity, tokens);
                }
                // Guard against a concurrent thread observing a slightly earlier clock sample before lock acquisition.
                lastRefillMillis = Math.max(lastRefillMillis, nowMillis);

                if (tokens >= 1.0) {
                    tokens -= 1.0;
                    long remaining = (long) Math.floor(tokens);
                    return new RateLimitResult(true, capacity, remaining, 0L);
                }

                long retryAfter = refillPerSecond > 0
                        ? Math.max(1L, (long) Math.ceil((1.0 - tokens) / refillPerSecond))
                        : 1L;
                long remaining = (long) Math.floor(Math.max(0.0, tokens));
                return new RateLimitResult(false, capacity, remaining, retryAfter);
            } finally {
                lock.unlock();
            }
        }
    }
}
