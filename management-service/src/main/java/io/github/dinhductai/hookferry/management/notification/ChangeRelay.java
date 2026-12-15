package io.github.dinhductai.hookferry.management.notification;

import io.github.dinhductai.hookferry.management.correlation.CorrelationIdFilter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Publishes due {@code endpoint.changed} notifications and removes each only after a positive confirm for a routed
 * message. One that fails stays, with its reason, and is tried again after its backoff: 1 s after its first attempt,
 * doubling, at most 60 s.
 *
 * <p>Notifications are published one after the other, each with its own short statements: no transaction or row lock
 * is held while a publish waits for the broker. A crash between the confirm and the removal publishes the same message,
 * with the same Broker Message ID, again; consumers deduplicate on it, and applying a version twice changes nothing.
 * One relay runs per instance; runs never overlap.
 */
@Service
public class ChangeRelay {

    static final Duration FIRST_DELAY = Duration.ofSeconds(1);
    static final Duration MAX_DELAY = Duration.ofSeconds(60);

    private static final Logger log = LoggerFactory.getLogger(ChangeRelay.class);

    private final ChangeOutbox outbox;
    private final ChangePublisher publisher;
    private final Clock clock;
    private final int batchSize;
    private final ReentrantLock running = new ReentrantLock();

    public ChangeRelay(ChangeOutbox outbox, ChangePublisher publisher, Clock clock, NotificationProperties properties) {
        this.outbox = outbox;
        this.publisher = publisher;
        this.clock = clock;
        this.batchSize = properties.batchSize();
    }

    /**
     * What a run did.
     *
     * @param published notifications this run published and removed
     * @param failed attempts that ended without that
     * @param skipped whether the run did nothing because another was still going on
     */
    public record RelayRun(int published, int failed, boolean skipped) {}

    /** Publishes up to the batch size of due notifications. Never throws: a failure is logged and retried. */
    public RelayRun runOnce() {
        if (!running.tryLock()) {
            return new RelayRun(0, 0, true);
        }
        try {
            List<DueChange> due = outbox.findDue(clock.instant(), batchSize);
            int published = 0;
            int failed = 0;
            for (DueChange change : due) {
                Attempt attempt = withCorrelationId(change);
                if (attempt == Attempt.PUBLISHED) {
                    published++;
                } else if (attempt != Attempt.SKIPPED) {
                    failed++;
                }
                if (attempt == Attempt.FAILED_STOP) {
                    break;
                }
            }
            return new RelayRun(published, failed, false);
        } catch (DataAccessException e) {
            logStorageUnavailable(e);
            return new RelayRun(0, 0, false);
        } finally {
            running.unlock();
        }
    }

    private enum Attempt {
        PUBLISHED,
        SKIPPED,
        FAILED_CONTINUE,
        FAILED_STOP
    }

    private Attempt withCorrelationId(DueChange change) {
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        MDC.put(CorrelationIdFilter.MDC_KEY, change.correlationId());
        try {
            return attempt(change);
        } finally {
            if (previous == null) {
                MDC.remove(CorrelationIdFilter.MDC_KEY);
            } else {
                MDC.put(CorrelationIdFilter.MDC_KEY, previous);
            }
        }
    }

    private Attempt attempt(DueChange change) {
        int attempt = change.publishAttempts() == Integer.MAX_VALUE ? Integer.MAX_VALUE : change.publishAttempts() + 1;
        try {
            if (!outbox.startAttempt(
                    change.messageId(),
                    change.publishAttempts(),
                    attempt,
                    clock.instant().plus(delayAfter(attempt)))) {
                return Attempt.SKIPPED;
            }
            @Nullable PublishFailure failure = publisher.publish(EndpointChangedMessages.build(change));
            if (failure == null) {
                outbox.remove(change.messageId());
                log.atInfo()
                        .addKeyValue("messageId", change.messageId())
                        .addKeyValue("endpointId", change.endpointId())
                        .addKeyValue("configVersion", change.configVersion())
                        .addKeyValue("attempt", attempt)
                        .log("endpoint.changed published");
                return Attempt.PUBLISHED;
            }
            Instant next = clock.instant().plus(delayAfter(attempt));
            outbox.recordFailure(change.messageId(), failure, next);
            log.atWarn()
                    .addKeyValue("messageId", change.messageId())
                    .addKeyValue("endpointId", change.endpointId())
                    .addKeyValue("attempt", attempt)
                    .addKeyValue("reason", failure.name())
                    .addKeyValue("nextAttemptAt", next)
                    .log("endpoint.changed publish failed; it is tried again");
            return failure.stopsTheRun() ? Attempt.FAILED_STOP : Attempt.FAILED_CONTINUE;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Attempt.FAILED_STOP;
        } catch (DataAccessException e) {
            logStorageUnavailable(e);
            return Attempt.FAILED_STOP;
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("messageId", change.messageId())
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("endpoint.changed publish failed unexpectedly");
            return Attempt.FAILED_CONTINUE;
        }
    }

    /** 1 s, doubling with each attempt, at most 60 s; 2^6 s is already past the cap, so it never overflows. */
    static Duration delayAfter(int attempt) {
        Duration delay = FIRST_DELAY.multipliedBy(1L << Math.min(Math.max(attempt, 1) - 1, 6));
        return delay.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : delay;
    }

    private static void logStorageUnavailable(DataAccessException e) {
        log.atWarn()
                .addKeyValue("errorType", e.getClass().getName())
                .log("endpoint.changed relay run stopped: storage unavailable");
    }
}
