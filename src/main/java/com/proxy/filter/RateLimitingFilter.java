package com.proxy.filter;

import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.metrics.ProxyMetrics;
import com.proxy.proxy.ProxyErrorResponse;
import com.proxy.proxy.RouteMatcher;
import com.proxy.ratelimit.RateLimitResult;
import com.proxy.ratelimit.RateLimiter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

/**
 * High-priority Servlet filter enforcing per-client token bucket rate limits ahead of proxy forwarding.
 */
@Component
public class RateLimitingFilter extends OncePerRequestFilter implements Ordered {

    public static final String HEADER_API_KEY = "X-API-Key";
    public static final String HEADER_FORWARDED_FOR = "X-Forwarded-For";
    public static final String HEADER_RATE_LIMIT = "X-RateLimit-Limit";
    public static final String HEADER_RATE_REMAINING = "X-RateLimit-Remaining";
    public static final String HEADER_RETRY_AFTER = "Retry-After";

    private static final long DEFAULT_CAPACITY = 100L;
    private static final double DEFAULT_REFILL_PER_SECOND = 50.0;
    private static final List<String> BYPASS_PATTERNS = List.of(
            "/actuator/**",
            "/admin/**",
            "/dashboard/**"
    );
    private static final AntPathMatcher PATH_MATCHER = new AntPathMatcher();

    private final RateLimiter rateLimiter;
    private final RouteMatcher routeMatcher;
    private final ObjectMapper objectMapper;
    private final ProxyMetrics proxyMetrics;

    public RateLimitingFilter(
            RateLimiter rateLimiter,
            RouteMatcher routeMatcher,
            ObjectMapper objectMapper,
            ProxyMetrics proxyMetrics
    ) {
        this.rateLimiter = rateLimiter;
        this.routeMatcher = routeMatcher;
        this.objectMapper = objectMapper;
        this.proxyMetrics = proxyMetrics;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = resolveRequestPath(request);
        for (String pattern : BYPASS_PATTERNS) {
            if (PATH_MATCHER.match(pattern, path)) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = resolveRequestPath(request);
        String clientId = resolveClientIdentifier(request);
        Optional<RouteConfig> matchedRoute = routeMatcher.match(path);

        String bucketScope = matchedRoute.map(RouteConfig::id).orElse("default");
        long capacity = matchedRoute
                .map(RouteConfig::rateLimitCapacity)
                .filter(cap -> cap > 0)
                .map(Integer::longValue)
                .orElse(DEFAULT_CAPACITY);
        double refillPerSecond = matchedRoute
                .map(RouteConfig::rateLimitRefillPerSecond)
                .filter(rate -> rate >= 0)
                .map(Integer::doubleValue)
                .orElse(DEFAULT_REFILL_PER_SECOND);

        String bucketKey = bucketScope + ":" + clientId;
        RateLimitResult result = rateLimiter.tryConsume(bucketKey, capacity, refillPerSecond);

        response.setHeader(HEADER_RATE_LIMIT, String.valueOf(result.limit()));
        response.setHeader(HEADER_RATE_REMAINING, String.valueOf(result.remaining()));

        if (result.allowed()) {
            filterChain.doFilter(request, response);
            return;
        }

        proxyMetrics.recordRateLimited(bucketScope);

        long retryAfter = Math.max(1L, result.retryAfterSeconds());
        response.setHeader(HEADER_RETRY_AFTER, String.valueOf(retryAfter));
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());

        ProxyErrorResponse errorBody = new ProxyErrorResponse(
                Instant.now(),
                HttpStatus.TOO_MANY_REQUESTS.value(),
                HttpStatus.TOO_MANY_REQUESTS.getReasonPhrase(),
                "Rate limit exceeded. Retry after " + retryAfter + " seconds.",
                path
        );
        byte[] payload = objectMapper.writeValueAsBytes(errorBody);
        response.getOutputStream().write(payload);
    }

    static String resolveClientIdentifier(HttpServletRequest request) {
        String apiKey = request.getHeader(HEADER_API_KEY);
        if (apiKey != null && !apiKey.isBlank()) {
            return "api-key:" + apiKey.trim();
        }

        String forwardedFor = request.getHeader(HEADER_FORWARDED_FOR);
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            int commaIdx = forwardedFor.indexOf(',');
            String firstIp = (commaIdx >= 0 ? forwardedFor.substring(0, commaIdx) : forwardedFor).trim();
            if (!firstIp.isEmpty()) {
                return "ip:" + firstIp;
            }
        }

        String remoteAddr = request.getRemoteAddr();
        if (remoteAddr != null && !remoteAddr.isBlank()) {
            return "ip:" + remoteAddr.trim();
        }
        return "ip:unknown";
    }

    private static String resolveRequestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri != null && !uri.isEmpty()) {
            return uri;
        }
        String servletPath = request.getServletPath();
        return servletPath != null ? servletPath : "";
    }
}
