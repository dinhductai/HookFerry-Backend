package io.github.dinhductai.hookferry.management.endpoint;

import java.util.UUID;

/**
 * The configured values of an endpoint, without the version that Management assigns.
 *
 * @param ingestToken the secret in the endpoint's webhook URL; never logged, and never sent to another service
 * @param destinationUrl where deliveries go; may hold credentials, so it is never logged either
 */
public record EndpointSettings(
        UUID id,
        UUID projectId,
        String name,
        SourceType sourceType,
        EndpointStatus status,
        String ingestToken,
        String destinationUrl,
        DeliverySettings delivery) {

    /** With the default delivery settings. */
    public EndpointSettings(
            UUID id,
            UUID projectId,
            String name,
            SourceType sourceType,
            EndpointStatus status,
            String ingestToken,
            String destinationUrl) {
        this(id, projectId, name, sourceType, status, ingestToken, destinationUrl, DeliverySettings.DEFAULT);
    }

    @Override
    public String toString() {
        return "EndpointSettings[id=" + id + ", projectId=" + projectId + ", name=" + name + ", sourceType="
                + sourceType + ", status=" + status + ", ingestToken=***, destinationUrl=***, delivery=" + delivery
                + "]";
    }
}
