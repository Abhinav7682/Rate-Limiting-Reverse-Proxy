package com.proxy.resilience;

/**
 * States of the per-upstream circuit breaker state machine.
 */
public enum CircuitState {
    CLOSED,
    OPEN,
    HALF_OPEN
}
