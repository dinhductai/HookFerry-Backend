package io.github.dinhductai.hookferry.ingestion.intake;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Limits on what a webhook may send (FR-13).
 *
 * @param maxBodySize the largest body accepted, from {@code HOOKFERRY_INGESTION_MAX_BODY_BYTES}; 1 MiB by default. A
 *     larger one gets 413 and is not stored.
 */
@ConfigurationProperties("hookferry.ingestion")
public record IntakeProperties(DataSize maxBodySize) {

    /** The body is held in a byte array: Java's largest is a few bytes under {@link Integer#MAX_VALUE}. */
    static final long LARGEST_BODY_BYTES = Integer.MAX_VALUE - 8;

    public IntakeProperties {
        if (maxBodySize == null || maxBodySize.toBytes() < 1 || maxBodySize.toBytes() > LARGEST_BODY_BYTES) {
            throw new IllegalStateException("hookferry.ingestion.max-body-size (HOOKFERRY_INGESTION_MAX_BODY_BYTES)"
                    + " must be between 1 and " + LARGEST_BODY_BYTES + " bytes");
        }
    }

    public long maxBodyBytes() {
        return maxBodySize.toBytes();
    }
}
