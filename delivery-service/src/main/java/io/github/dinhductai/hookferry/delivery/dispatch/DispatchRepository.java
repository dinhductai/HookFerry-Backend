package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.config.DeliverySettings;
import io.github.dinhductai.hookferry.delivery.run.CancelReason;
import io.github.dinhductai.hookferry.delivery.secrets.DestinationContexts;
import io.github.dinhductai.hookferry.delivery.secrets.SecretBox;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * The dispatcher's SQL on {@code delivery_run} and {@code delivery_attempt}. Every state change is a conditional
 * update on the run's status and attempt number, so a worker or recovery that acts on an outdated view changes
 * nothing. Call these inside the store's short transactions only. A run's destination is stored encrypted, bound to the
 * run (M1-8, ADR 0014): this repository encrypts and decrypts it.
 */
@Repository
class DispatchRepository {

    /** The advisory lock that claims take turns under; any number no other lock of this database uses. */
    private static final long CLAIM_LOCK = 1_016_000_001L;

    // The earliest due run among the endpoints that have a free place (M2-2, ADR 0016). `waiting` steps through the
    // index
    // from one endpoint with waiting runs to the next, so the cost grows with those endpoints, not with their runs.
    static final String FIND_NEXT_DUE = """
            with recursive waiting (endpoint_id) as (
                (select endpoint_id from delivery_run where status = 'QUEUED' order by endpoint_id limit 1)
                union all
                select (select next.endpoint_id from delivery_run next
                        where next.status = 'QUEUED' and next.endpoint_id > w.endpoint_id
                        order by next.endpoint_id limit 1)
                from waiting w where w.endpoint_id is not null
            )
            select earliest.run_id
            from waiting w
            left join endpoint_replica p on p.endpoint_id = w.endpoint_id
            cross join lateral (
                select first.run_id, first.next_attempt_at from delivery_run first
                where first.status = 'QUEUED' and first.endpoint_id = w.endpoint_id and first.next_attempt_at <= :now
                order by first.next_attempt_at
                limit 1
            ) earliest
            where (select count(*) from delivery_run sending
                   where sending.status = 'IN_PROGRESS' and sending.endpoint_id = w.endpoint_id)
                  < coalesce(p.max_concurrent_attempts, :defaultLimit)
            order by earliest.next_attempt_at
            limit 1
            """;

    // Only the run row is locked. One that a change to its endpoint has locked meanwhile is left for the next look.
    private static final String LOCK_DUE = """
            select r.run_id, r.event_id, r.kind, r.destination_url, r.created_at, r.endpoint_id, e.correlation_id
            from delivery_run r
            join event e using (event_id)
            where r.run_id = :runId and r.status = 'QUEUED' and r.next_attempt_at <= :now
            for update of r skip locked
            """;

    private static final String SET_DESTINATION = """
            update delivery_run set destination_url = :destinationUrl, destination_digest = :destinationDigest
            where run_id = :runId and status = 'QUEUED' and destination_url is null
            """;

    private static final String DEFER = """
            update delivery_run set next_attempt_at = :nextAttemptAt
            where run_id = :runId and status = 'QUEUED'
            """;

    private static final String CANCEL = """
            update delivery_run set status = 'CANCELLED', cancel_reason = :reason, finished_at = :finishedAt
            where run_id = :runId and status = 'QUEUED'
            """;

    private static final String START_ATTEMPT = """
            update delivery_run
            set status = 'IN_PROGRESS', attempt_count = attempt_count + 1, lease_expires_at = :leaseExpiresAt
            where run_id = :runId and status = 'QUEUED'
            returning attempt_count
            """;

    private static final String INSERT_ATTEMPT = """
            insert into delivery_attempt (attempt_id, run_id, attempt_number, started_at)
            values (:attemptId, :runId, :attemptNumber, :startedAt)
            """;

    private static final String FIND_CONTENT = """
            select headers::text as headers, body from event where event_id = :eventId
            """;

    // The fence: only the worker of the run's current attempt, while the run is still IN_PROGRESS, may record it. Waits
    // for a recovery that holds the run, and then finds nothing.
    private static final String LOCK_CURRENT = """
            select r.endpoint_id, r.attempt_count - r.interrupted_count as attempts_used,
                   (select a.started_at from delivery_attempt a
                    where a.run_id = r.run_id and a.attempt_number = 1) as first_started_at
            from delivery_run r
            where r.run_id = :runId and r.status = 'IN_PROGRESS' and r.attempt_count = :attemptNumber
            for update of r
            """;

    private static final String FINISH_RUN = """
            update delivery_run set status = :status, finished_at = :finishedAt, lease_expires_at = null
            where run_id = :runId and status = 'IN_PROGRESS' and attempt_count = :attemptNumber
            """;

    private static final String FINISH_ATTEMPT = """
            update delivery_attempt
            set finished_at = :finishedAt, outcome = :outcome, status_code = :statusCode, duration_ms = :durationMillis,
                response_headers = cast(:responseHeaders as jsonb), response_excerpt = :responseExcerpt,
                error_detail = :errorDetail
            where run_id = :runId and attempt_number = :attemptNumber and outcome is null
            """;

    // Runs whose lease has expired, locked; a run whose outcome is being recorded right now is skipped.
    private static final String LOCK_EXPIRED = """
            select r.run_id, r.event_id, r.attempt_count, r.interrupted_count, e.correlation_id
            from delivery_run r
            join event e using (event_id)
            where r.status = 'IN_PROGRESS' and r.lease_expires_at <= :now
            order by r.lease_expires_at
            limit :limit
            for update of r skip locked
            """;

    private static final String INTERRUPT_ATTEMPT = """
            update delivery_attempt
            set finished_at = :finishedAt, outcome = 'INTERRUPTED', error_detail = :errorDetail
            where run_id = :runId and attempt_number = :attemptNumber and outcome is null
            """;

    private static final String REQUEUE = """
            update delivery_run set status = 'QUEUED', lease_expires_at = null, next_attempt_at = :nextAttemptAt
            where run_id = :runId and status = 'IN_PROGRESS' and attempt_count = :attemptNumber
            """;

    private static final String COUNT_INTERRUPTION = """
            update delivery_run set interrupted_count = interrupted_count + 1 where run_id = :runId
            """;

    private static final TypeReference<List<List<String>>> HEADER_PAIRS = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final JsonMapper json;
    private final SecretBox secretBox;

    DispatchRepository(JdbcClient jdbc, JsonMapper json, SecretBox secretBox) {
        this.jdbc = jdbc;
        this.json = json;
        this.secretBox = secretBox;
    }

    /**
     * Waits until no other claim is running, and keeps others waiting until this transaction ends: two at once could
     * both count the same free place. Call it before {@link #lockNextDue}, whose own statement then sees every claim
     * committed before.
     */
    void lockClaims() {
        jdbc.sql("select pg_advisory_xact_lock(:key)")
                .param("key", CLAIM_LOCK)
                .query((row, rowNumber) -> true)
                .single();
    }

    /** The earliest due run whose endpoint is sending fewer runs than its limit. */
    Optional<DueRun> lockNextDue(OffsetDateTime now) {
        return jdbc.sql(FIND_NEXT_DUE)
                .param("now", now)
                .param("defaultLimit", DeliverySettings.DEFAULT.maxConcurrentAttempts())
                .query(UUID.class)
                .optional()
                .flatMap(runId -> lockDue(runId, now));
    }

    private Optional<DueRun> lockDue(UUID dueRunId, OffsetDateTime now) {
        return jdbc.sql(LOCK_DUE)
                .param("runId", dueRunId)
                .param("now", now)
                .query((row, rowNumber) -> {
                    UUID runId = row.getObject("run_id", UUID.class);
                    String stored = row.getString("destination_url");
                    return new DueRun(
                            runId,
                            row.getObject("event_id", UUID.class),
                            row.getString("kind"),
                            stored == null ? null : secretBox.decrypt(stored, DestinationContexts.run(runId)),
                            row.getObject("endpoint_id", UUID.class),
                            row.getString("correlation_id"),
                            row.getObject("created_at", OffsetDateTime.class));
                })
                .optional();
    }

    /** Takes the snapshot of a destination that was missing when the run was created. */
    void setDestination(UUID runId, String destinationUrl) {
        requireOne(
                jdbc.sql(SET_DESTINATION)
                        .param("runId", runId)
                        .param("destinationUrl", secretBox.encrypt(destinationUrl, DestinationContexts.run(runId)))
                        .param("destinationDigest", secretBox.digest(destinationUrl))
                        .update(),
                "set the destination of");
    }

    void defer(UUID runId, OffsetDateTime nextAttemptAt) {
        requireOne(
                jdbc.sql(DEFER)
                        .param("runId", runId)
                        .param("nextAttemptAt", nextAttemptAt)
                        .update(),
                "defer");
    }

    void cancel(UUID runId, CancelReason reason, OffsetDateTime finishedAt) {
        requireOne(
                jdbc.sql(CANCEL)
                        .param("runId", runId)
                        .param("reason", reason.name())
                        .param("finishedAt", finishedAt)
                        .update(),
                "cancel");
    }

    /** @return the new attempt's number */
    int startAttempt(UUID runId, OffsetDateTime leaseExpiresAt) {
        return jdbc.sql(START_ATTEMPT)
                .param("runId", runId)
                .param("leaseExpiresAt", leaseExpiresAt)
                .query(Integer.class)
                .optional()
                .orElseThrow(() -> new IllegalStateException("A locked QUEUED run could not be started"));
    }

    void insertAttempt(UUID attemptId, UUID runId, int attemptNumber, OffsetDateTime startedAt) {
        jdbc.sql(INSERT_ATTEMPT)
                .param("attemptId", attemptId)
                .param("runId", runId)
                .param("attemptNumber", attemptNumber)
                .param("startedAt", startedAt)
                .update();
    }

    EventContent findContent(UUID eventId) {
        return jdbc.sql(FIND_CONTENT)
                .param("eventId", eventId)
                .query((row, rowNumber) ->
                        new EventContent(json.readValue(row.getString("headers"), HEADER_PAIRS), row.getBytes("body")))
                .single();
    }

    /** @return empty if the run is no longer IN_PROGRESS with this attempt: a stale worker */
    Optional<CurrentRun> lockCurrent(UUID runId, int attemptNumber) {
        return jdbc.sql(LOCK_CURRENT)
                .param("runId", runId)
                .param("attemptNumber", attemptNumber)
                .query((row, rowNumber) -> new CurrentRun(
                        row.getObject("endpoint_id", UUID.class),
                        row.getInt("attempts_used"),
                        row.getObject("first_started_at", OffsetDateTime.class)))
                .optional();
    }

    void finishRun(UUID runId, int attemptNumber, String status, OffsetDateTime finishedAt) {
        requireOne(
                jdbc.sql(FINISH_RUN)
                        .param("runId", runId)
                        .param("attemptNumber", attemptNumber)
                        .param("status", status)
                        .param("finishedAt", finishedAt)
                        .update(),
                "finish");
    }

    void finishAttempt(UUID runId, int attemptNumber, AttemptResult result, OffsetDateTime finishedAt) {
        List<List<String>> headers = result.responseHeaders();
        ErrorDetail detail = result.errorDetail();
        requireOne(
                jdbc.sql(FINISH_ATTEMPT)
                        .param("runId", runId)
                        .param("attemptNumber", attemptNumber)
                        .param("finishedAt", finishedAt)
                        .param("outcome", result.outcome().name())
                        .param("statusCode", result.statusCode())
                        .param("durationMillis", result.durationMillis())
                        .param("responseHeaders", headers == null ? null : json.writeValueAsString(headers))
                        .param("responseExcerpt", result.responseExcerpt())
                        .param("errorDetail", detail == null ? null : detail.name())
                        .update(),
                "finish the attempt of");
    }

    List<ExpiredRun> lockExpired(OffsetDateTime now, int limit) {
        return jdbc.sql(LOCK_EXPIRED)
                .param("now", now)
                .param("limit", limit)
                .query((row, rowNumber) -> new ExpiredRun(
                        row.getObject("run_id", UUID.class),
                        row.getObject("event_id", UUID.class),
                        row.getInt("attempt_count"),
                        row.getInt("interrupted_count") + 1,
                        row.getString("correlation_id")))
                .list();
    }

    void countInterruption(UUID runId) {
        requireOne(jdbc.sql(COUNT_INTERRUPTION).param("runId", runId).update(), "count the interruption of");
    }

    /**
     * @return {@code false} if the attempt was already finished, or never inserted: the run is queued again either
     *     way
     */
    boolean interruptAttempt(UUID runId, int attemptNumber, OffsetDateTime finishedAt) {
        return jdbc.sql(INTERRUPT_ATTEMPT)
                        .param("runId", runId)
                        .param("attemptNumber", attemptNumber)
                        .param("finishedAt", finishedAt)
                        .param("errorDetail", ErrorDetail.LEASE_EXPIRED.name())
                        .update()
                == 1;
    }

    void requeue(UUID runId, int attemptNumber, OffsetDateTime nextAttemptAt) {
        requireOne(
                jdbc.sql(REQUEUE)
                        .param("runId", runId)
                        .param("attemptNumber", attemptNumber)
                        .param("nextAttemptAt", nextAttemptAt)
                        .update(),
                "queue again");
    }

    /** The row is locked by this transaction, so anything but one changed row is a bug: roll everything back. */
    private static void requireOne(int changed, String action) {
        if (changed != 1) {
            throw new IllegalStateException("Could not " + action + " a locked run");
        }
    }

    /**
     * A due QUEUED run, locked by this transaction.
     *
     * @param destinationUrl its snapshot, or {@code null} if the replica did not hold the endpoint when it was created;
     *     never logged
     */
    record DueRun(
            UUID runId,
            UUID eventId,
            String kind,
            @Nullable String destinationUrl,
            UUID endpointId,
            String correlationId,
            OffsetDateTime createdAt) {

        @Override
        public String toString() {
            return "DueRun[runId=" + runId + ", eventId=" + eventId + "]";
        }
    }

    /**
     * The run of the attempt being recorded, locked by this transaction.
     *
     * @param attemptsUsed its attempts so far, this one included, without the interrupted ones
     */
    record CurrentRun(UUID endpointId, int attemptsUsed, OffsetDateTime firstStartedAt) {}

    /** What an attempt sends of the stored event. */
    record EventContent(List<List<String>> headers, byte[] body) {

        @Override
        public String toString() {
            return "EventContent[headers=" + headers.size() + ", bodyBytes=" + body.length + "]";
        }
    }

    /**
     * An IN_PROGRESS run whose lease has expired, locked by this transaction.
     *
     * @param interruptions how many of its attempts were interrupted, this one included
     */
    record ExpiredRun(UUID runId, UUID eventId, int attemptNumber, int interruptions, String correlationId) {

        /** Whether the run ends here instead of being sent again (TD-37). */
        boolean gaveUp() {
            return interruptions >= RunDispatchStore.MAX_INTERRUPTIONS;
        }
    }
}
