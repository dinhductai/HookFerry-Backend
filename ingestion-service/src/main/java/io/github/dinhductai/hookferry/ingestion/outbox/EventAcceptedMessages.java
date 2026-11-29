package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.ingestion.intake.StoredEvent;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;

/**
 * Builds the {@code event.accepted} v1 message for an outbox record from its stored event. The same record and event
 * always give the same bytes, so every re-publish of a Broker Message ID carries the same content.
 */
final class EventAcceptedMessages {

    /** Its own mapper rather than Boot's, so that no {@code spring.jackson} setting can change the contract's JSON. */
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String METHOD = "POST";

    private EventAcceptedMessages() {}

    /**
     * A new message on every call: publishing adds Spring's correlation headers to its properties.
     *
     * @return a persistent JSON message with {@code message_id}, {@code type}, {@code x-correlation-id} and, when one
     *     was captured, {@code traceparent}
     */
    static Message build(DueOutboxRecord record, StoredEvent event) {
        EventAcceptedV1 envelope = new EventAcceptedV1(
                EventAcceptedV1.SCHEMA_VERSION,
                record.messageId(),
                EventAcceptedV1.MESSAGE_TYPE,
                record.createdAt(),
                record.correlationId(),
                new EventAcceptedV1.Event(
                        event.eventId(),
                        event.endpointId(),
                        event.receivedAt(),
                        event.sourceAddress(),
                        METHOD,
                        event.queryString(),
                        event.headers(),
                        event.contentType(),
                        Base64.getEncoder().encodeToString(event.body()),
                        event.body().length,
                        HexFormat.of().formatHex(event.bodySha256())),
                null);

        MessageProperties properties = new MessageProperties();
        properties.setMessageId(record.messageId().toString());
        properties.setType(EventAcceptedV1.MESSAGE_TYPE);
        properties.setContentType(Messaging.CONTENT_TYPE);
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setHeader(Messaging.CORRELATION_ID_HEADER, record.correlationId());
        if (record.traceparent() != null) {
            properties.setHeader(Messaging.TRACEPARENT_HEADER, record.traceparent());
        }
        return new Message(JSON.writeValueAsBytes(envelope), properties);
    }
}
