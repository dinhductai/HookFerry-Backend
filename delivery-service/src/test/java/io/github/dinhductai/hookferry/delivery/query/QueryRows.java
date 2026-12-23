package io.github.dinhductai.hookferry.delivery.query;

import io.github.dinhductai.hookferry.delivery.TestSecrets;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Rows for the query API's tests, written straight into Delivery's tables in any state the dispatcher can leave them
 * in. Every value is synthetic.
 */
final class QueryRows {

    static final String DESTINATION = "http://localhost:8099/hooks/test-only?token=test-only-destination-secret";

    private final JdbcClient jdbc;

    QueryRows(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    void emptyTables() {
        jdbc.sql("truncate delivery_attempt, delivery_run, event, processed_message, endpoint_replica")
                .update();
    }

    void endpoint(UUID endpointId, String name) {
        jdbc.sql("""
                        insert into endpoint_replica (endpoint_id, project_id, name, status, destination_url,
                                                      destination_digest, config_version, synced_at)
                        values (:endpointId, gen_random_uuid(), :name, 'ACTIVE', :destination, :digest, 1, now())""")
                .param("endpointId", endpointId)
                .param("name", name)
                .param("destination", TestSecrets.replicaDestination(endpointId, DESTINATION))
                .param("digest", TestSecrets.digest(DESTINATION))
                .update();
    }

    /** An event with a small JSON body and one header. */
    void event(UUID eventId, UUID endpointId, Instant receivedAt) {
        event(
                eventId,
                endpointId,
                receivedAt,
                "[[\"Content-Type\", \"application/json\"]]",
                null,
                "{}".getBytes(StandardCharsets.UTF_8));
    }

    void event(
            UUID eventId,
            UUID endpointId,
            Instant receivedAt,
            String headersJson,
            @Nullable String queryString,
            byte[] body) {
        jdbc.sql("""
                        insert into event (event_id, endpoint_id, received_at, correlation_id, source_ip, query_string,
                                           headers, content_type, body, body_size, body_sha256)
                        values (:eventId, :endpointId, :receivedAt, 'test-correlation_query', '2001:db8::7',
                                :queryString, cast(:headers as jsonb),
                                (select h ->> 1 from jsonb_array_elements(cast(:headers as jsonb)) h
                                 where lower(h ->> 0) = 'content-type' limit 1),
                                :body, :bodySize, :bodySha256)""")
                .param("eventId", eventId)
                .param("endpointId", endpointId)
                .param("receivedAt", at(receivedAt))
                .param("queryString", queryString)
                .param("headers", headersJson)
                .param("body", body)
                .param("bodySize", body.length)
                .param("bodySha256", sha256(body))
                .update();
    }

    /** A run as the dispatcher leaves it; its destination is always set, and must never be shown. */
    void run(UUID runId, UUID eventId, String kind, String status, int attemptCount, Instant createdAt) {
        jdbc.sql("""
                        insert into delivery_run (run_id, event_id, endpoint_id, kind, status, destination_url, destination_digest,
                                                  next_attempt_at, lease_expires_at, attempt_count, created_at,
                                                  finished_at)
                        values (:runId, :eventId, (select endpoint_id from event where event_id = :eventId), :kind, :status, :destination, :digest, :createdAt,
                                case when :status = 'IN_PROGRESS' then cast(:createdAt as timestamptz) + interval '60 s'
                                end,
                                :attemptCount, :createdAt,
                                case when :status in ('SUCCEEDED', 'FAILED') then cast(:createdAt as timestamptz) end)""")
                .param("runId", runId)
                .param("eventId", eventId)
                .param("kind", kind)
                .param("status", status)
                .param("destination", TestSecrets.runDestination(runId, DESTINATION))
                .param("digest", TestSecrets.digest(DESTINATION))
                .param("attemptCount", attemptCount)
                .param("createdAt", at(createdAt))
                .update();
    }

    /** An attempt still in flight: no finish, outcome, status, duration or response. */
    void attemptInFlight(UUID runId, int number, Instant startedAt) {
        jdbc.sql("""
                        insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at)
                        values (gen_random_uuid(), :runId, :number, :startedAt)""")
                .param("runId", runId)
                .param("number", number)
                .param("startedAt", at(startedAt))
                .update();
    }

    /**
     * A finished attempt.
     *
     * @param responseHeadersJson {@code null} when no response arrived
     * @param excerpt {@code null} when no response arrived
     */
    void attempt(
            UUID runId,
            int number,
            Instant startedAt,
            String outcome,
            @Nullable Integer statusCode,
            @Nullable String responseHeadersJson,
            byte @Nullable [] excerpt,
            @Nullable String errorDetail) {
        jdbc.sql("""
                        insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at, finished_at,
                                                      outcome, status_code, duration_ms, response_headers,
                                                      response_excerpt, error_detail)
                        values (gen_random_uuid(), :runId, :number, :startedAt,
                                cast(:startedAt as timestamptz) + interval '25 milliseconds', :outcome, :statusCode, 25,
                                cast(:responseHeaders as jsonb), :excerpt, :errorDetail)""")
                .param("runId", runId)
                .param("number", number)
                .param("startedAt", at(startedAt))
                .param("outcome", outcome)
                .param("statusCode", statusCode)
                .param("responseHeaders", responseHeadersJson)
                .param("excerpt", excerpt)
                .param("errorDetail", errorDetail)
                .update();
    }

    /**
     * Lets an event have several runs of any kind, as M2's replays will. Only for a test's own database: V2 allows one
     * INITIAL run per event.
     */
    void allowSeveralRunsPerEvent() {
        jdbc.sql("alter table delivery_run drop constraint delivery_run_kind_check")
                .update();
        jdbc.sql("drop index one_initial_run_per_event").update();
    }

    private static OffsetDateTime at(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
