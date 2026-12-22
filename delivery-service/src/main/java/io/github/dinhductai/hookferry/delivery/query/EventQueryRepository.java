package io.github.dinhductai.hookferry.delivery.query;

import java.time.Instant;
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

/**
 * The query API's reads: plain selects, no row locks, every order total. Times, headers and bytes are read into
 * records that hold no connection, so nothing of the database is used after the transaction ends.
 *
 * <p>No statement reads a run's {@code destination_url}: a destination may hold credentials, and the API never shows
 * it. The list reads no body, header, query string or response.
 */
@Repository
class EventQueryRepository {

    /**
     * The newest events with each one's latest run and that run's latest attempt, by attempt number, finished or not:
     * one statement, whatever the limit. The indexes of V4 and the unique key on {@code (run_id, attempt_number)} serve
     * each part.
     */
    static final String LATEST_EVENTS = eventsWhere("true");

    /** The same for the events after a cursor in the list's order; {@code event_newest_first} serves this too. */
    static final String EVENTS_BEFORE = eventsWhere("(received_at, event_id) < (:receivedAt, :eventId)");

    /** @param condition fixed SQL from this class, never input */
    private static String eventsWhere(String condition) {
        return """
            select e.event_id, e.endpoint_id, replica.name as endpoint_name, e.received_at, e.content_type, e.body_size,
                   latest_run.run_id, latest_run.kind, latest_run.status, latest_run.cancel_reason,
                   latest_run.attempt_count, latest_run.next_attempt_at,
                   latest_attempt.attempt_number, latest_attempt.started_at, latest_attempt.finished_at,
                   latest_attempt.outcome, latest_attempt.status_code, latest_attempt.duration_ms
            from (select event_id, endpoint_id, received_at, content_type, body_size
                  from event
                  where %s
                  order by received_at desc, event_id desc
                  limit :limit) e
            left join endpoint_replica replica on replica.endpoint_id = e.endpoint_id
            left join lateral (select run_id, kind, status, cancel_reason, attempt_count,
                                      case when status = 'QUEUED' then next_attempt_at end as next_attempt_at
                               from delivery_run
                               where event_id = e.event_id
                               order by created_at desc, run_id desc
                               limit 1) latest_run on true
            left join lateral (select attempt_number, started_at, finished_at, outcome, status_code, duration_ms
                               from delivery_attempt
                               where run_id = latest_run.run_id
                               order by attempt_number desc
                               limit 1) latest_attempt on true
            order by e.received_at desc, e.event_id desc
            """.formatted(condition);
    }

    static final String EVENT = """
            select e.event_id, e.endpoint_id, replica.name as endpoint_name, e.received_at, e.correlation_id,
                   host(e.source_ip) as source_ip, e.query_string, e.headers::text as headers, e.content_type, e.body,
                   e.body_size, e.body_sha256
            from event e
            left join endpoint_replica replica on replica.endpoint_id = e.endpoint_id
            where e.event_id = :eventId
            """;

    static final String RUNS = """
            select run_id, kind, status, cancel_reason, attempt_count, created_at, finished_at,
                   case when status = 'QUEUED' then next_attempt_at end as next_attempt_at
            from delivery_run
            where event_id = :eventId
            order by created_at desc, run_id desc
            """;

    /** Every attempt of every run of the event, in one statement. */
    static final String ATTEMPTS = """
            select a.run_id, a.attempt_number, a.started_at, a.finished_at, a.outcome, a.status_code, a.duration_ms,
                   a.response_headers::text as response_headers, a.response_excerpt, a.error_detail
            from delivery_attempt a
            join delivery_run r on r.run_id = a.run_id
            where r.event_id = :eventId
            order by a.run_id, a.attempt_number
            """;

    private static final TypeReference<List<List<String>>> HEADER_PAIRS = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final JsonMapper json;

    EventQueryRepository(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    List<EventSummary> findLatest(int limit) {
        return summaries(jdbc.sql(LATEST_EVENTS).param("limit", limit));
    }

    List<EventSummary> findBefore(EventCursor cursor, int limit) {
        return summaries(jdbc.sql(EVENTS_BEFORE)
                .param("receivedAt", cursor.receivedAt().atOffset(ZoneOffset.UTC))
                .param("eventId", cursor.eventId())
                .param("limit", limit));
    }

    private static List<EventSummary> summaries(JdbcClient.StatementSpec statement) {
        return statement
                .query((row, rowNumber) -> {
                    UUID runId = row.getObject("run_id", UUID.class);
                    Integer attemptNumber = row.getObject("attempt_number", Integer.class);
                    LastAttempt attempt = attemptNumber == null
                            ? null
                            : new LastAttempt(
                                    attemptNumber,
                                    instant(row.getObject("started_at", OffsetDateTime.class)),
                                    nullableInstant(row.getObject("finished_at", OffsetDateTime.class)),
                                    row.getString("outcome"),
                                    row.getObject("status_code", Integer.class),
                                    row.getObject("duration_ms", Integer.class));
                    LatestRun run = runId == null
                            ? null
                            : new LatestRun(
                                    runId,
                                    row.getString("kind"),
                                    row.getString("status"),
                                    row.getString("cancel_reason"),
                                    row.getInt("attempt_count"),
                                    nullableInstant(row.getObject("next_attempt_at", OffsetDateTime.class)),
                                    attempt);
                    return new EventSummary(
                            row.getObject("event_id", UUID.class),
                            row.getObject("endpoint_id", UUID.class),
                            row.getString("endpoint_name"),
                            instant(row.getObject("received_at", OffsetDateTime.class)),
                            row.getString("content_type"),
                            row.getInt("body_size"),
                            run);
                })
                .list();
    }

    Optional<StoredEvent> findEvent(UUID eventId) {
        return jdbc.sql(EVENT)
                .param("eventId", eventId)
                .query((row, rowNumber) -> new StoredEvent(
                        row.getObject("event_id", UUID.class),
                        row.getObject("endpoint_id", UUID.class),
                        row.getString("endpoint_name"),
                        instant(row.getObject("received_at", OffsetDateTime.class)),
                        row.getString("correlation_id"),
                        row.getString("source_ip"),
                        row.getString("query_string"),
                        json.readValue(row.getString("headers"), HEADER_PAIRS),
                        row.getString("content_type"),
                        row.getBytes("body"),
                        row.getInt("body_size"),
                        HexFormat.of().formatHex(row.getBytes("body_sha256"))))
                .optional();
    }

    List<StoredRun> findRuns(UUID eventId) {
        return jdbc.sql(RUNS)
                .param("eventId", eventId)
                .query((row, rowNumber) -> new StoredRun(
                        row.getObject("run_id", UUID.class),
                        row.getString("kind"),
                        row.getString("status"),
                        row.getString("cancel_reason"),
                        row.getInt("attempt_count"),
                        nullableInstant(row.getObject("next_attempt_at", OffsetDateTime.class)),
                        instant(row.getObject("created_at", OffsetDateTime.class)),
                        nullableInstant(row.getObject("finished_at", OffsetDateTime.class))))
                .list();
    }

    List<StoredAttempt> findAttempts(UUID eventId) {
        return jdbc.sql(ATTEMPTS)
                .param("eventId", eventId)
                .query((row, rowNumber) -> {
                    String headers = row.getString("response_headers");
                    return new StoredAttempt(
                            row.getObject("run_id", UUID.class),
                            row.getInt("attempt_number"),
                            instant(row.getObject("started_at", OffsetDateTime.class)),
                            nullableInstant(row.getObject("finished_at", OffsetDateTime.class)),
                            row.getString("outcome"),
                            row.getObject("status_code", Integer.class),
                            row.getObject("duration_ms", Integer.class),
                            headers == null ? null : json.readValue(headers, HEADER_PAIRS),
                            row.getBytes("response_excerpt"),
                            row.getString("error_detail"));
                })
                .list();
    }

    private static Instant instant(OffsetDateTime value) {
        return value.toInstant();
    }

    private static @Nullable Instant nullableInstant(@Nullable OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    /** An event as stored, its body included. */
    record StoredEvent(
            UUID eventId,
            UUID endpointId,
            @Nullable String endpointName,
            Instant receivedAt,
            String correlationId,
            @Nullable String sourceIp,
            @Nullable String queryString,
            List<List<String>> headers,
            @Nullable String contentType,
            byte[] body,
            int bodySize,
            String bodySha256) {

        /** Names no value: headers, the query string and the body may hold secrets. */
        @Override
        public String toString() {
            return "StoredEvent[eventId=" + eventId + ", headers=" + headers.size() + ", bodyBytes=" + body.length
                    + "]";
        }
    }

    record StoredRun(
            UUID runId,
            String kind,
            String status,
            @Nullable String cancelReason,
            int attemptCount,
            @Nullable Instant nextAttemptAt,
            Instant createdAt,
            @Nullable Instant finishedAt) {}

    /**
     * @param responseHeaders {@code null} when no response arrived
     * @param responseExcerpt {@code null} when no response arrived; empty for an empty response body
     */
    record StoredAttempt(
            UUID runId,
            int attemptNumber,
            Instant startedAt,
            @Nullable Instant finishedAt,
            @Nullable String outcome,
            @Nullable Integer statusCode,
            @Nullable Integer durationMillis,
            @Nullable List<List<String>> responseHeaders,
            byte @Nullable [] responseExcerpt,
            @Nullable String errorDetail) {

        /** Names no value: the response may hold secrets. */
        @Override
        public String toString() {
            return "StoredAttempt[runId=" + runId + ", attemptNumber=" + attemptNumber + ", outcome=" + outcome + "]";
        }
    }
}
