package io.github.dinhductai.hookferry.delivery.inbox;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The Broker Message IDs Delivery has processed, each with the event it carried: the idempotent consumer's memory.
 * Rows written before Flyway V3 carry no event ID; they are never filled in.
 */
@Repository
public class ProcessedMessageRepository {

    // Atomic: two deliveries of one message cannot both insert, and a repeat is no error. A repeat never changes the
    // stored row, so a recorded event ID is never overwritten and a missing one is never filled in.
    private static final String INSERT_IF_ABSENT = """
            insert into processed_message (message_id, message_type, event_id, processed_at)
            values (:messageId, :messageType, :eventId, :processedAt)
            on conflict (message_id) do nothing
            """;

    private static final String FIND_EVENT_ID = """
            select event_id from processed_message where message_id = :messageId
            """;

    private final JdbcClient jdbc;

    public ProcessedMessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records the message as processed, with the event it carried. Call it inside the transaction that stores what the
     * message produced, so the record exists only if that commits.
     *
     * @return {@code true} if the ID is new, {@code false} if it was already recorded
     */
    public boolean insertIfAbsent(UUID messageId, String messageType, UUID eventId, OffsetDateTime processedAt) {
        return jdbc.sql(INSERT_IF_ABSENT)
                        .param("messageId", messageId)
                        .param("messageType", messageType)
                        .param("eventId", eventId)
                        .param("processedAt", processedAt)
                        .update()
                == 1;
    }

    /**
     * The event recorded with a message ID already processed.
     *
     * @return empty if the message ID was recorded before Flyway V3, without its event, or is not recorded at all
     */
    public Optional<UUID> findRecordedEventId(UUID messageId) {
        return jdbc.sql(FIND_EVENT_ID)
                .param("messageId", messageId)
                .query((row, rowNumber) -> Optional.ofNullable(row.getObject("event_id", UUID.class)))
                .optional()
                .flatMap(recorded -> recorded);
    }
}
