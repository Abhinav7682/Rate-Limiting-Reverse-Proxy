package com.proxy.proxy;

import java.time.Instant;

/**
 * Standard JSON error payload returned by the reverse proxy.
 */
public record ProxyErrorResponse(
        Instant timestamp,
        int status,
        String error,
        String message,
        String path
) {
}
