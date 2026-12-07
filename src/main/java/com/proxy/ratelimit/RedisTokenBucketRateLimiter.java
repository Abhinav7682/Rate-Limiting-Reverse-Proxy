package com.proxy.ratelimit;

import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Distributed Token Bucket rate limiter executing an atomic Lua script against Redis.
 */
@Component
public class RedisTokenBucketRateLimiter implements RateLimiter {

    private static final String KEY_PREFIX = "rate_limit:";
    private static final String SCRIPT_PATH = "scripts/token_bucket.lua";

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<List> tokenBucketScript;
    private final Clock clock;

    @Autowired
    public RedisTokenBucketRateLimiter(StringRedisTemplate redisTemplate) {
        this(redisTemplate, Clock.systemUTC());
    }

    public RedisTokenBucketRateLimiter(StringRedisTemplate redisTemplate, Clock clock) {
        this.redisTemplate = redisTemplate;
        this.clock = clock;
        this.tokenBucketScript = new DefaultRedisScript<>();
        this.tokenBucketScript.setLocation(new ClassPathResource(SCRIPT_PATH));
        this.tokenBucketScript.setResultType(List.class);
    }

    @Override
    public RateLimitResult tryConsume(String key, long capacity, double refillPerSecond) {
        RateLimitArguments.validate(key, capacity, refillPerSecond);

        String redisKey = KEY_PREFIX + key;
        long nowMillis = clock.millis();

        // StringRedisTemplate serializes args with StringRedisSerializer, so all ARGV must be Strings.
        List<?> result = redisTemplate.execute(
                tokenBucketScript,
                List.of(redisKey),
                String.valueOf(capacity),
                String.valueOf(refillPerSecond),
                "1",
                String.valueOf(nowMillis)
        );

        if (result == null || result.size() < 4) {
            throw new IllegalStateException("Unexpected Redis Lua script result for key: " + redisKey);
        }

        boolean allowed = toLong(result.get(0)) == 1L;
        long limit = toLong(result.get(1));
        long remaining = Math.max(0L, toLong(result.get(2)));
        long retryAfterSeconds = Math.max(0L, toLong(result.get(3)));

        return new RateLimitResult(allowed, limit, remaining, retryAfterSeconds);
    }

    private static long toLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }
}
