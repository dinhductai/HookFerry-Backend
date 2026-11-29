package io.github.dinhductai.hookferry.ingestion.outbox;

import io.github.dinhductai.hookferry.ingestion.error.RedactedFailure;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs {@link OutboxRelay} on a thread of its own, {@code outbox-relay}: the first run as the service starts, then
 * {@code hookferry.outbox.poll-interval} after the end of each run, so runs never overlap (TD-19). Configuration
 * reconciliation keeps Spring's scheduler thread, so a slow Management never delays the relay, and a slow broker never
 * delays reconciliation.
 *
 * <p>It is not a {@code TaskScheduler} bean on purpose: Spring would then use it for every {@code @Scheduled} method
 * and put the reconciliation back on the relay's thread. It starts after the rest of the application and stops
 * first: the run under way may finish for up to the confirm timeout and a margin, then it is interrupted, and its
 * record is tried again after its backoff.
 *
 * <p>Tests switch it off with {@code hookferry.outbox.scheduled=false} and run the relay themselves.
 */
@Component
@ConditionalOnBooleanProperty(name = "hookferry.outbox.scheduled", matchIfMissing = true)
class OutboxRelaySchedule implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelaySchedule.class);

    /** Time for the run under way to write its outcome after its last confirm wait. */
    private static final Duration STOP_MARGIN = Duration.ofSeconds(5);

    private final OutboxRelay relay;
    private final Duration pollInterval;
    private final Duration stopTimeout;
    private volatile @Nullable ScheduledExecutorService executor;

    OutboxRelaySchedule(OutboxRelay relay, OutboxProperties properties) {
        this.relay = relay;
        this.pollInterval = properties.pollInterval();
        this.stopTimeout = properties.confirmTimeout().plus(STOP_MARGIN);
    }

    @Override
    public void start() {
        ScheduledExecutorService started = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("outbox-relay").daemon(true).factory());
        started.scheduleWithFixedDelay(this::runOnce, 0, pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        executor = started;
    }

    /** A repeating task that throws is never run again, so nothing may escape. The relay itself never throws. */
    private void runOnce() {
        try {
            relay.runOnce();
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("errorType", e.getClass().getName())
                    .setCause(RedactedFailure.of(e))
                    .log("Outbox relay run failed unexpectedly");
        }
    }

    @Override
    public void stop() {
        ScheduledExecutorService running = executor;
        if (running == null) {
            return;
        }
        running.shutdown();
        try {
            if (!running.awaitTermination(stopTimeout.toMillis(), TimeUnit.MILLISECONDS)) {
                running.shutdownNow();
            }
        } catch (InterruptedException e) {
            running.shutdownNow();
            Thread.currentThread().interrupt();
        }
        executor = null;
    }

    @Override
    public boolean isRunning() {
        return executor != null;
    }
}
