package com.proxy.resilience;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe 3-state circuit breaker ({@code CLOSED -> OPEN -> HALF_OPEN}) using a {@link ReentrantLock}
 * so Java 21 virtual threads do not pin carrier threads during state transitions.
 */
public class CircuitBreaker {

    private final int failureThreshold;
    private final Duration cooldown;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private CircuitState state = CircuitState.CLOSED;
    private int consecutiveFailures = 0;
    private Instant openedAt;
    private boolean halfOpenProbeInFlight = false;

    public CircuitBreaker(int failureThreshold, Duration cooldown) {
        this(failureThreshold, cooldown, Clock.systemUTC());
    }

    public CircuitBreaker(int failureThreshold, Duration cooldown, Clock clock) {
        if (failureThreshold < 1) {
            throw new IllegalArgumentException("failureThreshold must be >= 1");
        }
        if (cooldown == null || cooldown.isNegative() || cooldown.isZero()) {
            throw new IllegalArgumentException("cooldown must be positive");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock must not be null");
        }
        this.failureThreshold = failureThreshold;
        this.cooldown = cooldown;
        this.clock = clock;
    }

    /**
     * Non-mutating check indicating whether this upstream can currently be selected by a load balancer.
     */
    public boolean isAvailable() {
        lock.lock();
        try {
            return switch (state) {
                case CLOSED -> true;
                case OPEN -> isCooldownElapsed();
                case HALF_OPEN -> !halfOpenProbeInFlight;
            };
        } finally {
            lock.unlock();
        }
    }

    /**
     * Attempts to acquire permission to send a request through this circuit breaker.
     * Transitions {@code OPEN -> HALF_OPEN} when the cooldown has elapsed and permits a single probe.
     */
    public boolean tryAcquirePermission() {
        lock.lock();
        try {
            return switch (state) {
                case CLOSED -> true;
                case OPEN -> {
                    if (!isCooldownElapsed()) {
                        yield false;
                    }
                    state = CircuitState.HALF_OPEN;
                    halfOpenProbeInFlight = true;
                    yield true;
                }
                case HALF_OPEN -> {
                    if (halfOpenProbeInFlight) {
                        yield false;
                    }
                    halfOpenProbeInFlight = true;
                    yield true;
                }
            };
        } finally {
            lock.unlock();
        }
    }

    public void recordSuccess() {
        lock.lock();
        try {
            consecutiveFailures = 0;
            halfOpenProbeInFlight = false;
            state = CircuitState.CLOSED;
            openedAt = null;
        } finally {
            lock.unlock();
        }
    }

    public void recordFailure() {
        lock.lock();
        try {
            halfOpenProbeInFlight = false;
            if (state == CircuitState.HALF_OPEN) {
                tripOpen();
                return;
            }
            if (state == CircuitState.OPEN) {
                return;
            }
            consecutiveFailures++;
            if (consecutiveFailures >= failureThreshold) {
                tripOpen();
            }
        } finally {
            lock.unlock();
        }
    }

    public CircuitState state() {
        lock.lock();
        try {
            return state;
        } finally {
            lock.unlock();
        }
    }

    public int consecutiveFailures() {
        lock.lock();
        try {
            return consecutiveFailures;
        } finally {
            lock.unlock();
        }
    }

    private void tripOpen() {
        state = CircuitState.OPEN;
        openedAt = clock.instant();
        consecutiveFailures = failureThreshold;
    }

    private boolean isCooldownElapsed() {
        return openedAt != null && !clock.instant().isBefore(openedAt.plus(cooldown));
    }
}
