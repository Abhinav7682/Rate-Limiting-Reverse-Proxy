package com.proxy.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class InMemoryTokenBucketRateLimiterTest {

    @Test
    void enforcesCapacityAndRefillsOverTime() {
        MutableClock clock = new MutableClock(1_000_000L);
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter(clock);

        RateLimitResult first = limiter.tryConsume("route:client-1", 3, 2.0);
        RateLimitResult second = limiter.tryConsume("route:client-1", 3, 2.0);
        RateLimitResult third = limiter.tryConsume("route:client-1", 3, 2.0);
        RateLimitResult fourth = limiter.tryConsume("route:client-1", 3, 2.0);

        assertThat(first).isEqualTo(new RateLimitResult(true, 3, 2, 0));
        assertThat(second).isEqualTo(new RateLimitResult(true, 3, 1, 0));
        assertThat(third).isEqualTo(new RateLimitResult(true, 3, 0, 0));
        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.limit()).isEqualTo(3);
        assertThat(fourth.remaining()).isZero();
        assertThat(fourth.retryAfterSeconds()).isEqualTo(1L);

        // Advance 250ms at 2 tokens/sec -> 0.5 tokens refilled (still < 1)
        clock.advanceMillis(250);
        RateLimitResult stillRejected = limiter.tryConsume("route:client-1", 3, 2.0);
        assertThat(stillRejected.allowed()).isFalse();
        assertThat(stillRejected.remaining()).isZero();

        // Advance another 250ms -> total 1.0 token available
        clock.advanceMillis(250);
        RateLimitResult refilled = limiter.tryConsume("route:client-1", 3, 2.0);
        assertThat(refilled).isEqualTo(new RateLimitResult(true, 3, 0, 0));

        // Advance 10 seconds -> capped at capacity 3
        clock.advanceMillis(10_000);
        RateLimitResult capped = limiter.tryConsume("route:client-1", 3, 2.0);
        assertThat(capped).isEqualTo(new RateLimitResult(true, 3, 2, 0));
    }

    @Test
    void isolatesBucketsByClientKey() {
        MutableClock clock = new MutableClock(1_000_000L);
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter(clock);

        assertThat(limiter.tryConsume("route:client-a", 1, 0).allowed()).isTrue();
        assertThat(limiter.tryConsume("route:client-a", 1, 0).allowed()).isFalse();

        RateLimitResult clientB = limiter.tryConsume("route:client-b", 1, 0);
        assertThat(clientB.allowed()).isTrue();
        assertThat(clientB.remaining()).isZero();
    }

    @Test
    void enforcesExactBurstUnder50ConcurrentThreadsWithZeroRaceConditions() throws Exception {
        int threadCount = 50;
        long capacity = 10L;
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter(
                Clock.fixed(Instant.ofEpochMilli(1_000_000L), ZoneOffset.UTC)
        );

        CountDownLatch readyLatch = new CountDownLatch(threadCount);
        CountDownLatch startGate = new CountDownLatch(1);
        List<RateLimitResult> results = Collections.synchronizedList(new ArrayList<>(threadCount));

        try (ExecutorService executor = Executors.newFixedThreadPool(threadCount)) {
            List<Future<?>> futures = new ArrayList<>(threadCount);
            for (int i = 0; i < threadCount; i++) {
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    try {
                        startGate.await();
                        results.add(limiter.tryConsume("burst:shared-client", capacity, 1.0));
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                }));
            }

            assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
            startGate.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(results).hasSize(threadCount);

        List<RateLimitResult> allowed = results.stream().filter(RateLimitResult::allowed).toList();
        List<RateLimitResult> rejected = results.stream().filter(r -> !r.allowed()).toList();

        assertThat(allowed).hasSize(10);
        assertThat(rejected).hasSize(40);
        assertThat(allowed)
                .extracting(RateLimitResult::remaining)
                .containsExactlyInAnyOrder(9L, 8L, 7L, 6L, 5L, 4L, 3L, 2L, 1L, 0L);
        assertThat(rejected)
                .allSatisfy(result -> {
                    assertThat(result.limit()).isEqualTo(capacity);
                    assertThat(result.remaining()).isZero();
                    assertThat(result.retryAfterSeconds()).isGreaterThanOrEqualTo(1L);
                });
    }

    @Test
    void rejectsInvalidArguments() {
        InMemoryTokenBucketRateLimiter limiter = new InMemoryTokenBucketRateLimiter();

        assertThatThrownBy(() -> limiter.tryConsume(" ", 10, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryConsume("k", 0, 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> limiter.tryConsume("k", 10, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long initialMillis) {
            this.millis = new AtomicLong(initialMillis);
        }

        void advanceMillis(long delta) {
            millis.addAndGet(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }

        @Override
        public long millis() {
            return millis.get();
        }
    }
}
