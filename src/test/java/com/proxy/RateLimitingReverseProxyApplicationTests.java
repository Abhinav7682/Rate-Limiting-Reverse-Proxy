package com.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import com.proxy.config.CircuitBreakerProperties;
import com.proxy.config.HealthCheckProperties;
import com.proxy.config.ProxyProperties;
import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

@SpringBootTest
class RateLimitingReverseProxyApplicationTests {

    @Autowired
    private ProxyProperties proxyProperties;

    @Autowired
    private HealthCheckProperties healthCheckProperties;

    @Autowired
    private CircuitBreakerProperties circuitBreakerProperties;

    @Autowired
    private Environment environment;

    @Test
    void contextLoadsAndBindsConfigurationProperties() {
        assertThat(environment.getProperty("spring.threads.virtual.enabled", Boolean.class)).isTrue();
        assertThat(environment.getProperty("spring.data.redis.host")).isEqualTo("localhost");
        assertThat(environment.getProperty("spring.data.redis.port", Integer.class)).isEqualTo(6379);

        assertThat(healthCheckProperties.enabled()).isTrue();
        assertThat(healthCheckProperties.interval()).isEqualTo(Duration.ofSeconds(5));
        assertThat(healthCheckProperties.timeout()).isEqualTo(Duration.ofSeconds(1));
        assertThat(healthCheckProperties.path()).isEqualTo("/health");

        assertThat(circuitBreakerProperties.failureThreshold()).isEqualTo(5);
        assertThat(circuitBreakerProperties.cooldown()).isEqualTo(Duration.ofSeconds(15));

        assertThat(proxyProperties.routes()).hasSize(1);
        ProxyProperties.RouteConfig route = proxyProperties.routes().getFirst();
        assertThat(route.id()).isEqualTo("api-service");
        assertThat(route.pathPrefix()).isEqualTo("/api");
        assertThat(route.upstreams()).containsExactly("http://localhost:8081", "http://localhost:8082");
        assertThat(route.rateLimitCapacity()).isEqualTo(100);
        assertThat(route.rateLimitRefillPerSecond()).isEqualTo(50);
        assertThat(route.loadBalancerStrategy()).isEqualTo(LoadBalancerStrategy.ROUND_ROBIN);
    }
}
