package io.github.dinhductai.hookferry.ingestion.intake;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class IntakeEventRepository {

    private static final String INSERT = """
            insert into intake_event (event_id, endpoint_id, received_at, correlation_id, source_ip, query_string,
                                      headers, content_type, body, body_size, body_sha256)
            values (:eventId, :endpointId, :receivedAt, :correlationId, cast(:sourceIp as inet), :queryString,
                    cast(:headers as jsonb), :contentType, :body, :bodySize, :bodySha256)
            """;

    private static final String FIND_STORED = """
            select event_id, endpoint_id, received_at, host(source_ip) as source_address, query_string,
                   headers::text as headers, content_type, body, body_sha256
            from intake_event
            where event_id = :eventId
            """;

    private static final TypeReference<List<List<String>>> HEADER_PAIRS = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final JsonMapper json;

    public IntakeEventRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /**
     * Stores the event. Call it inside the transaction that also stores its outbox record.
     *
     * @param bodySha256 the 32 bytes of SHA-256 over the body
     */
    public void insert(UUID eventId, ReceivedWebhook webhook, byte[] bodySha256) {
        jdbc.sql(INSERT)
                .param("eventId", eventId)
                .param("endpointId", webhook.endpointId())
                .param("receivedAt", OffsetDateTime.ofInstant(webhook.receivedAt(), ZoneOffset.UTC))
                .param("correlationId", webhook.correlationId())
                .param("sourceIp", webhook.sourceAddress())
                .param("queryString", webhook.queryString())
                .param("headers", headersAsJson(webhook.headers()))
                .param("contentType", webhook.contentType())
                .param("body", webhook.body())
                .param("bodySize", webhook.body().length)
                .param("bodySha256", bodySha256)
                .update();
    }

    /** {@code [[name, value], ...]}, the schema's shape for headers. */
    private String headersAsJson(List<ReceivedHeader> headers) {
        return json.writeValueAsString(headers.stream()
                .map(header -> List.of(header.name(), header.value()))
                .toList());
    }

    /**
     * The event as stored, body included, for publishing. Only the outbox relay reads it, one event at a time.
     *
     * @throws IllegalStateException if the event has no body: bodies are purged only after dispatch (M2)
     */
    public Optional<StoredEvent> findStored(UUID eventId) {
        return jdbc.sql(FIND_STORED)
                .param("eventId", eventId)
                .query((row, rowNumber) -> {
                    byte[] body = row.getBytes("body");
                    if (body == null) {
                        throw new IllegalStateException("The stored event has no body");
                    }
                    return new StoredEvent(
                            row.getObject("event_id", UUID.class),
                            row.getObject("endpoint_id", UUID.class),
                            row.getObject("received_at", OffsetDateTime.class).toInstant(),
                            row.getString("source_address"),
                            row.getString("query_string"),
                            json.readValue(row.getString("headers"), HEADER_PAIRS),
                            row.getString("content_type"),
                            body,
                            row.getBytes("body_sha256"));
                })
                .optional();
    }
}
