package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.ingestion.error.RedactedFailure;
import io.github.dinhductai.hookferry.ingestion.intake.IntakeEventRepository;
import io.github.dinhductai.hookferry.ingestion.intake.StoredEvent;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.Message;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Publishes due outbox records and marks each dispatched only after a positive confirm for a routed message
 * (architecture: messaging). A record that is not confirmed and routed stays PENDING with its reason and is tried
 * again after its backoff, for as long as it takes.
 *
 * <p>Records are published one after the other, each with its own short statements: no transaction, database
 * connection or row lock is held while a publish waits for the broker, and only one event's body is in memory at a
 * time. A run stops early when the broker looks unavailable, so it waits on a down broker once, not once per record.
 *
 * <p>The guarantee is at least once: a crash or a failed update between the broker's confirm and the DISPATCHED update
 * publishes the same message, with the same Broker Message ID, again after the backoff. Delivery deduplicates on it.
 * One relay runs per service instance; runs never overlap.
 */
@Service
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final OutboxMessageRepository outbox;
    private final IntakeEventRepository events;
    private final OutboxPublisher publisher;
    private final Clock clock;
    private final int batchSize;
    private final ReentrantLock running = new ReentrantLock();

    public OutboxRelay(
            OutboxMessageRepository outbox,
            IntakeEventRepository events,
            OutboxPublisher publisher,
            Clock clock,
            OutboxProperties properties) {
        this.outbox = outbox;
        this.events = events;
        this.publisher = publisher;
        this.clock = clock;
        this.batchSize = properties.batchSize();
    }

    /**
     * What a run did.
     *
     * @param dispatched records this run changed to DISPATCHED
     * @param failed attempts that ended without that change: a failed publish, an interruption, a storage failure, or
     *     a record that changed while it was published
     * @param skipped whether the run did nothing because another one was still going on
     */
    public record RelayRun(int dispatched, int failed, boolean skipped) {

        static final RelayRun SKIPPED = new RelayRun(0, 0, true);
    }

    private enum Next {
        CONTINUE,
        STOP
    }

    /**
     * Publishes up to the batch size of due records. Skipped at once if another run is still going on.
     *
     * <p>Never throws: every failure is logged and leaves the records PENDING.
     */
    public RelayRun runOnce() {
        if (!running.tryLock()) {
            log.debug("Outbox relay run skipped: another one is still running");
            return RelayRun.SKIPPED;
        }
        try {
            return relayDueRecords();
        } finally {
            running.unlock();
        }
    }

    private RelayRun relayDueRecords() {
        List<DueOutboxRecord> due;
        try {
            due = outbox.findDue(utc(clock.instant()), batchSize);
        } catch (DataAccessException e) {
            logStorageUnavailable(e);
            return new RelayRun(0, 0, false);
        }
        int dispatched = 0;
        int failed = 0;
        for (DueOutboxRecord record : due) {
            Result result = withCorrelationId(record);
            if (result.dispatched()) {
                dispatched++;
            } else if (result.attempted()) {
                failed++;
            }
            if (result.next() == Next.STOP) {
                break;
            }
        }
        return new RelayRun(dispatched, failed, false);
    }

    private record Result(boolean attempted, boolean dispatched, Next next) {}

    /** Restores the record's correlation ID into the logging context for its attempt, then the previous value. */
    private Result withCorrelationId(DueOutboxRecord record) {
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        MDC.put(CorrelationIdFilter.MDC_KEY, record.correlationId());
        try {
            return attempt(record);
        } finally {
            if (previous == null) {
                MDC.remove(CorrelationIdFilter.MDC_KEY);
            } else {
                MDC.put(CorrelationIdFilter.MDC_KEY, previous);
            }
        }
    }

    private Result attempt(DueOutboxRecord record) {
        int attempt = OutboxBackoff.nextAttempt(record.publishAttempts());
        // Stands if the attempt never reports back (a crash, an interruption, a failed update): the record is due
        // again only after its backoff. A known failure measures the backoff from its own end instead.
        Instant dueIfNoOutcome = clock.instant().plus(OutboxBackoff.delayAfter(attempt));
        try {
            if (!outbox.startAttempt(record.messageId(), record.publishAttempts(), attempt, utc(dueIfNoOutcome))) {
                log.atDebug()
                        .addKeyValue("messageId", record.messageId())
                        .log("Outbox record skipped: it changed since it was read");
                return new Result(false, false, Next.CONTINUE);
            }
            StoredEvent event = events.findStored(record.eventId())
                    .orElseThrow(() -> new IllegalStateException("The outbox record's event is missing"));
            Message message = EventAcceptedMessages.build(record, event);
            PublishOutcome outcome = publisher.publish(message);
            if (outcome.dispatched()) {
                return dispatched(record, attempt, outcome);
            }
            return failed(record, attempt, outcome.failure());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.atInfo()
                    .addKeyValue("messageId", record.messageId())
                    .addKeyValue("attempt", attempt)
                    .log("Outbox relay interrupted; the record is tried again after its backoff");
            return new Result(true, false, Next.STOP);
        } catch (DataAccessException e) {
            // The record may have been published: if so, it is published again after its backoff (at least once).
            logStorageUnavailable(e);
            return new Result(true, false, Next.STOP);
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("messageId", record.messageId())
                    .addKeyValue("attempt", attempt)
                    .addKeyValue("errorType", e.getClass().getName())
                    .setCause(RedactedFailure.of(e))
                    .log("Outbox publish failed unexpectedly");
            return recordUnexpected(record, attempt);
        }
    }

    private Result dispatched(DueOutboxRecord record, int attempt, PublishOutcome outcome) {
        if (!outbox.markDispatched(record.messageId(), attempt, utc(clock.instant()))) {
            log.atWarn()
                    .addKeyValue("messageId", record.messageId())
                    .addKeyValue("attempt", attempt)
                    .log("Outbox record changed during its attempt; it was published and left as it is");
            return new Result(true, false, Next.CONTINUE);
        }
        log.atInfo()
                .addKeyValue("messageId", record.messageId())
                .addKeyValue("eventId", record.eventId())
                .addKeyValue("attempt", attempt)
                .addKeyValue("attemptId", outcome.attemptId())
                .log("Outbox record dispatched");
        return new Result(true, true, Next.CONTINUE);
    }

    private Result failed(DueOutboxRecord record, int attempt, PublishFailure failure) {
        Instant nextAttemptAt = afterBackoff(attempt);
        outbox.recordFailure(record.messageId(), attempt, failure, utc(nextAttemptAt));
        log.atWarn()
                .addKeyValue("messageId", record.messageId())
                .addKeyValue("eventId", record.eventId())
                .addKeyValue("attempt", attempt)
                .addKeyValue("reason", failure.name())
                .addKeyValue("nextAttemptAt", nextAttemptAt)
                .log("Outbox publish failed; the record stays pending");
        return new Result(true, false, failure.stopsTheRun() ? Next.STOP : Next.CONTINUE);
    }

    private Result recordUnexpected(DueOutboxRecord record, int attempt) {
        try {
            outbox.recordFailure(record.messageId(), attempt, PublishFailure.UNEXPECTED, utc(afterBackoff(attempt)));
        } catch (DataAccessException e) {
            logStorageUnavailable(e);
            return new Result(true, false, Next.STOP);
        }
        return new Result(true, false, Next.CONTINUE);
    }

    /** The attempt's backoff, measured from now: the end of the failed attempt. */
    private Instant afterBackoff(int attempt) {
        return clock.instant().plus(OutboxBackoff.delayAfter(attempt));
    }

    private static void logStorageUnavailable(DataAccessException e) {
        log.atWarn()
                .addKeyValue("errorType", e.getClass().getName())
                .log("Outbox relay run stopped: storage unavailable");
    }

    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
