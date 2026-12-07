package com.proxy.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables scheduled background tasks such as upstream health probing unless disabled.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(prefix = "proxy.health-check", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {
}
