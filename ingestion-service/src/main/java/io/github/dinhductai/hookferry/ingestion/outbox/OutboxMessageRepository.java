package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The outbox table. Every state change is a conditional update on the attempt number the relay saw, and runs as its
 * own short statement: the relay holds no transaction, connection or row lock while it waits for RabbitMQ.
 */
@Repository
public class OutboxMessageRepository {

    private static final String INSERT_PENDING = """
            insert into outbox_message (message_id, event_id, message_type, traceparent, status, next_attempt_at,
                                        created_at)
            values (:messageId, :eventId, :messageType, :traceparent, 'PENDING', :createdAt, :createdAt)
            """;

    // Uses the partial index outbox_pending. The body is not read here: the relay loads one event at a time.
    private static final String FIND_DUE = """
            select o.message_id, o.event_id, e.correlation_id, o.traceparent, o.created_at, o.publish_attempts
            from outbox_message o
            join intake_event e on e.event_id = o.event_id
            where o.status = 'PENDING' and o.next_attempt_at <= :now and o.message_type = :messageType
            order by o.next_attempt_at, o.created_at
            limit :limit
            """;

    private static final String START_ATTEMPT = """
            update outbox_message
            set publish_attempts = :attempt, next_attempt_at = :nextAttemptAt
            where message_id = :messageId and status = 'PENDING' and publish_attempts = :seenAttempts
            """;

    private static final String MARK_DISPATCHED = """
            update outbox_message
            set status = 'DISPATCHED', dispatched_at = :dispatchedAt, last_error = null
            where message_id = :messageId and status = 'PENDING' and publish_attempts = :attempt
            """;

    private static final String RECORD_FAILURE = """
            update outbox_message
            set last_error = :reason, next_attempt_at = :nextAttemptAt
            where message_id = :messageId and status = 'PENDING' and publish_attempts = :attempt
            """;

    private final JdbcClient jdbc;

    public OutboxMessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Stores a PENDING {@code event.accepted} record, due at once. Call it inside the transaction that stores the
     * event.
     *
     * @param messageId the Broker Message ID, reused on every re-publish
     * @param traceparent the trace context captured at acceptance, or {@code null}
     */
    public void insertPendingEventAccepted(
            UUID messageId, UUID eventId, @Nullable String traceparent, OffsetDateTime createdAt) {
        jdbc.sql(INSERT_PENDING)
                .param("messageId", messageId)
                .param("eventId", eventId)
                .param("messageType", EventAcceptedV1.MESSAGE_TYPE)
                .param("traceparent", traceparent)
                .param("createdAt", createdAt)
                .update();
    }

    /** At most {@code limit} PENDING {@code event.accepted} records due at {@code now}, the earliest due first. */
    List<DueOutboxRecord> findDue(OffsetDateTime now, int limit) {
        return jdbc.sql(FIND_DUE)
                .param("now", now)
                .param("messageType", EventAcceptedV1.MESSAGE_TYPE)
                .param("limit", limit)
                .query((row, rowNumber) -> new DueOutboxRecord(
                        row.getObject("message_id", UUID.class),
                        row.getObject("event_id", UUID.class),
                        row.getString("correlation_id"),
                        row.getString("traceparent"),
                        row.getObject("created_at", OffsetDateTime.class).toInstant(),
                        row.getInt("publish_attempts")))
                .list();
    }

    /**
     * Counts an attempt and moves the record's next attempt out by its backoff, before anything is published. A crash,
     * a lost connection or a failed update after the publish therefore leaves the record due only after the backoff,
     * never at once.
     *
     * @param seenAttempts the attempt count the relay read
     * @param attempt the number of the attempt being started
     * @return {@code false} if the record is no longer PENDING with {@code seenAttempts} attempts; publish nothing then
     */
    boolean startAttempt(UUID messageId, int seenAttempts, int attempt, OffsetDateTime nextAttemptAt) {
        return jdbc.sql(START_ATTEMPT)
                        .param("messageId", messageId)
                        .param("seenAttempts", seenAttempts)
                        .param("attempt", attempt)
                        .param("nextAttemptAt", nextAttemptAt)
                        .update()
                == 1;
    }

    /**
     * Marks the record dispatched and clears its last error. Call only after a positive publisher confirm for a
     * message that was not returned.
     *
     * @return {@code false} if the record is no longer PENDING at this attempt
     */
    boolean markDispatched(UUID messageId, int attempt, OffsetDateTime dispatchedAt) {
        return jdbc.sql(MARK_DISPATCHED)
                        .param("messageId", messageId)
                        .param("attempt", attempt)
                        .param("dispatchedAt", dispatchedAt)
                        .update()
                == 1;
    }

    /**
     * Records why this attempt failed and when the next one is due, measured from the failure: a publish that waited
     * for its confirm must not use up its own backoff. The record stays PENDING. When the outcome is not known, for
     * example after a crash, nothing calls this, and the time {@link #startAttempt} set stays.
     *
     * @return {@code false} if the record is no longer PENDING at this attempt
     */
    boolean recordFailure(UUID messageId, int attempt, PublishFailure reason, OffsetDateTime nextAttemptAt) {
        return jdbc.sql(RECORD_FAILURE)
                        .param("messageId", messageId)
                        .param("attempt", attempt)
                        .param("reason", reason.name())
                        .param("nextAttemptAt", nextAttemptAt)
                        .update()
                == 1;
    }
}
