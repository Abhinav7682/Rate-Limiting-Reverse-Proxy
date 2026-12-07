package com.proxy.resilience;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class CircuitBreakerTest {

    @Test
    void opensAfterThresholdFailuresFastFailsAndRecoversThroughHalfOpen() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        CircuitBreaker breaker = new CircuitBreaker(5, Duration.ofSeconds(15), clock);

        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.isAvailable()).isTrue();

        // 4 failures followed by 1 success resets consecutive failure count
        for (int i = 0; i < 4; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.recordFailure();
        }
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.consecutiveFailures()).isEqualTo(4);

        breaker.recordSuccess();
        assertThat(breaker.consecutiveFailures()).isZero();

        // 5 consecutive failures open the circuit
        for (int i = 0; i < 5; i++) {
            assertThat(breaker.tryAcquirePermission()).isTrue();
            breaker.recordFailure();
        }
        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.isAvailable()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isFalse();

        // Before 15s cooldown elapses, still OPEN and rejecting
        clock.advance(Duration.ofSeconds(14));
        assertThat(breaker.isAvailable()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isFalse();

        // At 15s cooldown, transitions to HALF_OPEN and permits exactly one probe
        clock.advance(Duration.ofSeconds(1));
        assertThat(breaker.isAvailable()).isTrue();
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);

        // Concurrent request while probe is in-flight is rejected
        assertThat(breaker.isAvailable()).isFalse();
        assertThat(breaker.tryAcquirePermission()).isFalse();

        // Probe failure re-opens the circuit for another full cooldown
        breaker.recordFailure();
        assertThat(breaker.state()).isEqualTo(CircuitState.OPEN);
        assertThat(breaker.tryAcquirePermission()).isFalse();

        clock.advance(Duration.ofSeconds(15));
        assertThat(breaker.tryAcquirePermission()).isTrue();
        assertThat(breaker.state()).isEqualTo(CircuitState.HALF_OPEN);

        // Probe success resets circuit back to CLOSED
        breaker.recordSuccess();
        assertThat(breaker.state()).isEqualTo(CircuitState.CLOSED);
        assertThat(breaker.consecutiveFailures()).isZero();
        assertThat(breaker.tryAcquirePermission()).isTrue();
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        private MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void advance(Duration duration) {
            current.updateAndGet(now -> now.plus(duration));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
