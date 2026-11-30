package io.github.dinhductai.hookferry.delivery.inbox;

import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import java.util.UUID;

/**
 * A checked {@code event.accepted} message.
 *
 * @param messageId the Broker Message ID, the same in the AMQP property and the envelope
 * @param event the webhook it carries; its correlation ID is also the message's
 */
public record AcceptedMessage(UUID messageId, AcceptedEvent event) {}
