package com.proxy.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

@ExtendWith(OutputCaptureExtension.class)
class ResilientRateLimiterTest {

    @Test
    void usesRedisByDefaultWhenRedisIsAvailable() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenReturn(List.of(1L, 10L, 9L, 0L));

        RedisTokenBucketRateLimiter redisLimiter = new RedisTokenBucketRateLimiter(redisTemplate);
        InMemoryTokenBucketRateLimiter inMemoryLimiter = new InMemoryTokenBucketRateLimiter();
        ResilientRateLimiter resilientLimiter = new ResilientRateLimiter(redisLimiter, inMemoryLimiter);

        RateLimitResult result = resilientLimiter.tryConsume("api:client-1", 10, 5.0);

        assertThat(result).isEqualTo(new RateLimitResult(true, 10, 9, 0));
        assertThat(resilientLimiter.activeMode()).isEqualTo(RateLimiterMode.REDIS);
    }

    @Test
    void fallsBackToInMemoryLimiterAndLogsWarningWhenRedisIsUnreachable(CapturedOutput output) {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Unable to connect to localhost:6379"));

        RedisTokenBucketRateLimiter redisLimiter = new RedisTokenBucketRateLimiter(redisTemplate);
        InMemoryTokenBucketRateLimiter inMemoryLimiter = new InMemoryTokenBucketRateLimiter(
                Clock.fixed(Instant.ofEpochMilli(1_000_000L), ZoneOffset.UTC)
        );
        ResilientRateLimiter resilientLimiter = new ResilientRateLimiter(redisLimiter, inMemoryLimiter);

        RateLimitResult first = resilientLimiter.tryConsume("api:client-1", 2, 1.0);
        RateLimitResult second = resilientLimiter.tryConsume("api:client-1", 2, 1.0);
        RateLimitResult third = resilientLimiter.tryConsume("api:client-1", 2, 1.0);

        assertThat(first).isEqualTo(new RateLimitResult(true, 2, 1, 0));
        assertThat(second).isEqualTo(new RateLimitResult(true, 2, 0, 0));
        assertThat(third.allowed()).isFalse();
        assertThat(third.limit()).isEqualTo(2);
        assertThat(third.remaining()).isZero();
        assertThat(third.retryAfterSeconds()).isEqualTo(1L);
        assertThat(resilientLimiter.activeMode()).isEqualTo(RateLimiterMode.IN_MEMORY_FALLBACK);

        assertThat(output.getOut() + output.getErr())
                .contains("WARN")
                .contains("falling back to in-memory limiter");
    }
}
