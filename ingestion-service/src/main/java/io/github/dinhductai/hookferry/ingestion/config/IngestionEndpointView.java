package io.github.dinhductai.hookferry.ingestion.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.jspecify.annotations.Nullable;

/**
 * One endpoint in {@link IngestionEndpointList}, unchecked. Identifiers and enum values stay strings, so that a bad
 * value reaches {@link IngestionViewValidator} as data rather than as a parser exception that quotes it.
 *
 * @param ingestTokenSha256 SHA-256 of the ingest token's UTF-8 bytes, as 64 lowercase hexadecimal characters
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record IngestionEndpointView(
        @Nullable String endpointId,
        @Nullable Long configVersion,
        @Nullable String status,
        @Nullable String sourceType,
        @Nullable String ingestTokenSha256) {

    @Override
    public String toString() {
        return "IngestionEndpointView[endpointId=" + endpointId + ", configVersion=" + configVersion + ", status="
                + status + ", sourceType=" + sourceType + ", ingestTokenSha256=***]";
    }
}
