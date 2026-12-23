package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.DeliverySettings;
import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.util.UUID;

/**
 * An endpoint as the admin API shows it to the operator. It holds the ingest token, which the operator needs to
 * configure the provider (M1-5 Q3; stored encrypted, M1-8), but only the destination's host: the destination is
 * write-only once saved (FR-51, M1-7), since its path or query may hold credentials. Neither is ever logged.
 *
 * @param destinationHost the destination's host, with a port that is not the scheme's default
 * @param destination the destination for display, {@code https://hooks.example.com/…}: never its path or query
 * @param maxAttempts how Delivery sends its webhooks, with the next two: {@link DeliverySettings}
 * @param version the endpoint's config_version, also its ETag
 */
public record EndpointView(
        UUID id,
        UUID projectId,
        String name,
        SourceType sourceType,
        EndpointStatus status,
        String ingestToken,
        String destinationHost,
        String destination,
        int maxAttempts,
        int timeoutSeconds,
        int maxConcurrentAttempts,
        long version) {

    static EndpointView of(Endpoint endpoint) {
        DestinationDisplay destination = DestinationDisplay.of(endpoint.destinationUrl());
        return new EndpointView(
                endpoint.id(),
                endpoint.projectId(),
                endpoint.name(),
                endpoint.sourceType(),
                endpoint.status(),
                endpoint.ingestToken(),
                destination.host(),
                destination.display(),
                endpoint.delivery().maxAttempts(),
                endpoint.delivery().timeoutSeconds(),
                endpoint.delivery().maxConcurrentAttempts(),
                endpoint.configVersion());
    }

    @Override
    public String toString() {
        return "EndpointView[id=" + id + ", projectId=" + projectId + ", name=" + name + ", sourceType=" + sourceType
                + ", status=" + status + ", ingestToken=***, destinationHost=" + destinationHost + ", destination="
                + destination
                + ", maxAttempts=" + maxAttempts + ", timeoutSeconds=" + timeoutSeconds + ", maxConcurrentAttempts="
                + maxConcurrentAttempts + ", version=" + version + "]";
    }
}
