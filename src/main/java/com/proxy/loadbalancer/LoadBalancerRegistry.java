package com.proxy.loadbalancer;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Resolves the configured {@link LoadBalancer} implementation for each {@link LoadBalancerStrategy}.
 */
@Component
public class LoadBalancerRegistry {

    private final Map<LoadBalancerStrategy, LoadBalancer> strategies;

    public LoadBalancerRegistry(List<LoadBalancer> loadBalancers) {
        EnumMap<LoadBalancerStrategy, LoadBalancer> map = new EnumMap<>(LoadBalancerStrategy.class);
        for (LoadBalancer loadBalancer : loadBalancers) {
            LoadBalancer previous = map.put(loadBalancer.strategy(), loadBalancer);
            if (previous != null) {
                throw new IllegalStateException("Duplicate LoadBalancer registered for strategy: " + loadBalancer.strategy());
            }
        }
        this.strategies = Map.copyOf(map);
    }

    public LoadBalancer get(LoadBalancerStrategy strategy) {
        LoadBalancerStrategy resolved = strategy != null ? strategy : LoadBalancerStrategy.ROUND_ROBIN;
        LoadBalancer loadBalancer = strategies.get(resolved);
        if (loadBalancer == null) {
            throw new IllegalStateException("No LoadBalancer registered for strategy: " + resolved);
        }
        return loadBalancer;
    }
}
