package io.github.dinhductai.hookferry.bff.management;

import io.github.dinhductai.hookferry.bff.relay.UpstreamSettings;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where Management's admin API is, and how long a relayed request may take (M1-5).
 *
 * @param url Management's base URL, from {@code HOOKFERRY_MANAGEMENT_URL}: scheme, host and port only
 * @param connectTimeout the longest wait for the connection
 * @param responseTimeout the longest wait for Management's whole answer, body included
 */
@ConfigurationProperties("hookferry.management")
public record ManagementApiProperties(URI url, Duration connectTimeout, Duration responseTimeout) {

    public ManagementApiProperties {
        UpstreamSettings.requireBaseUrl(
                url, "hookferry.management.url (HOOKFERRY_MANAGEMENT_URL)", "http://127.0.0.1:8091");
        UpstreamSettings.requirePositive(connectTimeout, "hookferry.management.connect-timeout");
        UpstreamSettings.requirePositive(responseTimeout, "hookferry.management.response-timeout");
    }

    String origin() {
        return UpstreamSettings.origin(url);
    }
}
