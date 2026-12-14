package io.github.dinhductai.hookferry.management.notification;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.config.EndpointChangedV1;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the {@code endpoint.changed} v1 message for a notification. The same notification always gives the same
 * bytes, so every re-publish of a Broker Message ID carries the same content.
 */
final class EndpointChangedMessages {

    /** Its own mapper rather than Boot's, so that no {@code spring.jackson} setting can change the contract's JSON. */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private EndpointChangedMessages() {}

    /** A new persistent JSON message on every call, with {@code message_id}, {@code type} and the correlation ID. */
    static Message build(DueChange change) {
        EndpointChangedV1 envelope = new EndpointChangedV1(
                EndpointChangedV1.SCHEMA_VERSION,
                change.messageId(),
                EndpointChangedV1.MESSAGE_TYPE,
                change.occurredAt(),
                change.correlationId(),
                change.endpointId(),
                change.configVersion());

        MessageProperties properties = new MessageProperties();
        properties.setMessageId(change.messageId().toString());
        properties.setType(EndpointChangedV1.MESSAGE_TYPE);
        properties.setContentType(Messaging.CONTENT_TYPE);
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setHeader(Messaging.CORRELATION_ID_HEADER, change.correlationId());
        return new Message(JSON.writeValueAsBytes(envelope), properties);
    }
}
