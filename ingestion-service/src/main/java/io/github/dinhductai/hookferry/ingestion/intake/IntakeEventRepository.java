package io.github.dinhductai.hookferry.ingestion.intake;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class IntakeEventRepository {

    private static final String INSERT = """
            insert into intake_event (event_id, endpoint_id, received_at, correlation_id, source_ip, query_string,
                                      headers, content_type, body, body_size, body_sha256)
            values (:eventId, :endpointId, :receivedAt, :correlationId, cast(:sourceIp as inet), :queryString,
                    cast(:headers as jsonb), :contentType, :body, :bodySize, :bodySha256)
            """;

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
}
