package io.github.dinhductai.hookferry.ingestion.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.ingestion.intake.StoredEvent;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.JsonNode;

/** The producer's side of the {@code event.accepted} v1 contract in {@code contracts}. */
class EventAcceptedMessagesTest {

    private static final UUID MESSAGE_ID = UUID.fromString("0b6f2c1e-0000-4000-8000-000000000001");
    private static final UUID EVENT_ID = UUID.fromString("9c1d7a52-0000-4000-8000-000000000002");
    private static final Instant ACCEPTED = Instant.parse("2026-11-29T10:00:00.123456Z");
    private static final Instant RECEIVED = Instant.parse("2026-11-29T10:00:00.100001Z");
    private static final JsonNode SCHEMA = ContractSchema.eventAcceptedResource(EventAcceptedV1.SCHEMA_RESOURCE);

    @Test
    void theContractExampleMatchesItsSchema() {
        JsonNode example = ContractSchema.eventAcceptedResource(EventAcceptedV1.EXAMPLE_RESOURCE);

        assertThat(ContractSchema.violations(SCHEMA, example)).isEmpty();
    }

    @Test
    void theSchemaCheckFindsAMissingAWrongAndAnUndeclaredField() {
        JsonNode broken = ContractSchema.parse(("{\"schemaVersion\": 2, \"messageId\": \"not-a-uuid\","
                        + " \"messageType\": \"event.accepted\", \"occurredAt\": \"2026-11-29T10:00:00Z\","
                        + " \"correlationId\": \"c\", \"provider\": null, \"extra\": 1}")
                .getBytes(StandardCharsets.UTF_8));

        assertThat(ContractSchema.violations(SCHEMA, broken))
                .containsExactlyInAnyOrder(
                        "$: misses event",
                        "$.schemaVersion: is not 1",
                        "$.messageId: is not a uuid",
                        "$: has the undeclared property extra");
    }

    @Test
    void buildsTheEnvelopeTheSchemaDescribesWithTheExactBody() throws Exception {
        byte[] body = everyByteValue();
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(body);

        Message message = EventAcceptedMessages.build(record(OutboxFixtures.TRACEPARENT), stored(body, sha256));

        JsonNode json = ContractSchema.parse(message.getBody());
        assertThat(ContractSchema.violations(SCHEMA, json)).isEmpty();
        assertThat(json.propertyNames())
                .containsExactlyElementsOf(ContractSchema.eventAcceptedResource(EventAcceptedV1.EXAMPLE_RESOURCE)
                        .propertyNames());
        assertThat(json.get("schemaVersion").intValue()).isEqualTo(1);
        assertThat(json.get("messageId").stringValue()).isEqualTo(MESSAGE_ID.toString());
        assertThat(json.get("messageType").stringValue()).isEqualTo("event.accepted");
        assertThat(json.get("occurredAt").stringValue()).isEqualTo("2026-11-29T10:00:00.123456Z");
        assertThat(json.get("correlationId").stringValue()).isEqualTo("test-correlation_1");
        assertThat(json.get("provider").isNull()).isTrue();
        JsonNode event = json.get("event");
        assertThat(event.get("eventId").stringValue()).isEqualTo(EVENT_ID.toString());
        assertThat(event.get("endpointId").stringValue()).isEqualTo(OutboxFixtures.ENDPOINT.toString());
        assertThat(event.get("receivedAt").stringValue()).isEqualTo("2026-11-29T10:00:00.100001Z");
        assertThat(event.get("sourceIp").stringValue()).isEqualTo("203.0.113.7");
        assertThat(event.get("method").stringValue()).isEqualTo("POST");
        assertThat(event.get("queryString").stringValue()).isEqualTo("a=1&a=2");
        assertThat(event.get("headers").toString())
                .isEqualTo("[[\"X-Test\",\"first\"],[\"X-Test\",\"second\"],[\"Content-Type\",\"application/x\"]]");
        assertThat(event.get("contentType").stringValue()).isEqualTo("application/x");
        assertThat(Base64.getDecoder().decode(event.get("bodyBase64").stringValue()))
                .isEqualTo(body);
        assertThat(event.get("bodySize").intValue()).isEqualTo(256);
        assertThat(event.get("bodySha256").stringValue())
                .isEqualTo(HexFormat.of().formatHex(sha256));
    }

    @Test
    void setsTheAmqpPropertiesOfTheContract() {
        MessageProperties properties = EventAcceptedMessages.build(
                        record(OutboxFixtures.TRACEPARENT), stored(new byte[] {1}, new byte[32]))
                .getMessageProperties();

        assertThat(properties.getMessageId()).isEqualTo(MESSAGE_ID.toString());
        assertThat(properties.getType()).isEqualTo("event.accepted");
        assertThat(properties.getContentType()).isEqualTo("application/json");
        assertThat(properties.getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
        assertThat(properties.getHeaders())
                .isEqualTo(Map.of("x-correlation-id", "test-correlation_1", "traceparent", OutboxFixtures.TRACEPARENT));
    }

    @Test
    void sendsNoTraceparentHeaderWithoutOne() {
        MessageProperties properties = EventAcceptedMessages.build(record(null), stored(new byte[] {1}, new byte[32]))
                .getMessageProperties();

        assertThat(properties.getHeaders()).isEqualTo(Map.of("x-correlation-id", "test-correlation_1"));
    }

    @Test
    void keepsAbsentValuesAsNullAndAnEmptyBodyAsAnEmptyString() {
        StoredEvent empty = new StoredEvent(
                EVENT_ID, OutboxFixtures.ENDPOINT, RECEIVED, null, null, List.of(), null, new byte[0], new byte[32]);

        JsonNode json = ContractSchema.parse(
                EventAcceptedMessages.build(record(null), empty).getBody());

        assertThat(ContractSchema.violations(SCHEMA, json)).isEmpty();
        JsonNode event = json.get("event");
        assertThat(event.get("sourceIp").isNull()).isTrue();
        assertThat(event.get("queryString").isNull()).isTrue();
        assertThat(event.get("contentType").isNull()).isTrue();
        assertThat(event.get("headers").size()).isZero();
        assertThat(event.get("bodyBase64").stringValue()).isEmpty();
        assertThat(event.get("bodySize").intValue()).isZero();
    }

    @Test
    void givesTheSameBytesOnEveryAttempt() {
        StoredEvent event = stored(everyByteValue(), new byte[32]);

        assertThat(EventAcceptedMessages.build(record(null), event).getBody())
                .isEqualTo(EventAcceptedMessages.build(record(null), event).getBody());
    }

    private static DueOutboxRecord record(String traceparent) {
        return new DueOutboxRecord(MESSAGE_ID, EVENT_ID, "test-correlation_1", traceparent, ACCEPTED, 0);
    }

    private static StoredEvent stored(byte[] body, byte[] sha256) {
        return new StoredEvent(
                EVENT_ID,
                OutboxFixtures.ENDPOINT,
                RECEIVED,
                "203.0.113.7",
                "a=1&a=2",
                List.of(
                        List.of("X-Test", "first"),
                        List.of("X-Test", "second"),
                        List.of("Content-Type", "application/x")),
                "application/x",
                body,
                sha256);
    }

    private static byte[] everyByteValue() {
        byte[] bytes = new byte[256];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        return bytes;
    }
}
