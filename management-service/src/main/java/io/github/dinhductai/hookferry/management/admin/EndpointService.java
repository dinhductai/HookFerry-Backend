package io.github.dinhductai.hookferry.management.admin;

import io.github.dinhductai.hookferry.management.endpoint.DeliverySettings;
import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import io.github.dinhductai.hookferry.management.endpoint.EndpointRepository;
import io.github.dinhductai.hookferry.management.endpoint.EndpointSettings;
import io.github.dinhductai.hookferry.management.endpoint.EndpointStatus;
import io.github.dinhductai.hookferry.management.endpoint.ProjectRepository;
import io.github.dinhductai.hookferry.management.endpoint.SourceType;
import io.github.dinhductai.hookferry.management.notification.ChangeOutbox;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionOperations;

/**
 * The admin API's endpoint operations (FR-6, FR-7). Every change checks the version the caller read, raises the
 * endpoint's config_version and records an {@code endpoint.changed} notification in the same transaction, so the
 * services' copies apply it within about a second, or at their next reconciliation (architecture: B3). A deleted
 * endpoint is a tombstone: the API no longer shows or changes it.
 *
 * <p>Creating and editing check the destination first, with a DNS lookup (M1-6), and only then open their transaction:
 * no transaction waits on the network.
 */
@Service
public class EndpointService {

    private final EndpointRepository endpoints;
    private final ProjectRepository projects;
    private final ChangeOutbox changes;
    private final Destinations destinations;
    private final TransactionOperations transactions;

    public EndpointService(
            EndpointRepository endpoints,
            ProjectRepository projects,
            ChangeOutbox changes,
            AdminProperties properties,
            TransactionOperations transactions) {
        this.endpoints = endpoints;
        this.projects = projects;
        this.changes = changes;
        this.destinations =
                new Destinations(properties.allowedDestinationHosts(), properties.allowPrivateDestinations());
        this.transactions = transactions;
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
    public EndpointView create(
            UUID projectId, @Nullable String name, @Nullable String destinationUrl, DeliveryChange delivery) {
        DeliverySettings settings = delivery.applyTo(DeliverySettings.DEFAULT);
        String validName = Names.require(name);
        String validDestination = destinations.require(destinationUrl);
        return inTransaction(() -> {
            requireProject(projectId);
            Endpoint created = endpoints.insert(new EndpointSettings(
                    UUID.randomUUID(),
                    projectId,
                    validName,
                    SourceType.GENERIC,
                    EndpointStatus.ACTIVE,
                    IngestTokens.next(),
                    validDestination,
                    settings));
            changes.record(created);
            return EndpointView.of(created);
        });
    }

    /** Changes the name, the destination or delivery settings; a value left out stays as it is. */
    public EndpointView edit(
            UUID id,
            long expectedVersion,
            @Nullable String name,
            @Nullable String destinationUrl,
            DeliveryChange delivery) {
        // Refuses a value out of range before the destination's DNS lookup.
        delivery.applyTo(DeliverySettings.DEFAULT);
        String validName = name == null ? null : Names.require(name);
        String validDestination = destinationUrl == null ? null : destinations.require(destinationUrl);
        return inTransaction(() -> change(
                id,
                expectedVersion,
                current -> new EndpointSettings(
                        current.id(),
                        current.projectId(),
                        validName == null ? current.name() : validName,
                        current.sourceType(),
                        current.status(),
                        current.ingestToken(),
                        validDestination == null ? current.destinationUrl() : validDestination,
                        delivery.applyTo(current.delivery()))));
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
                        current.destinationUrl(),
                        current.delivery()));
    }

    /** Turns the endpoint into a tombstone; its events are kept (M1-5 Q1). */
    @Transactional
    public void delete(UUID id, long expectedVersion) {
        change(id, expectedVersion, current -> withStatus(current, EndpointStatus.DELETED));
    }

    private EndpointView inTransaction(Supplier<EndpointView> work) {
        EndpointView view = transactions.execute(status -> work.get());
        if (view == null) {
            throw new IllegalStateException("The transaction returned no endpoint");
        }
        return view;
    }

    private EndpointView change(UUID id, long expectedVersion, UnaryOperator<EndpointSettings> changed) {
        Endpoint current = live(id);
        if (current.configVersion() != expectedVersion) {
            throw RequestRefusedException.versionMismatch();
        }
        EndpointSettings next = changed.apply(settingsOf(current));
        Endpoint stored = endpoints
                .update(next, expectedVersion)
                // Changed between the read and the conditional update.
                .orElseThrow(RequestRefusedException::versionMismatch);
        changes.record(stored);
        return EndpointView.of(stored);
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
                endpoint.destinationUrl(),
                endpoint.delivery());
    }

    private static EndpointSettings withStatus(EndpointSettings current, EndpointStatus status) {
        return new EndpointSettings(
                current.id(),
                current.projectId(),
                current.name(),
                current.sourceType(),
                status,
                current.ingestToken(),
                current.destinationUrl(),
                current.delivery());
    }
}
