package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The admin API's endpoint operations (FR-6, FR-7). Every change checks the version the caller read and raises the
 * endpoint's config_version, so the services' copies apply it (architecture: configuration changes, B3). A deleted
 * endpoint is a tombstone: the API no longer shows or changes it.
 */
@Service
public class EndpointService {

    private final EndpointRepository endpoints;
    private final ProjectRepository projects;
    private final Destinations destinations;

    public EndpointService(EndpointRepository endpoints, ProjectRepository projects, AdminProperties properties) {
        this.endpoints = endpoints;
        this.projects = projects;
        this.destinations = new Destinations(properties.allowedDestinationHosts());
    }

    @Transactional(readOnly = true)
    public List<EndpointView> listInProject(UUID projectId) {
        requireProject(projectId);
        return endpoints.findLiveInProject(projectId).stream()
                .map(EndpointView::of)
                .toList();
    }

    @Transactional(readOnly = true)
    public EndpointView get(UUID id) {
        return EndpointView.of(live(id));
    }

    /** A new, active Generic endpoint with a new ingest token (GitHub arrives in M2). */
    @Transactional
    public EndpointView create(UUID projectId, @Nullable String name, @Nullable String destinationUrl) {
        String validName = Names.require(name);
        String validDestination = destinations.require(destinationUrl);
        requireProject(projectId);
        return EndpointView.of(endpoints.insert(new EndpointSettings(
                UUID.randomUUID(),
                projectId,
                validName,
                SourceType.GENERIC,
                EndpointStatus.ACTIVE,
                IngestTokens.next(),
                validDestination)));
    }

    /** Changes the name, the destination, or both; a value left out stays as it is. */
    @Transactional
    public EndpointView edit(UUID id, long expectedVersion, @Nullable String name, @Nullable String destinationUrl) {
        String validName = name == null ? null : Names.require(name);
        String validDestination = destinationUrl == null ? null : destinations.require(destinationUrl);
        return change(
                id,
                expectedVersion,
                current -> new EndpointSettings(
                        current.id(),
                        current.projectId(),
                        validName == null ? current.name() : validName,
                        current.sourceType(),
                        current.status(),
                        current.ingestToken(),
                        validDestination == null ? current.destinationUrl() : validDestination));
    }

    @Transactional
    public EndpointView setEnabled(UUID id, long expectedVersion, boolean enabled) {
        EndpointStatus status = enabled ? EndpointStatus.ACTIVE : EndpointStatus.DISABLED;
        return change(id, expectedVersion, current -> withStatus(current, status));
    }

    /** A new token; the old one stops working once the services' copies have the change, with no grace period. */
    @Transactional
    public EndpointView rotateToken(UUID id, long expectedVersion) {
        return change(
                id,
                expectedVersion,
                current -> new EndpointSettings(
                        current.id(),
                        current.projectId(),
                        current.name(),
                        current.sourceType(),
                        current.status(),
                        IngestTokens.next(),
                        current.destinationUrl()));
    }

    /** Turns the endpoint into a tombstone; its events are kept (M1-5 Q1). */
    @Transactional
    public void delete(UUID id, long expectedVersion) {
        change(id, expectedVersion, current -> withStatus(current, EndpointStatus.DELETED));
    }

    private EndpointView change(UUID id, long expectedVersion, UnaryOperator<EndpointSettings> changed) {
        Endpoint current = live(id);
        if (current.configVersion() != expectedVersion) {
            throw RequestRefusedException.versionMismatch();
        }
        EndpointSettings next = changed.apply(settingsOf(current));
        return endpoints
                .update(next, expectedVersion)
                .map(EndpointView::of)
                // Changed between the read and the conditional update.
                .orElseThrow(RequestRefusedException::versionMismatch);
    }

    private Endpoint live(UUID id) {
        return endpoints
                .findById(id)
                .filter(endpoint -> endpoint.status() != EndpointStatus.DELETED)
                .orElseThrow(() -> RequestRefusedException.notFound("endpoint"));
    }

    private void requireProject(UUID projectId) {
        if (projects.findById(projectId).isEmpty()) {
            throw RequestRefusedException.notFound("project");
        }
    }

    private static EndpointSettings settingsOf(Endpoint endpoint) {
        return new EndpointSettings(
                endpoint.id(),
                endpoint.projectId(),
                endpoint.name(),
                endpoint.sourceType(),
                endpoint.status(),
                endpoint.ingestToken(),
                endpoint.destinationUrl());
    }

    private static EndpointSettings withStatus(EndpointSettings current, EndpointStatus status) {
        return new EndpointSettings(
                current.id(),
                current.projectId(),
                current.name(),
                current.sourceType(),
                status,
                current.ingestToken(),
                current.destinationUrl());
    }
}
