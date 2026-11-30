package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.ingestion.intake.ReceivedHeader;
import io.github.dinhductai.hookferry.ingestion.intake.ReceivedWebhook;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Accepted webhooks and outbox rows for the relay tests. Every value is synthetic. */
final class OutboxFixtures {

    static final UUID ENDPOINT = UUID.fromString("2a000000-0000-4000-8000-000000000001");
    static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    private OutboxFixtures() {}

    static ReceivedWebhook webhook(
            Instant receivedAt, String correlationId, byte[] body, @Nullable String traceparent) {
        return new ReceivedWebhook(
                ENDPOINT,
                receivedAt,
                correlationId,
                "203.0.113.7",
                "source=test-only&source=again",
                List.of(
                        new ReceivedHeader("Content-Type", "application/octet-stream"),
                        new ReceivedHeader("X-Test-Only", "first"),
                        new ReceivedHeader("X-Test-Only", "second")),
                "application/octet-stream",
                body,
                traceparent);
    }

    static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    /** The outbox row of a message, with the columns the relay changes. */
    static Map<String, Object> outboxRow(JdbcClient jdbc, UUID messageId) {
        return jdbc.sql("""
                        select status, publish_attempts, next_attempt_at, last_error, dispatched_at
                        from outbox_message where message_id = :messageId""").param("messageId", messageId).query().singleRow();
    }

    static UUID messageIdOf(JdbcClient jdbc, UUID eventId) {
        return jdbc.sql("select message_id from outbox_message where event_id = :eventId")
                .param("eventId", eventId)
                .query(UUID.class)
                .single();
    }

    static Instant nextAttemptAt(JdbcClient jdbc, UUID messageId) {
        return jdbc.sql("select next_attempt_at from outbox_message where message_id = :messageId")
                .param("messageId", messageId)
                .query(OffsetDateTime.class)
                .single()
                .toInstant();
    }

    static void setAttempts(JdbcClient jdbc, UUID messageId, int attempts) {
        jdbc.sql("update outbox_message set publish_attempts = :attempts where message_id = :messageId")
                .param("attempts", attempts)
                .param("messageId", messageId)
                .update();
    }
}
