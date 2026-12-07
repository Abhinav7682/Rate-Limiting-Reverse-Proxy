package com.proxy;

import com.proxy.config.CircuitBreakerProperties;
import com.proxy.config.HealthCheckProperties;
import com.proxy.config.ProxyProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({
        ProxyProperties.class,
        HealthCheckProperties.class,
        CircuitBreakerProperties.class
})
public class RateLimitingReverseProxyApplication {

	public static void main(String[] args) {
		SpringApplication.run(RateLimitingReverseProxyApplication.class, args);
	}

}
