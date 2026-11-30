package io.github.dinhductai.hookferry.delivery.inbox;

import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** The Broker Message IDs Delivery has processed: the idempotent consumer's memory. */
@Repository
public class ProcessedMessageRepository {

    // Atomic: two deliveries of one message cannot both insert, and a repeat is no error.
    private static final String INSERT_IF_ABSENT = """
            insert into processed_message (message_id, message_type, processed_at)
            values (:messageId, :messageType, :processedAt)
            on conflict (message_id) do nothing
            """;

    private final JdbcClient jdbc;

    public ProcessedMessageRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Records the message as processed. Call it inside the transaction that stores what the message produced, so the
     * record exists only if that commits.
     *
     * @return {@code true} if the ID is new, {@code false} if it was already recorded
     */
    public boolean insertIfAbsent(UUID messageId, String messageType, OffsetDateTime processedAt) {
        return jdbc.sql(INSERT_IF_ABSENT)
                        .param("messageId", messageId)
                        .param("messageType", messageType)
                        .param("processedAt", processedAt)
                        .update()
                == 1;
    }
}
