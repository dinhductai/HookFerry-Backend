package io.github.dinhductai.hookferry.bff.delivery;

import io.github.dinhductai.hookferry.bff.relay.UpstreamSettings;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where Delivery's query API is, and how long a relayed request may take.
 *
 * @param url Delivery's base URL, from {@code HOOKFERRY_DELIVERY_URL}: scheme, host and port only
 * @param connectTimeout the longest wait for the connection
 * @param responseTimeout the longest wait for Delivery's whole answer, body included
 */
@ConfigurationProperties("hookferry.delivery")
public record DeliveryApiProperties(URI url, Duration connectTimeout, Duration responseTimeout) {

    public DeliveryApiProperties {
        UpstreamSettings.requireBaseUrl(
                url, "hookferry.delivery.url (HOOKFERRY_DELIVERY_URL)", "http://127.0.0.1:8093");
        UpstreamSettings.requirePositive(connectTimeout, "hookferry.delivery.connect-timeout");
        UpstreamSettings.requirePositive(responseTimeout, "hookferry.delivery.response-timeout");
    }

    /** {@code http://host:port}, without the trailing slash a base URL may have. */
    String origin() {
        return UpstreamSettings.origin(url);
    }
}
