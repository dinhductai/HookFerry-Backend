package io.github.dinhductai.hookferry.ingestion.intake;

import io.github.dinhductai.hookferry.ingestion.config.EndpointReplicaRepository;
import io.github.dinhductai.hookferry.ingestion.outbox.OutboxMessageRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Durable acceptance (FR-15): finds the endpoint in the local replica, never in Management, and stores an accepted
 * webhook together with its outbox record. It is its own bean, so the controller's call to {@link #accept} goes
 * through Spring's transactional proxy.
 */
@Service
public class WebhookIntake {

    private final EndpointReplicaRepository replica;
    private final IntakeEventRepository events;
    private final OutboxMessageRepository outbox;
    private final Clock clock;

    public WebhookIntake(
            EndpointReplicaRepository replica,
            IntakeEventRepository events,
            OutboxMessageRepository outbox,
            Clock clock) {
        this.replica = replica;
        this.events = events;
        this.outbox = outbox;
        this.clock = clock;
    }

    /**
     * @param token the ingest token from the request path, compared by its SHA-256 hash only
     * @return the ACTIVE endpoint that has this token
     * @throws UnknownEndpointException if no ACTIVE endpoint has it
     */
    public UUID activeEndpointFor(String token) {
        return replica.findActiveEndpointId(sha256(token.getBytes(StandardCharsets.UTF_8)))
                .orElseThrow(UnknownEndpointException::new);
    }

    /**
     * Stores the event and its PENDING {@code event.accepted} outbox record in one transaction. It returns only after
     * the commit succeeded, so the caller may answer 200. A failure before the commit, or a commit that PostgreSQL
     * refuses, rolls back both rows and is thrown. If the connection fails during the commit, the exception is thrown
     * too, but the outcome is unknown: the transaction may have committed. That is why a 503 never claims that
     * nothing was stored.
     *
     * @return the new event's HookFerry Event ID
     */
    @Transactional
    public UUID accept(ReceivedWebhook webhook) {
        UUID eventId = UUID.randomUUID();
        events.insert(eventId, webhook, sha256(webhook.body()));
        outbox.insertPendingEventAccepted(
                UUID.randomUUID(),
                eventId,
                webhook.traceparent(),
                OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        return eventId;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime provides SHA-256", e);
        }
    }
}
