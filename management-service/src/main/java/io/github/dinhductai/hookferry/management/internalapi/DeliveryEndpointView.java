package io.github.dinhductai.hookferry.management.internalapi;

import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import java.util.UUID;

/**
 * What Delivery needs to deliver an endpoint's events: the destination, and nothing of the ingest token.
 *
 * @param configurationEpoch the ID of Management's database (TD-18), added in M1-5
 */
public record DeliveryEndpointView(
        UUID endpointId,
        UUID projectId,
        String name,
        long configVersion,
        EndpointStatus status,
        String destinationUrl,
        UUID configurationEpoch) {

    static DeliveryEndpointView of(Endpoint endpoint, UUID configurationEpoch) {
        return new DeliveryEndpointView(
                endpoint.id(),
                endpoint.projectId(),
                endpoint.name(),
                endpoint.configVersion(),
                endpoint.status(),
                endpoint.destinationUrl(),
                configurationEpoch);
    }

    @Override
    public String toString() {
        return "DeliveryEndpointView[endpointId=" + endpointId + ", projectId=" + projectId + ", name=" + name
                + ", configVersion=" + configVersion + ", status=" + status
                + ", destinationUrl=***, configurationEpoch="
                + configurationEpoch + "]";
    }
}
