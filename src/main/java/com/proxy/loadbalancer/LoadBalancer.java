package com.proxy.loadbalancer;

import com.proxy.config.ProxyProperties.LoadBalancerStrategy;
import com.proxy.config.ProxyProperties.RouteConfig;
import java.util.List;

/**
 * Strategy interface for selecting an upstream instance from candidate targets for a route.
 */
public interface LoadBalancer {

    LoadBalancerStrategy strategy();

    UpstreamLease select(RouteConfig route, List<String> availableUpstreams);
}
