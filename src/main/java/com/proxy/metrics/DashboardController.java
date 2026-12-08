package com.proxy.metrics;

import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Explicitly serves the static monitoring UI at {@code /dashboard} so it is not shadowed by the
 * catch-all {@code /**} reverse proxy mapping.
 */
@Controller
public class DashboardController {

    private static final Resource DASHBOARD_HTML = new ClassPathResource("static/dashboard/index.html");

    @GetMapping(
            value = {"/dashboard", "/dashboard/", "/dashboard/index.html"},
            produces = MediaType.TEXT_HTML_VALUE
    )
    public ResponseEntity<Resource> dashboard() {
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body(DASHBOARD_HTML);
    }
}
