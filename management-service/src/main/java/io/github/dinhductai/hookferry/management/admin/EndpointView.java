package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.util.UUID;

/**
 * An endpoint as the admin API shows it to the operator. It holds the ingest token, which the operator needs to
 * configure the provider (M1-5 Q3; encrypted at rest from M1-8), and the destination; neither is ever logged.
 *
 * @param version the endpoint's config_version, also its ETag
 */
public record EndpointView(
        UUID id,
        UUID projectId,
        String name,
        SourceType sourceType,
        EndpointStatus status,
        String ingestToken,
        String destinationUrl,
        long version) {

    static EndpointView of(Endpoint endpoint) {
        return new EndpointView(
                endpoint.id(),
                endpoint.projectId(),
                endpoint.name(),
                endpoint.sourceType(),
                endpoint.status(),
                endpoint.ingestToken(),
                endpoint.destinationUrl(),
                endpoint.configVersion());
    }

    @Override
    public String toString() {
        return "EndpointView[id=" + id + ", projectId=" + projectId + ", name=" + name + ", sourceType=" + sourceType
                + ", status=" + status + ", ingestToken=***, destinationUrl=***, version=" + version + "]";
    }
}
