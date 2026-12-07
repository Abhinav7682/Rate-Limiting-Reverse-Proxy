package com.proxy.loadbalancer;

import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * Thread-safe registry tracking current health state per upstream base URL.
 * Upstreams default to healthy until an active health probe marks them unhealthy.
 */
@Component
public class UpstreamHealthRegistry {

    private final ConcurrentHashMap<String, Boolean> healthStatus = new ConcurrentHashMap<>();

    public boolean isHealthy(String upstream) {
        return healthStatus.getOrDefault(normalize(upstream), Boolean.TRUE);
    }

    /**
     * Updates the health status of the upstream and returns the previous status.
     */
    public boolean setHealthy(String upstream, boolean healthy) {
        Boolean previous = healthStatus.put(normalize(upstream), healthy);
        return previous == null || previous;
    }

    public static String normalize(String upstream) {
        if (upstream == null) {
            return "";
        }
        int end = upstream.length();
        while (end > 0 && upstream.charAt(end - 1) == '/') {
            end--;
        }
        return upstream.substring(0, end);
    }
}
