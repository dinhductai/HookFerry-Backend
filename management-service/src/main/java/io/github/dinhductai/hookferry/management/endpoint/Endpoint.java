package io.github.dinhductai.hookferry.management.endpoint;

import java.util.UUID;

/**
 * A stored endpoint.
 *
 * @param ingestToken the secret in the endpoint's webhook URL; never logged, and never sent to another service
 * @param destinationUrl where deliveries go; may hold credentials, so it is never logged either
 * @param configVersion starts at 1 and rises by 1 with every change, so the services' copies apply only newer data
 */
public record Endpoint(
        UUID id,
        UUID projectId,
        String name,
        SourceType sourceType,
        EndpointStatus status,
        String ingestToken,
        String destinationUrl,
        DeliverySettings delivery,
        long configVersion) {

    @Override
    public String toString() {
        return "Endpoint[id=" + id + ", projectId=" + projectId + ", name=" + name + ", sourceType=" + sourceType
                + ", status=" + status + ", ingestToken=***, destinationUrl=***, delivery=" + delivery
                + ", configVersion=" + configVersion + "]";
    }
}
