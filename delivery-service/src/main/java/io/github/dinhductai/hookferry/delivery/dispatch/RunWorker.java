package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.delivery.dispatch.DestinationPolicy.Allowed;
import io.github.dinhductai.hookferry.delivery.dispatch.DestinationPolicy.Refused;
import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.Header;
import io.github.dinhductai.hookferry.delivery.dispatch.OutgoingHeaders.UnsendableHeaderException;
import io.github.dinhductai.hookferry.delivery.dispatch.RunDispatchStore.Claim;
import io.github.dinhductai.hookferry.delivery.dispatch.RunDispatchStore.Recorded;
import io.micrometer.core.instrument.Metrics;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;

/**
 * One pass of a dispatcher worker: claim a due run, send its attempt with no transaction open, record the outcome.
 * The run's correlation ID is in the logging context for the pass and removed afterwards.
 *
 * <p>Logs name the run, the event, the attempt and its outcome, never the destination, a header, the body or an
 * exception message.
 */
@Component
class RunWorker {

    private static final Logger log = LoggerFactory.getLogger(RunWorker.class);

    private final RunDispatchStore store;
    private final DestinationPolicy policy;
    private final WebhookSender sender;

    RunWorker(RunDispatchStore store, DestinationPolicy policy, WebhookSender sender) {
        this.store = store;
        this.policy = policy;
        this.sender = sender;
    }

    /** What a pass did. */
    enum Pass {
        /** No run was due. */
        IDLE,
        /** A run was sent and recorded, or found without destination and deferred. */
        WORKED,
        /** A run was sent but its outcome could not be stored; it stays IN_PROGRESS for lease recovery. */
        NOT_RECORDED
    }

    /**
     * @throws DataAccessException or {@link TransactionException} if the claim fails; nothing was sent
     * @throws InterruptedException if the worker was interrupted while sending: the exchange is cancelled and the
     *     attempt stays unrecorded, for lease recovery
     */
    Pass runOnce() throws InterruptedException {
        return switch (store.claimNext()) {
            case Claim.None none -> Pass.IDLE;
            case Claim.Deferred deferred -> {
                withCorrelation(
                        deferred.correlationId(),
                        () -> log.atInfo()
                                .addKeyValue("runId", deferred.runId())
                                .addKeyValue("eventId", deferred.eventId())
                                .addKeyValue(
                                        "retryInSeconds", deferred.retryIn().toSeconds())
                                .log("Run has no destination yet; it waits without an attempt"));
                yield Pass.WORKED;
            }
            case Claim.Cancelled cancelled -> {
                withCorrelation(
                        cancelled.correlationId(),
                        () -> log.atInfo()
                                .addKeyValue("runId", cancelled.runId())
                                .addKeyValue("eventId", cancelled.eventId())
                                .addKeyValue("cancelReason", cancelled.reason())
                                .log("Run cancelled before an attempt: its endpoint changed"));
                yield Pass.WORKED;
            }
            case Claim.Started started -> attempt(started.attempt());
        };
    }

    private Pass attempt(ClaimedAttempt attempt) throws InterruptedException {
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        MDC.put(CorrelationIdFilter.MDC_KEY, attempt.correlationId());
        try {
            AttemptResult result = send(attempt);
            return record(attempt, result);
        } finally {
            restore(previous);
        }
    }

    private AttemptResult send(ClaimedAttempt attempt) throws InterruptedException {
        try {
            return switch (policy.check(attempt.destinationUrl())) {
                case Refused refused -> AttemptResult.blocked(refused.reason());
                case Allowed allowed -> sender.send(allowed.uri(), headers(attempt), attempt.body(), attempt.timeout());
            };
        } catch (UnsendableHeaderException e) {
            return AttemptResult.blocked(ErrorDetail.UNSENDABLE_HEADER);
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("runId", attempt.runId())
                    .addKeyValue("eventId", attempt.eventId())
                    .addKeyValue("attempt", attempt.attemptNumber())
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("Sending the attempt failed unexpectedly");
            return AttemptResult.unexpected();
        }
    }

    private static List<Header> headers(ClaimedAttempt attempt) {
        return OutgoingHeaders.forAttempt(
                attempt.headers(), attempt.eventId(), attempt.runId(), attempt.attemptNumber(), attempt.runKind());
    }

    private Pass record(ClaimedAttempt attempt, AttemptResult result) {
        Recorded recorded;
        try {
            recorded = store.record(attempt, result);
        } catch (RuntimeException e) {
            // Whatever failed, the transaction rolled back and the request was sent: leave the run to lease recovery,
            // and let the worker pause instead of reporting this as a failed claim.
            fields(log.atWarn(), attempt, result)
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("Attempt outcome not stored; the run is sent again once its lease expires");
            return Pass.NOT_RECORDED;
        }
        if (recorded != Recorded.STALE) {
            // M1-10: a label of the outcome only, from a fixed set; never an ID.
            Metrics.counter(
                            "hookferry.delivery.attempts",
                            "outcome",
                            result.outcome().name())
                    .increment();
        }
        if (recorded == Recorded.STALE) {
            fields(log.atWarn(), attempt, result)
                    .log("Attempt outcome discarded; lease recovery had already interrupted the attempt");
        } else if (result.outcome() == AttemptOutcome.SUCCEEDED) {
            fields(log.atInfo(), attempt, result).log("Webhook delivered");
        } else {
            fields(log.atWarn(), attempt, result)
                    .addKeyValue("runStatus", recorded == Recorded.RETRYING ? "QUEUED" : recorded)
                    .log(
                            recorded == Recorded.RETRYING
                                    ? "Webhook not delivered; it will be sent again"
                                    : "Webhook not delivered; the run has ended");
        }
        return Pass.WORKED;
    }

    private static LoggingEventBuilder fields(LoggingEventBuilder event, ClaimedAttempt attempt, AttemptResult result) {
        LoggingEventBuilder built = event.addKeyValue("runId", attempt.runId())
                .addKeyValue("eventId", attempt.eventId())
                .addKeyValue("attempt", attempt.attemptNumber())
                .addKeyValue("outcome", result.outcome());
        if (result.statusCode() != null) {
            built = built.addKeyValue("statusCode", result.statusCode());
        }
        if (result.durationMillis() != null) {
            built = built.addKeyValue("durationMillis", result.durationMillis());
        }
        if (result.errorDetail() != null) {
            built = built.addKeyValue("errorDetail", result.errorDetail());
        }
        return built;
    }

    private static void withCorrelation(String correlationId, Runnable logging) {
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
        try {
            logging.run();
        } finally {
            restore(previous);
        }
    }

    static void restore(@Nullable String previous) {
        if (previous == null) {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
        } else {
            MDC.put(CorrelationIdFilter.MDC_KEY, previous);
        }
    }
}
