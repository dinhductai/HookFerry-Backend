package io.github.dinhductai.hookferry.ingestion.outbox;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OutboxMessageRepository {

    /** The message an accepted event becomes. S6 moves the name into {@code contracts} with the message record. */
    static final String EVENT_ACCEPTED = "event.accepted";

    private static final String INSERT_PENDING = """
            insert into outbox_message (message_id, event_id, message_type, traceparent, status, next_attempt_at,
                                        created_at)
            values (:messageId, :eventId, :messageType, :traceparent, 'PENDING', :createdAt, :createdAt)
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
                .param("messageType", EVENT_ACCEPTED)
                .param("traceparent", traceparent)
                .param("createdAt", createdAt)
                .update();
    }
}
