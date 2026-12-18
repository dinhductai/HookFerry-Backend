package io.github.dinhductai.hookferry.bff.ingestion;

import io.github.dinhductai.hookferry.bff.relay.UpstreamSettings;
import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Where Ingestion's status API is (M1-9), and how long a relayed request may take.
 *
 * @param url Ingestion's base URL, from {@code HOOKFERRY_INGESTION_URL}: scheme, host and port only
 * @param connectTimeout the longest wait for the connection
 * @param responseTimeout the longest wait for Ingestion's whole answer
 */
@ConfigurationProperties("hookferry.ingestion")
public record IngestionApiProperties(URI url, Duration connectTimeout, Duration responseTimeout) {

    public IngestionApiProperties {
        UpstreamSettings.requireBaseUrl(
                url, "hookferry.ingestion.url (HOOKFERRY_INGESTION_URL)", "http://127.0.0.1:8092");
        UpstreamSettings.requirePositive(connectTimeout, "hookferry.ingestion.connect-timeout");
        UpstreamSettings.requirePositive(responseTimeout, "hookferry.ingestion.response-timeout");
    }

    /** {@code http://host:port}, without the trailing slash a base URL may have. */
    String origin() {
        return UpstreamSettings.origin(url);
    }
}
