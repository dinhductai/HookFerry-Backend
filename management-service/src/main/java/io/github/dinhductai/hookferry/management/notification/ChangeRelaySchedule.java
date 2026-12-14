package io.github.dinhductai.hookferry.management.notification;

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
 * Runs {@link ChangeRelay} on a thread of its own, {@code change-relay}: as the service starts, then
 * {@code hookferry.notifications.poll-interval} after the end of each run, so runs never overlap. It stops before the
 * rest of the application; the run under way may finish for up to the confirm timeout and a margin.
 *
 * <p>Tests switch it off with {@code hookferry.notifications.scheduled=false} and run the relay themselves.
 */
@Component
@ConditionalOnBooleanProperty(name = "hookferry.notifications.scheduled", matchIfMissing = true)
class ChangeRelaySchedule implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ChangeRelaySchedule.class);
    private static final Duration STOP_MARGIN = Duration.ofSeconds(5);

    private final ChangeRelay relay;
    private final Duration pollInterval;
    private final Duration stopTimeout;
    private volatile @Nullable ScheduledExecutorService executor;

    ChangeRelaySchedule(ChangeRelay relay, NotificationProperties properties) {
        this.relay = relay;
        this.pollInterval = properties.pollInterval();
        this.stopTimeout = properties.confirmTimeout().plus(STOP_MARGIN);
    }

    @Override
    public void start() {
        ScheduledExecutorService started = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("change-relay").daemon(true).factory());
        started.scheduleWithFixedDelay(this::runOnce, 0, pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        executor = started;
    }

    /** A repeating task that throws is never run again, so nothing may escape. */
    private void runOnce() {
        try {
            relay.runOnce();
        } catch (RuntimeException e) {
            log.atError()
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("endpoint.changed relay run failed unexpectedly");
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
