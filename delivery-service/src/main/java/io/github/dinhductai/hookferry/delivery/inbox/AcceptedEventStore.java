package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.CONFLICTING_EVENT;

import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.delivery.config.EndpointReplicaRepository;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import io.github.dinhductai.hookferry.delivery.event.EventIdentity;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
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
 * message ID is a redelivery, and must carry the event already stored; an event already stored under another message
 * ID, or with other data, is a conflict that no retry can resolve.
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
        boolean newMessage = processed.insertIfAbsent(message.messageId(), EventAcceptedV1.MESSAGE_TYPE, now);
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
            // The message ID was processed, but for another event.
            throw new InvalidMessageException(CONFLICTING_EVENT, "messageId");
        }
        events.insert(event, now);
        String destinationUrl = replica.findDestinationUrl(event.endpointId()).orElse(null);
        runs.insertInitial(UUID.randomUUID(), event.eventId(), destinationUrl, now);
        return Outcome.STORED;
    }
}
