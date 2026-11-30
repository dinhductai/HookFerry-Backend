package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.envelope;
import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.message;
import static io.github.dinhductai.hookferry.delivery.inbox.TestMessages.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** The consumer's side of the event.accepted v1 contract: what it accepts, and every reason it refuses a message. */
class EventAcceptedReaderTest {

    private static final UUID MESSAGE_ID = UUID.fromString("6a000000-0000-4000-8000-000000000001");
    private static final UUID EVENT_ID = UUID.fromString("6b000000-0000-4000-8000-000000000002");
    private static final byte[] BODY = utf8("{\"order\":42}");

    private final EventAcceptedReader reader = new EventAcceptedReader();

    @Test
    void readsTheContractsExample() throws IOException {
        byte[] example;
        try (InputStream in = EventAcceptedV1.class.getResourceAsStream(EventAcceptedV1.EXAMPLE_RESOURCE)) {
            example = in.readAllBytes();
        }
        Message message = message(UUID.fromString("980ed8e7-598d-4322-9256-ccf42e150fb3"), example);
        message.getMessageProperties().setHeader("x-correlation-id", "ab0001f8-a03e-4b14-aeb9-fee6a80bed79");

        AcceptedEvent event = reader.read(message).event();

        assertThat(event.eventId()).isEqualTo(UUID.fromString("59fb2b9a-3050-4382-a310-79aa3181d24e"));
        assertThat(event.receivedAt()).isEqualTo(Instant.parse("2026-11-28T14:03:12.402Z"));
        assertThat(event.body()).isEqualTo(utf8("{\"order\":42}"));
        assertThat(event.headers()).hasSize(4);
    }

    @Test
    void readsAMessageExactlyAsIngestionBuiltIt() {
        byte[] body = new byte[256];
        for (int i = 0; i < body.length; i++) {
            body[i] = (byte) i;
        }

        AcceptedMessage read = reader.read(TestMessages.valid(MESSAGE_ID, EVENT_ID, body));

        assertThat(read.messageId()).isEqualTo(MESSAGE_ID);
        AcceptedEvent event = read.event();
        assertThat(event.eventId()).isEqualTo(EVENT_ID);
        assertThat(event.endpointId()).isEqualTo(TestEvents.ENDPOINT);
        assertThat(event.receivedAt()).isEqualTo(TestEvents.RECEIVED);
        assertThat(event.correlationId()).isEqualTo(TestMessages.CORRELATION_ID);
        assertThat(event.sourceAddress()).isEqualTo(TestEvents.address("2001:db8::7"));
        assertThat(event.queryString()).isEqualTo("q=1&q=2");
        assertThat(event.headers())
                .containsExactly(
                        List.of("Content-Type", "application/octet-stream"),
                        List.of("X-Test-Only", "first"),
                        List.of("X-Test-Only", "second"));
        assertThat(event.contentType()).isEqualTo("application/octet-stream");
        assertThat(event.body()).isEqualTo(body);
        assertThat(event.bodySha256()).isEqualTo(TestEvents.sha256(body));
    }

    @Test
    void readsAnEmptyBodyAndAbsentValues() {
        ObjectNode envelope = envelope(MESSAGE_ID, EVENT_ID, new byte[0], e -> {
            ObjectNode event = (ObjectNode) e.get("event");
            event.putNull("sourceIp");
            event.putNull("queryString");
            event.putNull("contentType");
            event.set("headers", JsonNodeFactory.instance.arrayNode());
        });

        AcceptedEvent event = reader.read(message(MESSAGE_ID, envelope)).event();

        assertThat(event.body()).isEmpty();
        assertThat(event.sourceAddress()).isNull();
        assertThat(event.queryString()).isNull();
        assertThat(event.contentType()).isNull();
        assertThat(event.headers()).isEmpty();
    }

    @Test
    void readsTheLargestBodyIngestionAccepts() {
        byte[] body = new byte[8 * 1024 * 1024];
        new Random(8).nextBytes(body);

        assertThat(reader.read(TestMessages.valid(MESSAGE_ID, EVENT_ID, body))
                        .event()
                        .body())
                .isEqualTo(body);
    }

    @Test
    void ignoresFieldsItDoesNotKnowAndAcceptsAProvider() {
        ObjectNode envelope = envelope(MESSAGE_ID, EVENT_ID, BODY, e -> {
            e.put("addedLater", "test-only");
            ((ObjectNode) e.get("event")).putObject("addedLaterToo").put("x", 1);
            ObjectNode provider = e.putObject("provider");
            provider.put("type", "GITHUB");
            provider.put("deliveryId", "test-only-delivery");
            provider.put("eventType", "push");
        });

        assertThat(reader.read(message(MESSAGE_ID, envelope)).event().eventId()).isEqualTo(EVENT_ID);
    }

    @Test
    void acceptsAContentTypeWithParametersAndAnUppercaseUuid() {
        ObjectNode envelope = envelope(
                MESSAGE_ID,
                EVENT_ID,
                BODY,
                e -> ((ObjectNode) e.get("event"))
                        .put("eventId", EVENT_ID.toString().toUpperCase()));
        Message message = message(MESSAGE_ID, envelope);
        message.getMessageProperties().setContentType("application/json; charset=utf-8");

        assertThat(reader.read(message).event().eventId()).isEqualTo(EVENT_ID);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidProperties")
    void refusesInvalidProperties(String name, Consumer<MessageProperties> change, String field) {
        Message message = TestMessages.valid(MESSAGE_ID, EVENT_ID, BODY);
        change.accept(message.getMessageProperties());

        assertRefused(message, Problem.INVALID_PROPERTIES, field);
    }

    static Stream<Arguments> invalidProperties() {
        return Stream.of(
                arguments("no message_id", p -> p.setMessageId(null), "message_id"),
                arguments("message_id not a UUID", p -> p.setMessageId("1-1-1-1-1"), "message_id"),
                arguments("another type", p -> p.setType("event.redelivered"), "type"),
                arguments("no type", p -> p.setType(null), "type"),
                arguments("not JSON", p -> p.setContentType("text/plain"), "content_type"),
                arguments("no content type", p -> p.setContentType(null), "content_type"),
                arguments("unparseable content type", p -> p.setContentType("json"), "content_type"),
                arguments("no correlation ID", p -> p.getHeaders().remove("x-correlation-id"), "x-correlation-id"),
                arguments(
                        "invalid correlation ID",
                        p -> p.setHeader("x-correlation-id", "has space"),
                        "x-correlation-id"),
                arguments(
                        "correlation ID too long",
                        p -> p.setHeader("x-correlation-id", "a".repeat(65)),
                        "x-correlation-id"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformedBodies")
    void refusesABodyThatIsNotOneJsonObject(String name, byte[] body) {
        assertRefused(message(MESSAGE_ID, body), Problem.MALFORMED_JSON, "$");
    }

    static Stream<Arguments> malformedBodies() {
        String valid = envelope(MESSAGE_ID, EVENT_ID, BODY).toString();
        return Stream.of(
                Arguments.of("empty", new byte[0]),
                Arguments.of("not JSON", utf8("test-only")),
                Arguments.of("an array", utf8("[" + valid + "]")),
                Arguments.of("a repeated key", utf8(valid.replaceFirst("\\{", "{\"schemaVersion\":1,"))),
                Arguments.of("trailing content", utf8(valid + " {}")),
                Arguments.of("invalid UTF-8", new byte[] {'{', '"', (byte) 0xc3, (byte) 0x28, '"', ':', '1', '}'}),
                Arguments.of("a comment", utf8("/* test-only */" + valid)));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidEnvelopes")
    void refusesAnInvalidEnvelope(String name, Consumer<ObjectNode> change, Problem problem, String field) {
        assertRefused(message(MESSAGE_ID, envelope(MESSAGE_ID, EVENT_ID, BODY, change)), problem, field);
    }

    static Stream<Arguments> invalidEnvelopes() {
        return Stream.of(
                invalid("schema version 2", e -> e.put("schemaVersion", 2), Problem.UNSUPPORTED_SCHEMA_VERSION),
                invalid("schema version as text", e -> e.put("schemaVersion", "1"), Problem.UNSUPPORTED_SCHEMA_VERSION),
                invalid("schema version 1.0", e -> e.put("schemaVersion", 1.0), Problem.UNSUPPORTED_SCHEMA_VERSION),
                invalid("no schema version", e -> e.remove("schemaVersion"), Problem.MISSING_FIELD, "schemaVersion"),
                invalid(
                        "another message ID",
                        e -> e.put("messageId", UUID.randomUUID().toString()),
                        Problem.PROPERTY_MISMATCH,
                        "messageId"),
                invalid("message ID a number", e -> e.put("messageId", 7), Problem.INVALID_FIELD, "messageId"),
                invalid(
                        "another message type",
                        e -> e.put("messageType", "event.redelivered"),
                        Problem.PROPERTY_MISMATCH,
                        "messageType"),
                invalid(
                        "another correlation ID",
                        e -> e.put("correlationId", "test-correlation_2"),
                        Problem.PROPERTY_MISMATCH,
                        "correlationId"),
                invalid("occurredAt a number", e -> e.put("occurredAt", 1764493200), Problem.INVALID_FIELD),
                invalid(
                        "occurredAt without offset",
                        e -> e.put("occurredAt", "2026-11-30T09:00:00"),
                        Problem.INVALID_FIELD),
                invalid("no event", e -> e.remove("event"), Problem.MISSING_FIELD, "event"),
                invalid("event not an object", e -> e.put("event", "test-only"), Problem.INVALID_FIELD, "event"),
                invalid("no provider", e -> e.remove("provider"), Problem.MISSING_FIELD, "provider"),
                invalid("provider a string", e -> e.put("provider", "GITHUB"), Problem.INVALID_FIELD, "provider"),
                event("no eventId", e -> e.remove("eventId"), Problem.MISSING_FIELD, "event.eventId"),
                event("eventId not a UUID", e -> e.put("eventId", "test-only"), Problem.INVALID_FIELD, "event.eventId"),
                event("endpointId a number", e -> e.put("endpointId", 5), Problem.INVALID_FIELD, "event.endpointId"),
                event("receivedAt a number", e -> e.put("receivedAt", 0), Problem.INVALID_FIELD, "event.receivedAt"),
                event(
                        "receivedAt in year 10000",
                        e -> e.put("receivedAt", "+10000-01-01T00:00:00Z"),
                        Problem.INVALID_FIELD,
                        "event.receivedAt"),
                event(
                        "receivedAt in nanoseconds",
                        e -> e.put("receivedAt", "2026-11-30T09:00:00.123456789Z"),
                        Problem.INVALID_FIELD,
                        "event.receivedAt"),
                event("sourceIp absent", e -> e.remove("sourceIp"), Problem.MISSING_FIELD, "event.sourceIp"),
                event(
                        "sourceIp a host name",
                        e -> e.put("sourceIp", "test-only.example"),
                        Problem.INVALID_FIELD,
                        "event.sourceIp"),
                event(
                        "sourceIp hex letters",
                        e -> e.put("sourceIp", "abc.def"),
                        Problem.INVALID_FIELD,
                        "event.sourceIp"),
                event(
                        "sourceIp out of range",
                        e -> e.put("sourceIp", "999.1.1.1"),
                        Problem.INVALID_FIELD,
                        "event.sourceIp"),
                event(
                        "sourceIp bad IPv6",
                        e -> e.put("sourceIp", "2001:db8:::7"),
                        Problem.INVALID_FIELD,
                        "event.sourceIp"),
                event("method PUT", e -> e.put("method", "PUT"), Problem.INVALID_FIELD, "event.method"),
                event("queryString absent", e -> e.remove("queryString"), Problem.MISSING_FIELD, "event.queryString"),
                event("queryString a number", e -> e.put("queryString", 1), Problem.INVALID_FIELD, "event.queryString"),
                event(
                        "queryString with NUL",
                        e -> e.put("queryString", "a\u0000b"),
                        Problem.INVALID_FIELD,
                        "event.queryString"),
                event("headers an object", e -> e.putObject("headers"), Problem.INVALID_FIELD, "event.headers"),
                event(
                        "a header of three",
                        e -> ((ArrayNode) e.get("headers"))
                                .addArray()
                                .add("a")
                                .add("b")
                                .add("c"),
                        Problem.INVALID_FIELD,
                        "event.headers"),
                event(
                        "a header value a number",
                        e -> ((ArrayNode) e.get("headers")).addArray().add("a").add(1),
                        Problem.INVALID_FIELD,
                        "event.headers"),
                event(
                        "a header with a lone surrogate",
                        e -> ((ArrayNode) e.get("headers")).addArray().add("a").add("\ud800"),
                        Problem.INVALID_FIELD,
                        "event.headers"),
                event("contentType absent", e -> e.remove("contentType"), Problem.MISSING_FIELD, "event.contentType"),
                event(
                        "body not base64",
                        e -> e.put("bodyBase64", "not base64!"),
                        Problem.INVALID_BODY,
                        "event.bodyBase64"),
                event(
                        "body without padding",
                        e -> e.put("bodyBase64", "eyJvcmRlciI6NDJ9fQ"),
                        Problem.INVALID_BODY,
                        "event.bodyBase64"),
                event(
                        "body base64 with a line break",
                        e -> e.put("bodyBase64", "eyJvcmRl\r\nciI6NDJ9"),
                        Problem.INVALID_BODY,
                        "event.bodyBase64"),
                event("body size off by one", e -> e.put("bodySize", 13), Problem.INVALID_BODY, "event.bodySize"),
                event("body size as text", e -> e.put("bodySize", "12"), Problem.INVALID_BODY, "event.bodySize"),
                event("body size 12.0", e -> e.put("bodySize", 12.0), Problem.INVALID_BODY, "event.bodySize"),
                event(
                        "another body hash",
                        e -> e.put("bodySha256", "0".repeat(64)),
                        Problem.INVALID_BODY,
                        "event.bodySha256"),
                event(
                        "body hash in uppercase",
                        e -> e.put(
                                "bodySha256", e.get("bodySha256").stringValue().toUpperCase()),
                        Problem.INVALID_FIELD,
                        "event.bodySha256"));
    }

    private void assertRefused(Message message, Problem problem, String field) {
        assertThatThrownBy(() -> reader.read(message)).isInstanceOfSatisfying(InvalidMessageException.class, e -> {
            assertThat(e.problem()).isEqualTo(problem);
            assertThat(e.field()).isEqualTo(field);
            assertThat(e.getMessage()).isEqualTo(problem + " at " + field);
        });
    }

    private static Arguments arguments(String name, Consumer<MessageProperties> change, String field) {
        return Arguments.of(name, change, field);
    }

    private static Arguments invalid(String name, Consumer<ObjectNode> change, Problem problem) {
        return invalid(name, change, problem, name.startsWith("schema") ? "schemaVersion" : "occurredAt");
    }

    private static Arguments invalid(String name, Consumer<ObjectNode> change, Problem problem, String field) {
        return Arguments.of(name, change, problem, field);
    }

    private static Arguments event(String name, Consumer<ObjectNode> change, Problem problem, String field) {
        return Arguments.of(
                name, (Consumer<ObjectNode>) e -> change.accept((ObjectNode) e.get("event")), problem, field);
    }
}
