package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.TestEvents;
import io.github.dinhductai.hookferry.delivery.TestSecrets;
import io.github.dinhductai.hookferry.delivery.event.AcceptedEvent;
import io.github.dinhductai.hookferry.delivery.event.EventRepository;
import io.github.dinhductai.hookferry.delivery.run.DeliveryRunRepository;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Stored events, their runs and attempts, for the dispatcher's tests. Every value is synthetic. */
final class TestRuns {

    static final List<List<String>> HEADERS = List.of(
            List.of("Content-Type", "application/octet-stream"),
            List.of("X-Test-Only", "first"),
            List.of("X-Test-Only", "second"));

    private TestRuns() {}

    static AcceptedEvent event(UUID eventId, String correlationId, List<List<String>> headers, byte[] body) {
        return event(eventId, TestEvents.ENDPOINT, correlationId, headers, body);
    }

    static AcceptedEvent event(
            UUID eventId, UUID endpointId, String correlationId, List<List<String>> headers, byte[] body) {
        String contentType = headers.stream()
                .filter(line -> line.get(0).equalsIgnoreCase("Content-Type"))
                .map(line -> line.get(1))
                .findFirst()
                .orElse(null);
        return new AcceptedEvent(
                eventId,
                endpointId,
                TestEvents.RECEIVED,
                correlationId,
                TestEvents.address("2001:db8::7"),
                "incoming=test-only-query",
                headers,
                contentType,
                body,
                TestEvents.sha256(body));
    }

    /**
     * Stores the event and its INITIAL run, QUEUED and due at {@code createdAt}, as the consumer does.
     *
     * @return the run's ID
     */
    static UUID queue(
            EventRepository events,
            DeliveryRunRepository runs,
            AcceptedEvent event,
            @Nullable String destination,
            Instant createdAt) {
        OffsetDateTime at = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        events.insert(event, at);
        UUID runId = UUID.randomUUID();
        runs.insertInitial(runId, event.eventId(), destination, at);
        return runId;
    }

    static RunRow run(JdbcClient jdbc, UUID runId) {
        return jdbc.sql("""
                        select status, attempt_count, lease_expires_at, next_attempt_at, finished_at, destination_url
                        from delivery_run where run_id = :runId""")
                .param("runId", runId)
                .query((row, rowNumber) -> new RunRow(
                        row.getString("status"),
                        row.getInt("attempt_count"),
                        instant(row.getObject("lease_expires_at", OffsetDateTime.class)),
                        instant(row.getObject("next_attempt_at", OffsetDateTime.class)),
                        instant(row.getObject("finished_at", OffsetDateTime.class)),
                        TestSecrets.readRunDestination(runId, row.getString("destination_url"))))
                .single();
    }

    static List<AttemptRow> attempts(JdbcClient jdbc, UUID runId) {
        return jdbc.sql("""
                        select attempt_number, started_at, finished_at, outcome, status_code, duration_ms,
                               response_headers::text as response_headers, response_excerpt, error_detail
                        from delivery_attempt where run_id = :runId order by attempt_number""")
                .param("runId", runId)
                .query((row, rowNumber) -> new AttemptRow(
                        row.getInt("attempt_number"),
                        instant(row.getObject("started_at", OffsetDateTime.class)),
                        instant(row.getObject("finished_at", OffsetDateTime.class)),
                        row.getString("outcome"),
                        row.getObject("status_code", Integer.class),
                        row.getObject("duration_ms", Integer.class),
                        row.getString("response_headers"),
                        row.getBytes("response_excerpt"),
                        row.getString("error_detail")))
                .list();
    }

    private static @Nullable Instant instant(@Nullable OffsetDateTime value) {
        return value == null ? null : value.toInstant();
    }

    record RunRow(
            String status,
            int attemptCount,
            @Nullable Instant leaseExpiresAt,
            Instant nextAttemptAt,
            @Nullable Instant finishedAt,
            @Nullable String destinationUrl) {}

    record AttemptRow(
            int number,
            Instant startedAt,
            @Nullable Instant finishedAt,
            @Nullable String outcome,
            @Nullable Integer statusCode,
            @Nullable Integer durationMillis,
            @Nullable String responseHeaders,
            byte @Nullable [] responseExcerpt,
            @Nullable String errorDetail) {}
}
