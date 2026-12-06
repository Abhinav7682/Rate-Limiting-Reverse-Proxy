package com.proxy.proxy;

import com.proxy.config.ProxyProperties.RouteConfig;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * Entry point controller for reverse proxy forwarding across GET, POST, PUT, and DELETE.
 */
@RestController
public class ProxyController {

    private final RouteMatcher routeMatcher;
    private final ProxyService proxyService;

    public ProxyController(RouteMatcher routeMatcher, ProxyService proxyService) {
        this.routeMatcher = routeMatcher;
        this.proxyService = proxyService;
    }

    @RequestMapping(
            value = "/**",
            method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.DELETE}
    )
    public ResponseEntity<?> proxyRequest(HttpServletRequest request) throws IOException {
        String requestPath = request.getRequestURI();
        Optional<RouteConfig> matchedRoute = routeMatcher.match(requestPath);
        if (matchedRoute.isEmpty()) {
            ProxyErrorResponse notFound = new ProxyErrorResponse(
                    Instant.now(),
                    HttpStatus.NOT_FOUND.value(),
                    HttpStatus.NOT_FOUND.getReasonPhrase(),
                    "No route matched path: " + requestPath,
                    requestPath
            );
            return ResponseEntity
                    .status(HttpStatus.NOT_FOUND)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(notFound);
        }

        byte[] body = request.getInputStream().readAllBytes();
        return proxyService.forward(matchedRoute.get(), request, body);
    }
}
