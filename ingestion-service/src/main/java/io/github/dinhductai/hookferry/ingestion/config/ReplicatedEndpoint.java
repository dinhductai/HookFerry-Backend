package io.github.dinhductai.hookferry.ingestion.config;

import java.util.UUID;

/**
 * One endpoint's configuration as Ingestion keeps it, after {@link IngestionViewValidator} has checked it.
 *
 * @param ingestTokenSha256 the 32 bytes of SHA-256 over the ingest token's UTF-8 bytes
 */
public record ReplicatedEndpoint(
        UUID endpointId, long configVersion, EndpointStatus status, SourceType sourceType, byte[] ingestTokenSha256) {

    @Override
    public String toString() {
        return "ReplicatedEndpoint[endpointId=" + endpointId + ", configVersion=" + configVersion + ", status=" + status
                + ", sourceType=" + sourceType + ", ingestTokenSha256=***]";
    }
}
