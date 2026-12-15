package io.github.dinhductai.hookferry.management.notification;

import io.github.dinhductai.hookferry.management.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.management.endpoint.Endpoint;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The {@code endpoint.changed} notifications (M1-5). {@link #record} runs in the transaction that made the change, so
 * a change and its notification commit together or not at all; the relay's statements each run on their own.
 */
@Repository
public class ChangeOutbox {

    /** Changes made outside a request, such as the development seed, have no correlation ID of their own. */
    static final String NO_REQUEST = "management-change";

    private final JdbcClient jdbc;
    private final Clock clock;

    public ChangeOutbox(JdbcClient jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** Records the endpoint's new version, due at once, with the current request's correlation ID. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(Endpoint changed) {
        String correlationId = MDC.get(CorrelationIdFilter.MDC_KEY);
        OffsetDateTime now = utc(clock.instant());
        jdbc.sql("""
                        insert into change_outbox (message_id, endpoint_id, config_version, correlation_id, occurred_at,
                                                   next_attempt_at)
                        values (:messageId, :endpointId, :configVersion, :correlationId, :now, :now)
                        """)
                .param("messageId", UUID.randomUUID())
                .param("endpointId", changed.id())
                .param("configVersion", changed.configVersion())
                .param("correlationId", correlationId == null ? NO_REQUEST : correlationId)
                .param("now", now)
                .update();
    }

    /** Up to {@code limit} notifications due at {@code now}, oldest first. */
    List<DueChange> findDue(Instant now, int limit) {
        return jdbc.sql("""
                        select message_id, endpoint_id, config_version, correlation_id, occurred_at, publish_attempts
                        from change_outbox
                        where next_attempt_at <= :now
                        order by next_attempt_at, occurred_at
                        limit :limit
                        """)
                .param("now", utc(now))
                .param("limit", limit)
                .query((rs, row) -> new DueChange(
                        rs.getObject("message_id", UUID.class),
                        rs.getObject("endpoint_id", UUID.class),
                        rs.getLong("config_version"),
                        rs.getString("correlation_id"),
                        rs.getObject("occurred_at", OffsetDateTime.class).toInstant(),
                        rs.getInt("publish_attempts")))
                .list();
    }

    /**
     * Counts the attempt and moves the notification's next attempt past its backoff before publishing, so a crash
     * mid-attempt retries it only after the backoff.
     *
     * @return false if it changed or went since it was read
     */
    boolean startAttempt(UUID messageId, int attemptsSoFar, int attempt, Instant dueIfNoOutcome) {
        return jdbc.sql("""
                        update change_outbox set publish_attempts = :attempt, next_attempt_at = :due
                        where message_id = :messageId and publish_attempts = :attemptsSoFar
                        """)
                        .param("messageId", messageId)
                        .param("attemptsSoFar", attemptsSoFar)
                        .param("attempt", attempt)
                        .param("due", utc(dueIfNoOutcome))
                        .update()
                == 1;
    }

    /** Removes a published notification: nothing reads it again. */
    void remove(UUID messageId) {
        jdbc.sql("delete from change_outbox where message_id = :messageId")
                .param("messageId", messageId)
                .update();
    }

    void recordFailure(UUID messageId, PublishFailure failure, Instant nextAttemptAt) {
        jdbc.sql("""
                        update change_outbox set last_error = :failure, next_attempt_at = :next
                        where message_id = :messageId
                        """)
                .param("messageId", messageId)
                .param("failure", failure.name())
                .param("next", utc(nextAttemptAt))
                .update();
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
