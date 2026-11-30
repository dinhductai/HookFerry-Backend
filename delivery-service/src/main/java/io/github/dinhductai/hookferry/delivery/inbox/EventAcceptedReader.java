package io.github.dinhductai.hookferry.delivery.inbox;

import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.INVALID_BODY;
import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.INVALID_FIELD;
import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.INVALID_PROPERTIES;
import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.MALFORMED_JSON;
import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.MISSING_FIELD;
import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.PROPERTY_MISMATCH;
import static io.github.dinhductai.hookferry.delivery.inbox.InvalidMessageException.Problem.UNSUPPORTED_SCHEMA_VERSION;

import io.github.dinhductai.hookferry.contracts.Messaging;
import io.github.dinhductai.hookferry.contracts.event.EventAcceptedV1;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.stereotype.Component;
import org.springframework.util.InvalidMimeTypeException;
import org.springframework.util.MimeType;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads an {@code event.accepted} v1 message and checks everything Delivery relies on before anything is stored: the
 * AMQP properties, the JSON types and formats of every field, the body against its size and SHA-256, and the envelope
 * against the properties. Fields it does not know are ignored, so producers may add fields within version 1.
 *
 * <p>Anything wrong throws an {@link InvalidMessageException}: the message can never be processed. Values that could
 * make an insert fail for ever, such as a NUL character or an out-of-range date, are refused here, so a database error
 * is never caused by the message itself.
 */
@Component
public class EventAcceptedReader {

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private static final Pattern UUID_TEXT =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    /** The correlation ID rule of every HookFerry service. */
    private static final Pattern CORRELATION_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern IPV4 =
            Pattern.compile("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$");
    private static final Pattern IPV6_CHARACTERS = Pattern.compile("^[0-9A-Fa-f:.]+$");
    private static final MimeType JSON_TYPE = MimeType.valueOf(Messaging.CONTENT_TYPE);

    /**
     * @throws InvalidMessageException if the message can never be processed
     */
    public AcceptedMessage read(Message message) {
        MessageProperties properties = message.getMessageProperties();
        UUID messageId = uuid(properties.getMessageId(), "message_id", INVALID_PROPERTIES);
        if (!EventAcceptedV1.MESSAGE_TYPE.equals(properties.getType())) {
            throw new InvalidMessageException(INVALID_PROPERTIES, "type");
        }
        if (!isJson(properties.getContentType())) {
            throw new InvalidMessageException(INVALID_PROPERTIES, "content_type");
        }
        String correlationId = correlationId(properties);

        JsonNode root = parse(message.getBody());
        JsonNode schemaVersion = required(root, "schemaVersion", "schemaVersion");
        if (!schemaVersion.isIntegralNumber()
                || !schemaVersion.canConvertToInt()
                || schemaVersion.intValue() != EventAcceptedV1.SCHEMA_VERSION) {
            throw new InvalidMessageException(UNSUPPORTED_SCHEMA_VERSION, "schemaVersion");
        }
        if (!messageId.equals(uuid(string(root, "messageId", "messageId"), "messageId", INVALID_FIELD))) {
            throw new InvalidMessageException(PROPERTY_MISMATCH, "messageId");
        }
        if (!EventAcceptedV1.MESSAGE_TYPE.equals(string(root, "messageType", "messageType"))) {
            throw new InvalidMessageException(PROPERTY_MISMATCH, "messageType");
        }
        instant(string(root, "occurredAt", "occurredAt"), "occurredAt");
        if (!correlationId.equals(string(root, "correlationId", "correlationId"))) {
            throw new InvalidMessageException(PROPERTY_MISMATCH, "correlationId");
        }
        provider(required(root, "provider", "provider"));
        return new AcceptedMessage(messageId, event(object(required(root, "event", "event"), "event"), correlationId));
    }

    private static AcceptedEvent event(JsonNode event, String correlationId) {
        UUID eventId = uuid(string(event, "eventId", "event.eventId"), "event.eventId", INVALID_FIELD);
        UUID endpointId = uuid(string(event, "endpointId", "event.endpointId"), "event.endpointId", INVALID_FIELD);
        Instant receivedAt = instant(string(event, "receivedAt", "event.receivedAt"), "event.receivedAt");
        String sourceIp = nullableString(event, "sourceIp", "event.sourceIp");
        if (!"POST".equals(string(event, "method", "event.method"))) {
            throw new InvalidMessageException(INVALID_FIELD, "event.method");
        }
        String queryString = nullableString(event, "queryString", "event.queryString");
        List<List<String>> headers = headers(required(event, "headers", "event.headers"));
        String contentType = nullableString(event, "contentType", "event.contentType");
        byte[] body = body(string(event, "bodyBase64", "event.bodyBase64"));
        JsonNode bodySize = required(event, "bodySize", "event.bodySize");
        if (!bodySize.isIntegralNumber() || !bodySize.canConvertToInt() || bodySize.intValue() != body.length) {
            throw new InvalidMessageException(INVALID_BODY, "event.bodySize");
        }
        String bodySha256 = string(event, "bodySha256", "event.bodySha256");
        if (!SHA256_HEX.matcher(bodySha256).matches()) {
            throw new InvalidMessageException(INVALID_FIELD, "event.bodySha256");
        }
        byte[] digest = sha256(body);
        if (!MessageDigest.isEqual(digest, HexFormat.of().parseHex(bodySha256))) {
            throw new InvalidMessageException(INVALID_BODY, "event.bodySha256");
        }
        return new AcceptedEvent(
                eventId,
                endpointId,
                receivedAt,
                correlationId,
                sourceIp == null ? null : address(sourceIp),
                queryString,
                headers,
                contentType,
                body,
                digest);
    }

    private static JsonNode parse(byte[] body) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JacksonException e) {
            throw new InvalidMessageException(MALFORMED_JSON, "$");
        }
        return object(root, "$");
    }

    private static String correlationId(MessageProperties properties) {
        if (properties.getHeader(Messaging.CORRELATION_ID_HEADER) instanceof String value
                && CORRELATION_ID.matcher(value).matches()) {
            return value;
        }
        throw new InvalidMessageException(INVALID_PROPERTIES, Messaging.CORRELATION_ID_HEADER);
    }

    private static boolean isJson(@Nullable String contentType) {
        if (contentType == null) {
            return false;
        }
        try {
            return JSON_TYPE.equalsTypeAndSubtype(MimeType.valueOf(contentType));
        } catch (InvalidMimeTypeException e) {
            return false;
        }
    }

    /** {@code provider} is null for Generic endpoints; GitHub's object arrives in M2 and is not stored here. */
    private static void provider(JsonNode provider) {
        if (provider.isNull()) {
            return;
        }
        object(provider, "provider");
        for (String name : List.of("type", "deliveryId", "eventType")) {
            string(provider, name, "provider." + name);
        }
    }

    private static List<List<String>> headers(JsonNode headers) {
        if (!headers.isArray()) {
            throw new InvalidMessageException(INVALID_FIELD, "event.headers");
        }
        List<List<String>> pairs = new ArrayList<>(headers.size());
        for (JsonNode pair : headers.values()) {
            if (!pair.isArray()
                    || pair.size() != 2
                    || !pair.get(0).isString()
                    || !pair.get(1).isString()
                    || !storable(pair.get(0).stringValue())
                    || !storable(pair.get(1).stringValue())) {
                throw new InvalidMessageException(INVALID_FIELD, "event.headers");
            }
            pairs.add(List.of(pair.get(0).stringValue(), pair.get(1).stringValue()));
        }
        return List.copyOf(pairs);
    }

    /** Standard base64 with padding, and nothing else: decoding and encoding again gives the same text. */
    private static byte[] body(String base64) {
        byte[] body;
        try {
            body = Base64.getDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new InvalidMessageException(INVALID_BODY, "event.bodyBase64");
        }
        if (!Base64.getEncoder().encodeToString(body).equals(base64)) {
            throw new InvalidMessageException(INVALID_BODY, "event.bodyBase64");
        }
        return body;
    }

    /** An IP address literal only: a host name is refused, so nothing is ever looked up. */
    private static InetAddress address(String literal) {
        boolean literalShape = IPV4.matcher(literal).matches()
                || (literal.indexOf(':') >= 0
                        && IPV6_CHARACTERS.matcher(literal).matches());
        if (literalShape) {
            try {
                return InetAddress.getByName(literal);
            } catch (UnknownHostException e) {
                // falls through
            }
        }
        throw new InvalidMessageException(INVALID_FIELD, "event.sourceIp");
    }

    /** ISO-8601 with an offset, a year PostgreSQL stores, and at most microseconds, as PostgreSQL keeps them. */
    private static Instant instant(String text, String field) {
        OffsetDateTime time;
        try {
            time = OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        } catch (DateTimeParseException e) {
            throw new InvalidMessageException(INVALID_FIELD, field);
        }
        if (time.getYear() < 1 || time.getYear() > 9999 || time.getNano() % 1000 != 0) {
            throw new InvalidMessageException(INVALID_FIELD, field);
        }
        return time.toInstant();
    }

    private static UUID uuid(@Nullable String text, String field, InvalidMessageException.Problem problem) {
        if (text == null || !UUID_TEXT.matcher(text).matches()) {
            throw new InvalidMessageException(problem, field);
        }
        return UUID.fromString(text);
    }

    private static JsonNode object(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            throw new InvalidMessageException(field.equals("$") ? MALFORMED_JSON : INVALID_FIELD, field);
        }
        return node;
    }

    private static JsonNode required(JsonNode object, String name, String field) {
        if (!object.has(name)) {
            throw new InvalidMessageException(MISSING_FIELD, field);
        }
        return object.get(name);
    }

    private static String string(JsonNode object, String name, String field) {
        JsonNode node = required(object, name, field);
        if (!node.isString() || !storable(node.stringValue())) {
            throw new InvalidMessageException(INVALID_FIELD, field);
        }
        return node.stringValue();
    }

    private static @Nullable String nullableString(JsonNode object, String name, String field) {
        JsonNode node = required(object, name, field);
        return node.isNull() ? null : string(object, name, field);
    }

    /** Text PostgreSQL can store in text and jsonb columns: no NUL character and no unpaired surrogate. */
    private static boolean storable(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\u0000') {
                return false;
            }
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every Java runtime provides SHA-256", e);
        }
    }
}
