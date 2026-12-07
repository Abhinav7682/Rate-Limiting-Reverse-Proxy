package com.proxy.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class RedisTokenBucketRateLimiterTest {

    @Test
    void executesAtomicLuaScriptAndMapsAllowedAndRejectedResults() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        Clock fixedClock = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_123L), ZoneOffset.UTC);
        RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(redisTemplate, fixedClock);

        when(redisTemplate.execute(any(RedisScript.class), eq(List.of("rate_limit:api:client-1")),
                eq("10"), eq("5.0"), eq("1"), eq("1700000000123")))
                .thenReturn(List.of(1L, 10L, 9L, 0L))
                .thenReturn(List.of(0L, 10L, 0L, 2L));

        RateLimitResult allowed = limiter.tryConsume("api:client-1", 10, 5.0);
        RateLimitResult rejected = limiter.tryConsume("api:client-1", 10, 5.0);

        assertThat(allowed).isEqualTo(new RateLimitResult(true, 10, 9, 0));
        assertThat(rejected).isEqualTo(new RateLimitResult(false, 10, 0, 2));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<RedisScript<List>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(redisTemplate, org.mockito.Mockito.times(2)).execute(
                scriptCaptor.capture(),
                eq(List.of("rate_limit:api:client-1")),
                eq("10"),
                eq("5.0"),
                eq("1"),
                eq("1700000000123")
        );
        assertThat(scriptCaptor.getValue().getScriptAsString()).contains("HMGET", "HSET", "EXPIRE");
    }

    @Test
    void propagatesRedisConnectionFailuresForFacadeFallback() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        RedisTokenBucketRateLimiter limiter = new RedisTokenBucketRateLimiter(redisTemplate);

        when(redisTemplate.execute(any(RedisScript.class), anyList(), any(), any(), any(), any()))
                .thenThrow(new RedisConnectionFailureException("Connection refused"));

        assertThatThrownBy(() -> limiter.tryConsume("api:client-1", 10, 5.0))
                .isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    void tokenBucketLuaScriptIsPresentOnClasspath() throws Exception {
        ClassPathResource scriptResource = new ClassPathResource("scripts/token_bucket.lua");
        assertThat(scriptResource.exists()).isTrue();
        String content = scriptResource.getContentAsString(StandardCharsets.UTF_8);
        assertThat(content).contains("HMGET", "HSET", "EXPIRE");
    }
}
