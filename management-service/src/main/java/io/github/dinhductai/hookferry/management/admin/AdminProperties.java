package io.github.dinhductai.hookferry.management.admin;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The admin API's settings.
 *
 * @param allowedDestinationHosts the skeleton's allow-list, the same as Delivery's ({@code
 *     HOOKFERRY_DELIVERY_ALLOWED_HOSTS}): a destination is saved only to one of these hosts, until M1-6
 */
@ConfigurationProperties("hookferry.admin")
public record AdminProperties(List<String> allowedDestinationHosts) {

    public AdminProperties {
        allowedDestinationHosts = allowedDestinationHosts == null ? List.of() : List.copyOf(allowedDestinationHosts);
    }
}
