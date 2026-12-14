package io.github.dinhductai.hookferry.management.internalapi;

import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import io.github.dinhductai.hookferry.management.security.Sha256;
import java.util.UUID;

/**
 * What Ingestion needs to accept an endpoint's webhooks: no destination, and the ingest token only as its hash.
 *
 * @param ingestTokenSha256 SHA-256 of the token's UTF-8 bytes, as 64 lowercase hexadecimal characters
 * @param configurationEpoch the ID of Management's database (TD-18), added in M1-5
 */
public record IngestionEndpointView(
        UUID endpointId,
        long configVersion,
        EndpointStatus status,
        SourceType sourceType,
        String ingestTokenSha256,
        UUID configurationEpoch) {

    static IngestionEndpointView of(Endpoint endpoint, UUID configurationEpoch) {
        return new IngestionEndpointView(
                endpoint.id(),
                endpoint.configVersion(),
                endpoint.status(),
                endpoint.sourceType(),
                Sha256.hex(endpoint.ingestToken()),
                configurationEpoch);
    }
}
