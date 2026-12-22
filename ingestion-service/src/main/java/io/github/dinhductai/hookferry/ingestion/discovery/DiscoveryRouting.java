package io.github.dinhductai.hookferry.ingestion.discovery;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalancerInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * How calls to HookFerry's own services find them (M1-11). With discovery on ({@code HOOKFERRY_DISCOVERY_ENABLED}),
 * their URLs name a service, such as {@code http://management-service}, and LoadBalancer picks one of its registered
 * instances for each call; while Eureka is down it keeps using the instances it last fetched. With discovery off, the
 * default, the URLs are static and nothing changes. Only the clients for HookFerry's services use it, never Keycloak's.
 */
@Component
public class DiscoveryRouting {

    private final @Nullable LoadBalancerInterceptor loadBalancer;

    DiscoveryRouting(
            @Value("${hookferry.discovery.enabled:false}") boolean enabled,
            ObjectProvider<LoadBalancerInterceptor> loadBalancer) {
        // getObject fails the start if discovery is on but LoadBalancer is missing, rather than calling a service name.
        this.loadBalancer = enabled ? loadBalancer.getObject() : null;
    }

    /** Adds LoadBalancer to the builder when discovery is on; returns the builder. */
    public RestClient.Builder apply(RestClient.Builder builder) {
        return loadBalancer == null ? builder : builder.requestInterceptor(loadBalancer);
    }
}
