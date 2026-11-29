package io.github.dinhductai.hookferry.management.internalapi;

import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import java.util.UUID;

/** What Delivery needs to deliver an endpoint's events: the destination, and nothing of the ingest token. */
public record DeliveryEndpointView(
        UUID endpointId,
        UUID projectId,
        String name,
        long configVersion,
        EndpointStatus status,
        String destinationUrl) {

    static DeliveryEndpointView of(Endpoint endpoint) {
        return new DeliveryEndpointView(
                endpoint.id(),
                endpoint.projectId(),
                endpoint.name(),
                endpoint.configVersion(),
                endpoint.status(),
                endpoint.destinationUrl());
    }

    @Override
    public String toString() {
        return "DeliveryEndpointView[endpointId=" + endpointId + ", projectId=" + projectId + ", name=" + name
                + ", configVersion=" + configVersion + ", status=" + status + ", destinationUrl=***]";
    }
}
