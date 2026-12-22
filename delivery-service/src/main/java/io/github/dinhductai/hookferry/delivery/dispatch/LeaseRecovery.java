package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.correlation.CorrelationIdFilter;
import io.github.dinhductai.hookferry.delivery.dispatch.DispatchRepository.ExpiredRun;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Takes back runs whose lease expired while IN_PROGRESS, for example because Delivery stopped mid-request or could not
 * store an outcome: their attempt becomes INTERRUPTED and the run is queued again, so its next attempt is sent.
 *
 * <p>That makes delivery at-least-once, never exactly-once: the destination may have processed the interrupted
 * request, and then receives the webhook again, with the next {@code X-HookFerry-Attempt}.
 */
@Component
class LeaseRecovery {

    private static final Logger log = LoggerFactory.getLogger(LeaseRecovery.class);

    private final RunDispatchStore store;

    LeaseRecovery(RunDispatchStore store) {
        this.store = store;
    }

    /**
     * Recovers every run expired now, one batch per transaction.
     *
     * @return how many runs were recovered
     */
    int recoverExpired() {
        int recovered = 0;
        List<ExpiredRun> batch;
        do {
            batch = store.recoverExpired();
            batch.forEach(LeaseRecovery::logRecovered);
            recovered += batch.size();
        } while (batch.size() == RunDispatchStore.RECOVERY_BATCH);
        return recovered;
    }

    private static void logRecovered(ExpiredRun run) {
        String previous = MDC.get(CorrelationIdFilter.MDC_KEY);
        MDC.put(CorrelationIdFilter.MDC_KEY, run.correlationId());
        try {
            log.atWarn()
                    .addKeyValue("runId", run.runId())
                    .addKeyValue("eventId", run.eventId())
                    .addKeyValue("attempt", run.attemptNumber())
                    .addKeyValue("interruptions", run.interruptions())
                    .log(
                            run.gaveUp()
                                    ? "Run failed: its attempts were interrupted too often"
                                    : "Run recovered after its lease expired; its attempt is interrupted and the run"
                                            + " is queued again");
        } finally {
            RunWorker.restore(previous);
        }
    }
}
