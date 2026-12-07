package com.proxy.loadbalancer;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Represents a selected upstream target and an idempotent release hook for in-flight tracking.
 */
public final class UpstreamLease implements AutoCloseable {

    private final String upstream;
    private final Runnable releaseAction;
    private final AtomicBoolean released = new AtomicBoolean(false);

    public UpstreamLease(String upstream) {
        this(upstream, null);
    }

    public UpstreamLease(String upstream, Runnable releaseAction) {
        this.upstream = upstream;
        this.releaseAction = releaseAction;
    }

    public String upstream() {
        return upstream;
    }

    @Override
    public void close() {
        if (released.compareAndSet(false, true) && releaseAction != null) {
            releaseAction.run();
        }
    }
}
