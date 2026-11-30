package io.github.dinhductai.hookferry.delivery.inbox;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code event.accepted} messages as Ingestion builds them: the contract's record, written by a plain JsonMapper, with
 * Ingestion's AMQP properties. Tests change one thing at a time. Every value is synthetic.
 */
public final class TestMessages {

    public static final String CORRELATION_ID = "test-correlation_1";
    public static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private TestMessages() {}

    /** The envelope of a valid message, as a tree a test may change before it is sent. */
    public static ObjectNode envelope(UUID messageId, UUID eventId, byte[] body) {
        EventAcceptedV1 message = new EventAcceptedV1(
                EventAcceptedV1.SCHEMA_VERSION,
                messageId,
                EventAcceptedV1.MESSAGE_TYPE,
                Instant.parse("2026-11-30T09:00:00.200001Z"),
                CORRELATION_ID,
                new EventAcceptedV1.Event(
                        eventId,
                        TestEvents.ENDPOINT,
                        TestEvents.RECEIVED,
                        "2001:db8::7",
                        "POST",
                        "q=1&q=2",
                        List.of(
                                List.of("Content-Type", "application/octet-stream"),
                                List.of("X-Test-Only", "first"),
                                List.of("X-Test-Only", "second")),
                        "application/octet-stream",
                        Base64.getEncoder().encodeToString(body),
                        body.length,
                        HexFormat.of().formatHex(TestEvents.sha256(body))),
                null);
        return (ObjectNode) JSON.valueToTree(message);
    }

    public static ObjectNode envelope(UUID messageId, UUID eventId, byte[] body, Consumer<ObjectNode> change) {
        ObjectNode envelope = envelope(messageId, eventId, body);
        change.accept(envelope);
        return envelope;
    }

    public static Message message(UUID messageId, ObjectNode envelope) {
        return message(messageId, JSON.writeValueAsBytes(envelope));
    }

    /** A message whose x-correlation-id header and envelope carry {@code correlationId}. */
    public static Message message(UUID messageId, UUID eventId, byte[] body, String correlationId) {
        Message message =
                message(messageId, envelope(messageId, eventId, body, e -> e.put("correlationId", correlationId)));
        message.getMessageProperties().setHeader(Messaging.CORRELATION_ID_HEADER, correlationId);
        return message;
    }

    /** A message with Ingestion's properties and any body, valid JSON or not. */
    public static Message message(UUID messageId, byte[] body) {
        MessageProperties properties = new MessageProperties();
        properties.setMessageId(messageId.toString());
        properties.setType(EventAcceptedV1.MESSAGE_TYPE);
        properties.setContentType(Messaging.CONTENT_TYPE);
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setHeader(Messaging.CORRELATION_ID_HEADER, CORRELATION_ID);
        properties.setHeader(Messaging.TRACEPARENT_HEADER, TRACEPARENT);
        return new Message(body, properties);
    }

    public static Message valid(UUID messageId, UUID eventId, byte[] body) {
        return message(messageId, envelope(messageId, eventId, body));
    }

    public static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
