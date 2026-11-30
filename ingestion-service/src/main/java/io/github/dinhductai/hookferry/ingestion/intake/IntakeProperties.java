package io.github.dinhductai.hookferry.ingestion.intake;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Limits on what a webhook may send (FR-13).
 *
 * @param maxBodySize the largest body accepted, from {@code HOOKFERRY_INGESTION_MAX_BODY_BYTES}; 1 MiB by default and
 *     at most {@value #MAX_SUPPORTED_BODY_BYTES} bytes. A larger one gets 413 and is not stored.
 */
@ConfigurationProperties("hookferry.ingestion")
public record IntakeProperties(DataSize maxBodySize) {

    /**
     * 8 MiB: the largest body whose {@code event.accepted} message still fits in one RabbitMQ message, whose default
     * limit ({@code max_message_size}) is 16 MiB. Base64 makes 8 MiB 11,184,812 bytes; the request line and headers,
     * at most 8 KB ({@code server.max-http-request-header-size}), at most double in JSON; the rest of the envelope is
     * under 1 KiB. That leaves about 5 MiB of the broker's limit unused.
     */
    static final long MAX_SUPPORTED_BODY_BYTES = 8L * 1024 * 1024;

    public IntakeProperties {
        if (maxBodySize == null || maxBodySize.toBytes() < 1 || maxBodySize.toBytes() > MAX_SUPPORTED_BODY_BYTES) {
            throw new IllegalStateException("hookferry.ingestion.max-body-size (HOOKFERRY_INGESTION_MAX_BODY_BYTES)"
                    + " must be between 1 and " + MAX_SUPPORTED_BODY_BYTES + " bytes (8 MiB): a larger body would not"
                    + " fit in one RabbitMQ message after base64 encoding");
        }
    }

    public long maxBodyBytes() {
        return maxBodySize.toBytes();
    }
}
