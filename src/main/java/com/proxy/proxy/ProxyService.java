package com.proxy.proxy;

import com.proxy.config.ProxyProperties.RouteConfig;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/**
 * Forwards matched HTTP requests to upstream targets using RestClient while preserving
 * HTTP methods, query parameters, bodies, status codes, and non-hop-by-hop headers.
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

    public ProxyService(RestClient proxyRestClient) {
        this.restClient = proxyRestClient;
    }

    public ResponseEntity<?> forward(RouteConfig route, HttpServletRequest request, byte[] body) {
        String upstreamBase = selectUpstream(route);
        URI targetUri = buildTargetUri(upstreamBase, request);
        HttpMethod method = HttpMethod.valueOf(request.getMethod());
        HttpHeaders outgoingHeaders = extractForwardRequestHeaders(request);

        RestClient.RequestBodySpec requestSpec = restClient
                .method(method)
                .uri(targetUri)
                .headers(headers -> headers.addAll(outgoingHeaders));

        if (body != null && body.length > 0) {
            requestSpec.body(body);
        }

        try {
            return requestSpec.exchange((clientRequest, clientResponse) -> {
                byte[] responseBody = clientResponse.getBody().readAllBytes();
                HttpHeaders responseHeaders = filterResponseHeaders(clientResponse.getHeaders());
                return ResponseEntity
                        .status(clientResponse.getStatusCode())
                        .headers(responseHeaders)
                        .body(responseBody);
            });
        } catch (ResourceAccessException ex) {
            ProxyErrorResponse error = new ProxyErrorResponse(
                    Instant.now(),
                    HttpStatus.BAD_GATEWAY.value(),
                    HttpStatus.BAD_GATEWAY.getReasonPhrase(),
                    "Upstream request failed for route '" + route.id() + "': " + ex.getMessage(),
                    request.getRequestURI()
            );
            return ResponseEntity
                    .status(HttpStatus.BAD_GATEWAY)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(error);
        }
    }

    private String selectUpstream(RouteConfig route) {
        // Phase 1 uses the first configured upstream; later phases plug in load balancing here.
        return route.upstreams().getFirst();
    }

    private static URI buildTargetUri(String upstreamBase, HttpServletRequest request) {
        String base = upstreamBase.endsWith("/")
                ? upstreamBase.substring(0, upstreamBase.length() - 1)
                : upstreamBase;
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
}
