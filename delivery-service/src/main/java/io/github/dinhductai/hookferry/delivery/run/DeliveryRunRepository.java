package io.github.dinhductai.hookferry.delivery.run;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Delivery runs. S7 only creates initial runs; the dispatcher (S8) claims and finishes them. */
@Repository
public class DeliveryRunRepository {

    // A second INITIAL run for one event violates one_initial_run_per_event.
    private static final String INSERT_INITIAL = """
            insert into delivery_run (run_id, event_id, kind, status, destination_url, next_attempt_at, created_at)
            values (:runId, :eventId, 'INITIAL', 'QUEUED', :destinationUrl, :createdAt, :createdAt)
            """;

    private final JdbcClient jdbc;

    public DeliveryRunRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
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
                .param("destinationUrl", destinationUrl)
                .param("createdAt", createdAt)
                .update();
    }
}
