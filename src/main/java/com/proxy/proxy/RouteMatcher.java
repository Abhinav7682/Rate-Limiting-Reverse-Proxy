package com.proxy.proxy;

import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Matches incoming request paths to configured routes using longest-prefix precedence.
 */
@Component
public class RouteMatcher {

    private final List<NormalizedRoute> routes;

    public RouteMatcher(ProxyProperties properties) {
        this.routes = properties.routes().stream()
                .map(route -> new NormalizedRoute(normalizePrefix(route.pathPrefix()), route))
                .sorted(Comparator.comparingInt((NormalizedRoute r) -> r.normalizedPrefix().length()).reversed())
                .toList();
    }

    public Optional<RouteConfig> match(String requestPath) {
        if (requestPath == null || requestPath.isEmpty()) {
            return Optional.empty();
        }
        for (NormalizedRoute entry : routes) {
            if (matchesPrefix(requestPath, entry.normalizedPrefix())) {
                return Optional.of(entry.route());
            }
        }
        return Optional.empty();
    }

    private static boolean matchesPrefix(String requestPath, String prefix) {
        if ("/".equals(prefix)) {
            return requestPath.startsWith("/");
        }
        return requestPath.equals(prefix) || requestPath.startsWith(prefix + "/");
    }

    private static String normalizePrefix(String pathPrefix) {
        if ("/".equals(pathPrefix)) {
            return "/";
        }
        int end = pathPrefix.length();
        while (end > 1 && pathPrefix.charAt(end - 1) == '/') {
            end--;
        }
        return pathPrefix.substring(0, end);
    }

    private record NormalizedRoute(String normalizedPrefix, RouteConfig route) {
    }
}
