package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.CONFLICTING_EVENT;

import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaRepository;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaRepository.Routing;
import io.github.dinhductai.hookferry.delivery.config.EndpointStatus;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import io.github.dinhductai.hookferry.delivery.event.EventIdentity;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.CancelReason;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stores an accepted event once (architecture A2): its Broker Message ID, the event and its initial QUEUED run, in one
 * transaction. It is its own bean, so the listener's call goes through Spring's transactional proxy, and the listener
 * acknowledges the message only after this method has returned, that is after the commit.
 *
 * <p>Each event has exactly one {@code event.accepted} message, from its one outbox record in Ingestion. So a known
 * message ID is a redelivery: it must carry the event recorded with it, with the same immutable data. A known message
 * ID recorded for another event, an event already stored under another message ID, or changed event data is a
 * conflict that no retry can resolve.
 *
 * <p>A message ID recorded before Flyway V3 has no event recorded with it. For those, only the event in the message is
 * checked against what is stored, as before V3: a redelivery carrying another event that is also stored, with that
 * event's exact data, is taken for a duplicate. The association is never filled in from a message.
 */
@Service
public class AcceptedEventStore {

    public enum Outcome {
        /** The message was new: its event and initial run are stored. */
        STORED,
        /** The message was processed before; nothing changed. */
        DUPLICATE
    }

    private final ProcessedMessageRepository processed;
    private final EventRepository events;
    private final DeliveryRunRepository runs;
    private final EndpointReplicaRepository replica;
    private final Clock clock;

    public AcceptedEventStore(
            ProcessedMessageRepository processed,
            EventRepository events,
            DeliveryRunRepository runs,
            EndpointReplicaRepository replica,
            Clock clock) {
        this.processed = processed;
        this.events = events;
        this.runs = runs;
        this.replica = replica;
        this.clock = clock;
    }

    /**
     * @throws InvalidMessageException with {@code CONFLICTING_EVENT} if the message disagrees with what is stored; the
     *     transaction rolls back
     * @throws org.springframework.dao.DataAccessException or {@link org.springframework.transaction.TransactionException}
     *     if storing or committing fails; the transaction rolls back, or its outcome is unknown if the connection broke
     *     during the commit
     */
    @Transactional
    public Outcome store(AcceptedMessage message) {
        OffsetDateTime now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        AcceptedEvent event = message.event();
        boolean newMessage =
                processed.insertIfAbsent(message.messageId(), EventAcceptedV1.MESSAGE_TYPE, event.eventId(), now);
        if (!newMessage) {
            Optional<UUID> recordedEvent = processed.findRecordedEventId(message.messageId());
            if (recordedEvent.isPresent() && !recordedEvent.get().equals(event.eventId())) {
                // The message ID was processed for another event.
                throw new InvalidMessageException(CONFLICTING_EVENT, "messageId");
            }
        }
        Optional<EventIdentity> stored = events.findIdentity(event.eventId());
        if (stored.isPresent()) {
            if (newMessage) {
                // The event arrived before under another message ID.
                throw new InvalidMessageException(CONFLICTING_EVENT, "messageId");
            }
            if (!stored.get().equals(event.identity())) {
                // A redelivery must carry the same event; this one changes its immutable data.
                throw new InvalidMessageException(CONFLICTING_EVENT, "event");
            }
            return Outcome.DUPLICATE;
        }
        if (!newMessage) {
            // The message ID was processed, but its event is not stored: it was for another event.
            throw new InvalidMessageException(CONFLICTING_EVENT, "messageId");
        }
        events.insert(event, now);
        Optional<Routing> routing = replica.findRouting(event.endpointId());
        if (routing.isPresent() && routing.get().status() != EndpointStatus.ACTIVE) {
            // M1-5: an event for a disabled or deleted endpoint is stored, but never delivered.
            runs.insertInitialCancelled(
                    UUID.randomUUID(),
                    event.eventId(),
                    CancelReason.forStatus(routing.get().status()),
                    now);
        } else {
            String destinationUrl = routing.map(Routing::destinationUrl).orElse(null);
            runs.insertInitial(UUID.randomUUID(), event.eventId(), destinationUrl, now);
        }
        return Outcome.STORED;
    }
}
