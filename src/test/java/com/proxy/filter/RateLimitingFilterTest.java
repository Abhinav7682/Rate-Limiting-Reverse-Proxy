package com.proxy.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.proxy.config.CircuitBreakerProperties;
import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.metrics.ProxyMetrics;
import com.proxy.proxy.RouteMatcher;
import com.proxy.ratelimit.RateLimitResult;
import com.proxy.ratelimit.RateLimiter;
import com.proxy.ratelimit.ResilientRateLimiter;
import com.proxy.resilience.CircuitBreakerRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.Ordered;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class RateLimitingFilterTest {

    private RateLimiter rateLimiter;
    private ProxyMetrics proxyMetrics;
    private SimpleMeterRegistry meterRegistry;
    private RateLimitingFilter filter;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        rateLimiter = mock(RateLimiter.class);
        RouteConfig apiRoute = new RouteConfig(
                "api-service",
                "/api",
                List.of("http://localhost:8081"),
                25,
                10,
                LoadBalancerStrategy.ROUND_ROBIN
        );
        ProxyProperties proxyProperties = new ProxyProperties(List.of(apiRoute));
        RouteMatcher routeMatcher = new RouteMatcher(proxyProperties);
        meterRegistry = new SimpleMeterRegistry();
        proxyMetrics = new ProxyMetrics(
                meterRegistry,
                proxyProperties,
                new UpstreamHealthRegistry(),
                new CircuitBreakerRegistry(new CircuitBreakerProperties(5, Duration.ofSeconds(15))),
                mock(ResilientRateLimiter.class)
        );
        objectMapper = JsonMapper.builder().build();
        filter = new RateLimitingFilter(rateLimiter, routeMatcher, objectMapper, proxyMetrics);
    }

    @Test
    void filterIsRegisteredWithHighPriority() {
        assertThat(filter.getOrder()).isLessThan(0);
        assertThat(filter.getOrder()).isEqualTo(Ordered.HIGHEST_PRECEDENCE + 10);
    }

    @Test
    void bypassesActuatorAdminAndDashboardPaths() throws Exception {
        for (String bypassPath : List.of(
                "/actuator",
                "/actuator/health",
                "/actuator/metrics/http.server.requests",
                "/admin",
                "/admin/stats",
                "/dashboard",
                "/dashboard/index.html"
        )) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", bypassPath);
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filter.doFilter(request, response, chain);

            verify(chain).doFilter(request, response);
            assertThat(response.getHeader(RateLimitingFilter.HEADER_RATE_LIMIT)).isNull();
        }

        verifyNoInteractions(rateLimiter);
    }

    @Test
    void identifiesClientsByApiKeyThenXForwardedForThenRemoteAddr() throws Exception {
        when(rateLimiter.tryConsume(any(), anyLong(), anyDouble()))
                .thenReturn(new RateLimitResult(true, 25, 24, 0));

        // 1. X-API-Key wins over X-Forwarded-For and remoteAddr
        MockHttpServletRequest apiKeyRequest = new MockHttpServletRequest("GET", "/api/users");
        apiKeyRequest.addHeader("X-API-Key", "secret-key-1");
        apiKeyRequest.addHeader("X-Forwarded-For", "203.0.113.10, 10.0.0.1");
        apiKeyRequest.setRemoteAddr("192.168.1.50");
        filter.doFilter(apiKeyRequest, new MockHttpServletResponse(), mock(FilterChain.class));
        verify(rateLimiter).tryConsume(eq("api-service:api-key:secret-key-1"), eq(25L), eq(10.0));

        // 2. X-Forwarded-For first IP wins over remoteAddr
        MockHttpServletRequest xffRequest = new MockHttpServletRequest("GET", "/api/users");
        xffRequest.addHeader("X-Forwarded-For", "203.0.113.10, 10.0.0.1");
        xffRequest.setRemoteAddr("192.168.1.50");
        filter.doFilter(xffRequest, new MockHttpServletResponse(), mock(FilterChain.class));
        verify(rateLimiter).tryConsume(eq("api-service:ip:203.0.113.10"), eq(25L), eq(10.0));

        // 3. Fallback to remoteAddr
        MockHttpServletRequest remoteRequest = new MockHttpServletRequest("GET", "/api/users");
        remoteRequest.setRemoteAddr("192.168.1.50");
        filter.doFilter(remoteRequest, new MockHttpServletResponse(), mock(FilterChain.class));
        verify(rateLimiter).tryConsume(eq("api-service:ip:192.168.1.50"), eq(25L), eq(10.0));
    }

    @Test
    void attachesRateLimitHeadersOnAllowedRequests() throws Exception {
        when(rateLimiter.tryConsume("api-service:api-key:k1", 25L, 10.0))
                .thenReturn(new RateLimitResult(true, 25, 19, 0));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/items");
        request.addHeader("X-API-Key", "k1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(request, response);
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("25");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("19");
        assertThat(response.getHeader("Retry-After")).isNull();
    }

    @Test
    void returns429JsonErrorAndRetryAfterHeaderWhenExhausted() throws Exception {
        when(rateLimiter.tryConsume("api-service:api-key:k1", 25L, 10.0))
                .thenReturn(new RateLimitResult(false, 25, 0, 3));

        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/orders");
        request.addHeader("X-API-Key", "k1");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verifyNoInteractions(chain);
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(response.getContentType()).contains("application/json");
        assertThat(response.getHeader("X-RateLimit-Limit")).isEqualTo("25");
        assertThat(response.getHeader("X-RateLimit-Remaining")).isEqualTo("0");
        assertThat(response.getHeader("Retry-After")).isEqualTo("3");

        JsonNode json = objectMapper.readTree(response.getContentAsString());
        assertThat(json.get("status").asInt()).isEqualTo(429);
        assertThat(json.get("error").asString()).isEqualTo("Too Many Requests");
        assertThat(json.get("message").asString()).contains("Rate limit exceeded");
        assertThat(json.get("path").asString()).isEqualTo("/api/orders");
        assertThat(json.hasNonNull("timestamp")).isTrue();
        assertThat(meterRegistry.get("proxy.requests.rate_limited").tag("route", "api-service").counter().count())
                .isEqualTo(1.0);
    }
}
