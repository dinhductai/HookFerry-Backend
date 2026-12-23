package io.github.dinhductai.hookferry.delivery.config;

import java.util.UUID;

/**
 * One endpoint's configuration as Delivery keeps it, after {@link DeliveryViewValidator} has checked it.
 *
 * @param destinationUrl where events are delivered; it may hold credentials, so it is never logged
 */
public record ReplicatedEndpoint(
        UUID endpointId,
        UUID projectId,
        String name,
        long configVersion,
        EndpointStatus status,
        String destinationUrl,
        DeliverySettings delivery) {

    /** With the default delivery settings. */
    public ReplicatedEndpoint(
            UUID endpointId,
            UUID projectId,
            String name,
            long configVersion,
            EndpointStatus status,
            String destinationUrl) {
        this(endpointId, projectId, name, configVersion, status, destinationUrl, DeliverySettings.DEFAULT);
    }

    @Override
    public String toString() {
        return "ReplicatedEndpoint[endpointId=" + endpointId + ", projectId=" + projectId + ", name=" + name
                + ", configVersion=" + configVersion + ", status=" + status + ", destinationUrl=***, delivery="
                + delivery + "]";
    }
}
