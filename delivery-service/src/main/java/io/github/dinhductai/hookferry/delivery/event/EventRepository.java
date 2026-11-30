package io.github.dinhductai.hookferry.delivery.event;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Delivery's copy of each accepted event. An event is written once and never changed. */
@Repository
public class EventRepository {

    private static final String INSERT = """
            insert into event (event_id, endpoint_id, received_at, correlation_id, source_ip, query_string, headers,
                               content_type, body, body_size, body_sha256, stored_at)
            values (:eventId, :endpointId, :receivedAt, :correlationId, cast(:sourceIp as inet), :queryString,
                    cast(:headers as jsonb), :contentType, :body, :bodySize, :bodySha256, :storedAt)
            """;

    private static final String FIND_IDENTITY = """
            select endpoint_id, received_at, correlation_id, host(source_ip) as source_ip, query_string,
                   headers::text as headers, content_type, body_size, body_sha256
            from event
            where event_id = :eventId
            """;

    private static final TypeReference<List<List<String>>> HEADER_PAIRS = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public EventRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** Stores the event. Call it inside the transaction that also stores its message ID and its initial run. */
    public void insert(AcceptedEvent event, OffsetDateTime storedAt) {
        jdbc.sql(INSERT)
                .param("eventId", event.eventId())
                .param("endpointId", event.endpointId())
                .param("receivedAt", OffsetDateTime.ofInstant(event.receivedAt(), ZoneOffset.UTC))
                .param("correlationId", event.correlationId())
                .param(
                        "sourceIp",
                        event.sourceAddress() == null
                                ? null
                                : event.sourceAddress().getHostAddress())
                .param("queryString", event.queryString())
                .param("headers", json.writeValueAsString(event.headers()))
                .param("contentType", event.contentType())
                .param("body", event.body())
                .param("bodySize", event.body().length)
                .param("bodySha256", event.bodySha256())
                .param("storedAt", storedAt)
                .update();
    }

    /** The stored event's immutable data, without its body, if the event is stored. */
    public Optional<EventIdentity> findIdentity(UUID eventId) {
        return jdbc.sql(FIND_IDENTITY)
                .param("eventId", eventId)
                .query((row, rowNumber) -> new EventIdentity(
                        row.getObject("endpoint_id", UUID.class),
                        row.getObject("received_at", OffsetDateTime.class).toInstant(),
                        row.getString("correlation_id"),
                        address(row.getString("source_ip")),
                        row.getString("query_string"),
                        json.readValue(row.getString("headers"), HEADER_PAIRS),
                        row.getString("content_type"),
                        row.getInt("body_size"),
                        HexFormat.of().formatHex(row.getBytes("body_sha256"))))
                .optional();
    }

    /** PostgreSQL's {@code host()} returns an address literal, so this never looks a name up. */
    private static @Nullable InetAddress address(@Nullable String literal) {
        if (literal == null) {
            return null;
        }
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("PostgreSQL returned an invalid address literal", e);
        }
    }
}
