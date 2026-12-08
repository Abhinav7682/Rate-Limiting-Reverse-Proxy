package com.proxy.proxy;

import com.proxy.config.ProxyProperties.RouteConfig;
import com.proxy.loadbalancer.LoadBalancer;
import com.proxy.loadbalancer.LoadBalancerRegistry;
import com.proxy.loadbalancer.UpstreamHealthRegistry;
import com.proxy.loadbalancer.UpstreamLease;
import com.proxy.metrics.ProxyMetrics;
import com.proxy.resilience.CircuitBreaker;
import com.proxy.resilience.CircuitBreakerRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * Forwards matched HTTP requests to healthy, circuit-permitted upstream targets selected by the
 * route's configured {@link LoadBalancer}, returning 503 Service Unavailable when no upstream is available.
 */
@Service
public class ProxyService {

    private static final Set<String> HOP_BY_HOP_AND_TRANSPORT_HEADERS = Set.of(
            "connection",
            "keep-alive",
            "proxy-authenticate",
            "proxy-authorization",
            "te",
            "trailer",
            "trailers",
            "transfer-encoding",
            "upgrade",
            // Transport-managed headers that must be recomputed by the HTTP client / server.
            "host",
            "content-length",
            "expect"
    );

    private final RestClient restClient;
    private final LoadBalancerRegistry loadBalancerRegistry;
    private final UpstreamHealthRegistry healthRegistry;
    private final CircuitBreakerRegistry circuitBreakerRegistry;
    private final ProxyMetrics proxyMetrics;

    public ProxyService(
            @Qualifier("proxyRestClient") RestClient proxyRestClient,
            LoadBalancerRegistry loadBalancerRegistry,
            UpstreamHealthRegistry healthRegistry,
            CircuitBreakerRegistry circuitBreakerRegistry,
            ProxyMetrics proxyMetrics
    ) {
        this.restClient = proxyRestClient;
        this.loadBalancerRegistry = loadBalancerRegistry;
        this.healthRegistry = healthRegistry;
        this.circuitBreakerRegistry = circuitBreakerRegistry;
        this.proxyMetrics = proxyMetrics;
    }

    public ResponseEntity<?> forward(RouteConfig route, HttpServletRequest request, byte[] body) {
        Optional<AcquiredUpstream> acquired = acquireUpstream(route);
        if (acquired.isEmpty()) {
            ResponseEntity<ProxyErrorResponse> unavailable = buildServiceUnavailableResponse(route, request.getRequestURI());
            proxyMetrics.recordForwardedRequest(route.id(), unavailable.getStatusCode().value());
            return unavailable;
        }

        try (AcquiredUpstream target = acquired.get()) {
            URI targetUri = buildTargetUri(target.lease().upstream(), request);
            HttpMethod method = HttpMethod.valueOf(request.getMethod());
            HttpHeaders outgoingHeaders = extractForwardRequestHeaders(request);

            RestClient.RequestBodySpec requestSpec = restClient
                    .method(method)
                    .uri(targetUri)
                    .headers(headers -> headers.addAll(outgoingHeaders));

            if (body != null && body.length > 0) {
                requestSpec.body(body);
            }

            boolean outcomeRecorded = false;
            long startNanos = System.nanoTime();
            try {
                ResponseEntity<byte[]> response = requestSpec.exchange((clientRequest, clientResponse) -> {
                    byte[] responseBody = clientResponse.getBody().readAllBytes();
                    HttpHeaders responseHeaders = filterResponseHeaders(clientResponse.getHeaders());
                    return ResponseEntity
                            .status(clientResponse.getStatusCode())
                            .headers(responseHeaders)
                            .body(responseBody);
                });
                if (response != null && response.getStatusCode().is5xxServerError()) {
                    target.circuitBreaker().recordFailure();
                } else {
                    target.circuitBreaker().recordSuccess();
                }
                outcomeRecorded = true;
                int statusCode = response != null
                        ? response.getStatusCode().value()
                        : HttpStatus.BAD_GATEWAY.value();
                proxyMetrics.recordForwardedRequest(route.id(), statusCode);
                return response;
            } catch (ResourceAccessException ex) {
                target.circuitBreaker().recordFailure();
                outcomeRecorded = true;
                ProxyErrorResponse error = new ProxyErrorResponse(
                        Instant.now(),
                        HttpStatus.BAD_GATEWAY.value(),
                        HttpStatus.BAD_GATEWAY.getReasonPhrase(),
                        "Upstream request failed for route '" + route.id() + "': " + ex.getMessage(),
                        request.getRequestURI()
                );
                proxyMetrics.recordForwardedRequest(route.id(), HttpStatus.BAD_GATEWAY.value());
                return ResponseEntity
                        .status(HttpStatus.BAD_GATEWAY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(error);
            } finally {
                proxyMetrics.recordUpstreamLatency(route.id(), Duration.ofNanos(System.nanoTime() - startNanos));
                if (!outcomeRecorded) {
                    target.circuitBreaker().recordFailure();
                }
            }
        }
    }

    private Optional<AcquiredUpstream> acquireUpstream(RouteConfig route) {
        List<String> healthyCandidates = new ArrayList<>();
        for (String upstream : route.upstreams()) {
            if (healthRegistry.isHealthy(upstream)) {
                healthyCandidates.add(upstream);
            }
        }
        if (healthyCandidates.isEmpty()) {
            return Optional.empty();
        }

        LoadBalancer loadBalancer = loadBalancerRegistry.get(route.loadBalancerStrategy());
        while (!healthyCandidates.isEmpty()) {
            List<String> available = healthyCandidates.stream()
                    .filter(upstream -> circuitBreakerRegistry.getOrCreate(upstream).isAvailable())
                    .toList();
            if (available.isEmpty()) {
                return Optional.empty();
            }

            UpstreamLease lease = loadBalancer.select(route, available);
            CircuitBreaker breaker = circuitBreakerRegistry.getOrCreate(lease.upstream());
            if (breaker.tryAcquirePermission()) {
                return Optional.of(new AcquiredUpstream(lease, breaker));
            }
            // Another concurrent request claimed the sole HALF_OPEN probe slot; release and retry remaining nodes.
            lease.close();
            healthyCandidates.remove(lease.upstream());
        }
        return Optional.empty();
    }

    private static ResponseEntity<ProxyErrorResponse> buildServiceUnavailableResponse(RouteConfig route, String path) {
        ProxyErrorResponse error = new ProxyErrorResponse(
                Instant.now(),
                HttpStatus.SERVICE_UNAVAILABLE.value(),
                HttpStatus.SERVICE_UNAVAILABLE.getReasonPhrase(),
                "No healthy upstream available for route '" + route.id() + "'",
                path
        );
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(error);
    }

    private static URI buildTargetUri(String upstreamBase, HttpServletRequest request) {
        String base = UpstreamHealthRegistry.normalize(upstreamBase);
        String path = request.getRequestURI();
        String query = request.getQueryString();
        StringBuilder target = new StringBuilder(base.length() + path.length() + (query != null ? query.length() + 1 : 0));
        target.append(base).append(path);
        if (query != null && !query.isEmpty()) {
            target.append('?').append(query);
        }
        return URI.create(target.toString());
    }

    private static HttpHeaders extractForwardRequestHeaders(HttpServletRequest request) {
        Set<String> connectionTokens = parseConnectionHeaderTokens(request.getHeaders(HttpHeaders.CONNECTION));
        HttpHeaders headers = new HttpHeaders();
        Enumeration<String> headerNames = request.getHeaderNames();
        while (headerNames.hasMoreElements()) {
            String name = headerNames.nextElement();
            if (isHopByHopOrRestricted(name, connectionTokens)) {
                continue;
            }
            List<String> values = Collections.list(request.getHeaders(name));
            headers.addAll(name, values);
        }
        return headers;
    }

    private static HttpHeaders filterResponseHeaders(HttpHeaders upstreamHeaders) {
        Set<String> connectionTokens = parseConnectionHeaderTokens(
                Collections.enumeration(upstreamHeaders.getOrEmpty(HttpHeaders.CONNECTION))
        );
        HttpHeaders filtered = new HttpHeaders();
        upstreamHeaders.forEach((name, values) -> {
            if (!isHopByHopOrRestricted(name, connectionTokens)) {
                filtered.addAll(name, values);
            }
        });
        return filtered;
    }

    private static Set<String> parseConnectionHeaderTokens(Enumeration<String> connectionHeaders) {
        if (connectionHeaders == null) {
            return Set.of();
        }
        Set<String> tokens = new HashSet<>();
        while (connectionHeaders.hasMoreElements()) {
            String headerValue = connectionHeaders.nextElement();
            for (String token : headerValue.split(",")) {
                String trimmed = token.trim().toLowerCase(Locale.ROOT);
                if (!trimmed.isEmpty()) {
                    tokens.add(trimmed);
                }
            }
        }
        return tokens;
    }

    private static boolean isHopByHopOrRestricted(String headerName, Set<String> connectionTokens) {
        String lower = headerName.toLowerCase(Locale.ROOT);
        return HOP_BY_HOP_AND_TRANSPORT_HEADERS.contains(lower) || connectionTokens.contains(lower);
    }

    private record AcquiredUpstream(UpstreamLease lease, CircuitBreaker circuitBreaker) implements AutoCloseable {
        @Override
        public void close() {
            lease.close();
        }
    }
}
