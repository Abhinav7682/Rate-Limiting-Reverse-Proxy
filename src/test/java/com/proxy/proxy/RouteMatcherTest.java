package com.proxy.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.List;
import org.junit.jupiter.api.Test;

class RouteMatcherTest {

    @Test
    void matchesLongestPrefixAndRespectsSegmentBoundaries() {
        RouteConfig apiRoute = new RouteConfig(
                "api", "/api", List.of("http://localhost:8081"), 10, 5, LoadBalancerStrategy.ROUND_ROBIN
        );
        RouteConfig apiV2Route = new RouteConfig(
                "api-v2", "/api/v2/", List.of("http://localhost:8082"), 20, 10, LoadBalancerStrategy.ROUND_ROBIN
        );
        RouteMatcher matcher = new RouteMatcher(new ProxyProperties(List.of(apiRoute, apiV2Route)));

        assertThat(matcher.match("/api")).contains(apiRoute);
        assertThat(matcher.match("/api/users")).contains(apiRoute);
        assertThat(matcher.match("/api/v2")).contains(apiV2Route);
        assertThat(matcher.match("/api/v2/orders/42")).contains(apiV2Route);

        // Must not match /apiv2 just because it starts with "/api"
        assertThat(matcher.match("/apiv2/users")).isEmpty();
        assertThat(matcher.match("/unknown")).isEmpty();
        assertThat(matcher.match("")).isEmpty();
        assertThat(matcher.match(null)).isEmpty();
    }
}
