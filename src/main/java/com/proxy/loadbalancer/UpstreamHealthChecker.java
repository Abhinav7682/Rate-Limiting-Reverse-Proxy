package com.proxy.loadbalancer;

import com.proxy.config.HealthCheckProperties;
import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Periodically probes each configured upstream's health endpoint and updates {@link UpstreamHealthRegistry}.
 */
@Component
public class UpstreamHealthChecker {

    private static final Logger log = LoggerFactory.getLogger(UpstreamHealthChecker.class);

    private final HealthCheckProperties properties;
    private final RestClient healthCheckRestClient;
    private final UpstreamHealthRegistry healthRegistry;
    private final List<String> monitoredUpstreams;

    public UpstreamHealthChecker(
            ProxyProperties proxyProperties,
            HealthCheckProperties properties,
            @Qualifier("healthCheckRestClient") RestClient healthCheckRestClient,
            UpstreamHealthRegistry healthRegistry
    ) {
        this.properties = properties;
        this.healthCheckRestClient = healthCheckRestClient;
        this.healthRegistry = healthRegistry;

        Set<String> unique = new LinkedHashSet<>();
        for (RouteConfig route : proxyProperties.routes()) {
            for (String upstream : route.upstreams()) {
                unique.add(UpstreamHealthRegistry.normalize(upstream));
            }
        }
        this.monitoredUpstreams = List.copyOf(unique);
    }

    @Scheduled(
            fixedDelayString = "${proxy.health-check.interval:5s}",
            initialDelayString = "${proxy.health-check.interval:5s}"
    )
    public void scheduledProbe() {
        if (!properties.enabled()) {
            return;
        }
        probeAllUpstreams();
    }

    /**
     * Probes every configured upstream concurrently using virtual threads and awaits completion.
     */
    public void probeAllUpstreams() {
        if (monitoredUpstreams.isEmpty()) {
            return;
        }
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String upstream : monitoredUpstreams) {
                executor.submit(() -> probeUpstream(upstream));
            }
        }
    }

    public void probeUpstream(String upstream) {
        String normalized = UpstreamHealthRegistry.normalize(upstream);
        URI healthUri = URI.create(normalized + properties.path());
        boolean healthy;
        try {
            healthy = Boolean.TRUE.equals(healthCheckRestClient.get()
                    .uri(healthUri)
                    .exchange((request, response) -> response.getStatusCode().is2xxSuccessful()));
        } catch (RestClientException ex) {
            healthy = false;
        }

        boolean wasHealthy = healthRegistry.setHealthy(normalized, healthy);
        if (wasHealthy && !healthy) {
            log.warn("Upstream {} marked UNHEALTHY after failed health probe to {}", normalized, healthUri);
        } else if (!wasHealthy && healthy) {
            log.info("Upstream {} restored to HEALTHY after successful health probe to {}", normalized, healthUri);
        }
    }
}
