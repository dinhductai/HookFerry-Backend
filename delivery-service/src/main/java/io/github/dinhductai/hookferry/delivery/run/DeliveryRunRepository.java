package io.github.dinhductai.hookferry.delivery.run;

import io.github.dinhductai.hookferry.delivery.secrets.DestinationContexts;
import io.github.dinhductai.hookferry.delivery.secrets.SecretBox;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Delivery runs. S7 creates initial runs; the dispatcher (S8) claims and finishes them; a change to an endpoint
 * cancels its QUEUED runs (M1-5). A run's snapshot of its destination is stored encrypted, bound to the run, beside its
 * keyed digest, which is what SQL compares (M1-8, ADR 0014).
 */
@Repository
public class DeliveryRunRepository {

    // A second INITIAL run for one event violates one_initial_run_per_event.
    private static final String INSERT_INITIAL = """
            insert into delivery_run (run_id, event_id, endpoint_id, kind, status, destination_url, destination_digest,
                                      next_attempt_at, created_at)
            values (:runId, :eventId, (select endpoint_id from event where event_id = :eventId), 'INITIAL', 'QUEUED',
                    :destinationUrl, :destinationDigest, :createdAt, :createdAt)
            """;

    private static final String INSERT_INITIAL_CANCELLED = """
            insert into delivery_run (run_id, event_id, endpoint_id, kind, status, cancel_reason, next_attempt_at,
                                      created_at, finished_at)
            values (:runId, :eventId, (select endpoint_id from event where event_id = :eventId), 'INITIAL',
                    'CANCELLED', :reason, :createdAt, :createdAt, :createdAt)
            """;

    // Only QUEUED runs: one IN_PROGRESS keeps its lease and finishes against its own destination.
    private static final String CANCEL_QUEUED = """
            update delivery_run r
            set status = 'CANCELLED', cancel_reason = :reason, finished_at = :finishedAt
            where r.endpoint_id = :endpointId and r.status = 'QUEUED'
            """;

    // A run without a snapshot yet takes the new destination when it is claimed, so it is not cancelled.
    private static final String CANCEL_QUEUED_TO_OTHER_DESTINATION =
            CANCEL_QUEUED + " and r.destination_digest is not null and r.destination_digest <> :destinationDigest";

    private final JdbcClient jdbc;
    private final SecretBox secretBox;

    public DeliveryRunRepository(JdbcClient jdbc, SecretBox secretBox) {
        this.jdbc = jdbc;
        this.secretBox = secretBox;
    }

    /**
     * Creates the event's initial run, QUEUED and due at once, with no attempt yet. Call it inside the transaction
     * that stores the event.
     *
     * @param destinationUrl the endpoint's destination when the run is created, or {@code null} if the replica does
     *     not hold the endpoint yet; never logged, because it may hold credentials
     */
    public void insertInitial(UUID runId, UUID eventId, @Nullable String destinationUrl, OffsetDateTime createdAt) {
        jdbc.sql(INSERT_INITIAL)
                .param("runId", runId)
                .param("eventId", eventId)
                .param(
                        "destinationUrl",
                        destinationUrl == null
                                ? null
                                : secretBox.encrypt(destinationUrl, DestinationContexts.run(runId)))
                .param("destinationDigest", destinationUrl == null ? null : secretBox.digest(destinationUrl))
                .param("createdAt", createdAt)
                .update();
    }

    /**
     * Creates the event's initial run already CANCELLED, finished at once with no attempt: its endpoint is disabled
     * or deleted. Call it inside the transaction that stores the event.
     */
    public void insertInitialCancelled(UUID runId, UUID eventId, CancelReason reason, OffsetDateTime createdAt) {
        jdbc.sql(INSERT_INITIAL_CANCELLED)
                .param("runId", runId)
                .param("eventId", eventId)
                .param("reason", reason.name())
                .param("createdAt", createdAt)
                .update();
    }

    /**
     * Cancels every QUEUED run of the endpoint.
     *
     * @return how many runs were cancelled
     */
    public int cancelQueuedRuns(UUID endpointId, CancelReason reason, OffsetDateTime finishedAt) {
        return jdbc.sql(CANCEL_QUEUED)
                .param("reason", reason.name())
                .param("finishedAt", finishedAt)
                .param("endpointId", endpointId)
                .update();
    }

    /**
     * Cancels every QUEUED run of the endpoint whose destination is not this one, as DESTINATION_CHANGED.
     *
     * @param destinationUrl the endpoint's destination now; never logged
     * @return how many runs were cancelled
     */
    public int cancelQueuedRunsToOtherDestination(UUID endpointId, String destinationUrl, OffsetDateTime finishedAt) {
        return jdbc.sql(CANCEL_QUEUED_TO_OTHER_DESTINATION)
                .param("reason", CancelReason.DESTINATION_CHANGED.name())
                .param("finishedAt", finishedAt)
                .param("endpointId", endpointId)
                .param("destinationDigest", secretBox.digest(destinationUrl))
                .update();
    }
}
