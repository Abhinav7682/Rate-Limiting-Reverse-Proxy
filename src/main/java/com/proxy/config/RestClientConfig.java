package com.proxy.config;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * Configures RestClients backed by JDK HttpClient for virtual-thread-friendly upstream calls
 * and short-timeout health probes.
 *
 * <p>Note: JDK {@link HttpClient} leaves {@code jdk.httpclient.connectionPoolSize} unbounded ({@code 0})
 * by default, so high-concurrency virtual-thread traffic (e.g., 600+ VUs) is not capped by a small
 * fixed per-route connection limit.
 */
@Configuration
public class RestClientConfig {

    @Bean
    @Primary
    public RestClient proxyRestClient(RestClient.Builder builder) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor())
                // Preserve upstream 3xx responses instead of silently following redirects.
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofSeconds(30));

        return builder
                .requestFactory(requestFactory)
                .build();
    }

    @Bean
    public RestClient healthCheckRestClient(RestClient.Builder builder, HealthCheckProperties properties) {
        Duration timeout = properties.timeout();
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();

        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(timeout);

        return builder
                .requestFactory(requestFactory)
                .build();
    }
}
