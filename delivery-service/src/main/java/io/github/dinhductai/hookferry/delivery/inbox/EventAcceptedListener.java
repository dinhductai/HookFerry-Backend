package io.github.dinhductai.hookferry.delivery.inbox;

import com.rabbitmq.client.Channel;
import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.delivery.inbox.AcceptedEventStore.Outcome;
import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ChannelProxy;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * Consumes {@code event.accepted} messages from {@code delivery.events} with manual acknowledgement, one message at a
 * time, each acknowledged or refused on its own ({@code multiple=false}):
 *
 * <ul>
 *   <li><b>Stored, or a duplicate:</b> acknowledged, only after the transaction has committed.
 *   <li><b>Invalid or conflicting:</b> the reader or the store found the message itself wrong, so it can never be
 *       processed. Refused without requeue ({@code basic.nack}, {@code requeue=false}); RabbitMQ dead-letters it to
 *       {@code delivery.events.dlq}.
 *   <li><b>Storage failed:</b> PostgreSQL unavailable, or a statement or the commit failed, whatever the SQL state:
 *       a constraint or type error after the reader's checks points at the database, not the message. After a pause
 *       of 1 s, doubling up to 30 s, the message goes back to the queue ({@code requeue=true}), for as long as it
 *       takes. The pause runs after the transaction has ended, with no database connection held.
 * </ul>
 *
 * <p>If an acknowledgement or refusal fails, the outcome is ambiguous, and the channel may still be open: the listener
 * closes it, so that RabbitMQ returns the message to the queue and the container starts a new consumer. The message
 * is processed again, a stored one as a duplicate; nothing is dead-lettered for that, and nothing is settled twice.
 *
 * <p>The failure count behind the pause belongs to the consumer, not to a message, so no map of message IDs grows: it
 * counts failures in a row across messages, and any message that is stored or recognised as a duplicate resets it. A
 * service restart resets it too. The container runs one consumer, so one thread uses it.
 */
@Component
public class EventAcceptedListener implements ChannelAwareMessageListener {

    private static final Logger log = LoggerFactory.getLogger(EventAcceptedListener.class);
    private static final Pattern CORRELATION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern UUID_TEXT =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final EventAcceptedReader reader;
    private final AcceptedEventStore store;
    private final RetryPause pause;
    private final CachingConnectionFactory connections;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();

    public EventAcceptedListener(
            EventAcceptedReader reader,
            AcceptedEventStore store,
            RetryPause pause,
            CachingConnectionFactory connections) {
        this.reader = reader;
        this.store = store;
        this.pause = pause;
        this.connections = connections;
    }

    @Override
    public void onMessage(Message message, @Nullable Channel channel) {
        if (channel == null) {
            throw new IllegalStateException("Manual acknowledgement needs the channel");
        }
        long deliveryTag = message.getMessageProperties().getDeliveryTag();
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        String correlationId = validCorrelationId(message);
        if (correlationId == null) {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
        } else {
            MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
        }
        try {
            handle(message, channel, deliveryTag, loggableMessageId(message));
        } finally {
            if (previous == null) {
                MDC.remove(CorrelationIdFilter.MDC_KEY);
            } else {
                MDC.put(CorrelationIdFilter.MDC_KEY, previous);
            }
        }
    }

    private void handle(Message message, Channel channel, long deliveryTag, @Nullable String messageId) {
        try {
            AcceptedMessage accepted = reader.read(message);
            Outcome outcome = store.store(accepted);
            consecutiveFailures.set(0);
            log.atInfo()
                    .addKeyValue("messageId", messageId)
                    .addKeyValue("eventId", accepted.event().eventId())
                    .log(outcome == Outcome.STORED ? "Event stored" : "Message already processed; nothing changed");
            settle(channel, deliveryTag, messageId, Settlement.ACKNOWLEDGE);
        } catch (InvalidMessageException e) {
            log.atWarn()
                    .addKeyValue("messageId", messageId)
                    .addKeyValue("problem", e.problem().name())
                    .addKeyValue("field", e.field())
                    .log("Message refused; it goes to the dead-letter queue");
            settle(channel, deliveryTag, messageId, Settlement.DEAD_LETTER);
        } catch (DataAccessException | TransactionException e) {
            // Never a reason to dead-letter: the reader has already refused every message whose data cannot be
            // stored, so a database error, even a constraint violation, points at the database, which can be fixed.
            requeueAfterPause(channel, deliveryTag, messageId, "STORAGE_FAILED", e);
        } catch (RuntimeException e) {
            requeueAfterPause(channel, deliveryTag, messageId, "UNEXPECTED", e);
        }
    }

    /** Waits with no transaction or connection held, then returns the message to the queue. */
    private void requeueAfterPause(
            Channel channel, long deliveryTag, @Nullable String messageId, String reason, RuntimeException e) {
        int failures = consecutiveFailures.updateAndGet(n -> n == Integer.MAX_VALUE ? n : n + 1);
        Duration delay = ConsumerBackoff.delayAfter(failures);
        log.atWarn()
                .addKeyValue("messageId", messageId)
                .addKeyValue("reason", reason)
                .addKeyValue("errorType", e.getClass().getName())
                .addKeyValue("consecutiveFailures", failures)
                .addKeyValue("retryInMillis", delay.toMillis())
                .log("Message not stored; it goes back to the queue after a pause");
        try {
            pause.pause(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        settle(channel, deliveryTag, messageId, Settlement.REQUEUE);
    }

    private enum Settlement {
        ACKNOWLEDGE,
        DEAD_LETTER,
        REQUEUE
    }

    /**
     * Acknowledges or refuses this one message. If that fails, whether RabbitMQ received it is unknown, and the channel
     * may still be open, holding the message unacknowledged for as long as it lives. So the channel is closed: RabbitMQ
     * then returns every unacknowledged message on it to the queue, and the container starts a new consumer. The
     * message is processed again, a stored one as a duplicate. A second settlement is never sent: its outcome would be
     * as unknown as the first's.
     */
    private void settle(Channel channel, long deliveryTag, @Nullable String messageId, Settlement settlement) {
        try {
            switch (settlement) {
                case ACKNOWLEDGE -> channel.basicAck(deliveryTag, false);
                case DEAD_LETTER -> channel.basicNack(deliveryTag, false, false);
                case REQUEUE -> channel.basicNack(deliveryTag, false, true);
            }
        } catch (IOException | RuntimeException e) {
            log.atWarn()
                    .addKeyValue("messageId", messageId)
                    .addKeyValue("settlement", settlement.name())
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("Settling the message failed; the channel is closed, so RabbitMQ delivers the message again");
            closePhysically(channel);
        }
    }

    /**
     * Closes the channel for good. Spring's cached channel would only return to its cache on {@code close()}, so the
     * underlying channel is aborted; Spring notices it is closed and replaces it. The RabbitMQ client marks a channel
     * closed before it sends anything and ignores every error of the close, so the channel cannot stay open; if it
     * ever did, the shared connection is reset, which closes every channel on it.
     */
    private void closePhysically(Channel channel) {
        Channel target = channel instanceof ChannelProxy proxy ? proxy.getTargetChannel() : channel;
        if (target == null) {
            return;
        }
        try {
            target.abort();
        } catch (IOException | RuntimeException e) {
            // Checked below.
        }
        if (target.isOpen()) {
            log.atError().log("A channel stayed open after its abort; resetting the connection to RabbitMQ");
            connections.resetConnection();
        }
    }

    private static @Nullable String validCorrelationId(Message message) {
        Object header = message.getMessageProperties().getHeader(Messaging.CORRELATION_ID_HEADER);
        return header instanceof String value && CORRELATION_ID.matcher(value).matches() ? value : null;
    }

    /** The message ID for logs, only if it is a UUID: a property of an invalid message may hold anything. */
    private static @Nullable String loggableMessageId(Message message) {
        String id = message.getMessageProperties().getMessageId();
        return id != null && UUID_TEXT.matcher(id).matches() ? id : null;
    }
}
