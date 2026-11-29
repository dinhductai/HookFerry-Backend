package io.github.dinhductai.hookferry.ingestion.outbox;

import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * A PENDING outbox record whose next attempt is due, without the event's body.
 *
 * @param messageId the Broker Message ID, the same on every attempt
 * @param correlationId the correlation ID stored with the event at acceptance
 * @param traceparent the trace context captured at acceptance, or {@code null}
 * @param createdAt when the event was accepted; the message's {@code occurredAt}
 * @param publishAttempts the attempts made so far
 */
record DueOutboxRecord(
        UUID messageId,
        UUID eventId,
        String correlationId,
        @Nullable String traceparent,
        Instant createdAt,
        int publishAttempts) {}
