package io.github.dinhductai.hookferry.management.admin;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The admin API's settings.
 *
 * @param allowedDestinationHosts if not empty, the only hosts a destination may name, the same list as Delivery's
 *     ({@code HOOKFERRY_DELIVERY_ALLOWED_HOSTS}); empty, the default since M1-6, allows any host
 * @param allowPrivateDestinations whether a destination may resolve to a loopback, private, shared or link-local
 *     address, the same setting as Delivery's ({@code HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS}); {@code false} by default
 */
@ConfigurationProperties("hookferry.admin")
public record AdminProperties(List<String> allowedDestinationHosts, boolean allowPrivateDestinations) {

    public AdminProperties {
        allowedDestinationHosts = allowedDestinationHosts == null ? List.of() : List.copyOf(allowedDestinationHosts);
    }
}
