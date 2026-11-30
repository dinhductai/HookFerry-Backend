package io.github.dinhductai.hookferry.delivery.dispatch;

import io.github.dinhductai.hookferry.delivery.dispatch.RunWorker.Pass;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Runs the dispatcher: {@code workers} threads, {@code delivery-worker-1} onwards, each sending one run at a time,
 * and lease recovery on a thread of its own, {@code delivery-recovery}, so a busy or blocked worker never delays it.
 * Recovery runs once at startup, then {@code recovery-interval} after the end of each run.
 *
 * <p>An idle worker sleeps {@code poll-interval} without a database connection. After a failed claim, or an outcome
 * that could not be stored, it pauses 1 s, doubling up to 30 s, before it claims again; it never re-sends.
 *
 * <p>Stopping ends claiming at once, then waits up to {@code shutdown-timeout} for requests in flight to finish and
 * be recorded. Workers still sending after that are interrupted: their exchanges are cancelled, nothing is recorded,
 * and their runs are recovered once their leases expire, after the next start.
 */
@Component
class Dispatcher implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);

    private static final Duration FIRST_PAUSE = Duration.ofSeconds(1);
    private static final Duration MAX_PAUSE = Duration.ofSeconds(30);
    /** Time for interrupted workers to cancel their exchanges, and for a recovery under way to commit. */
    private static final Duration STOP_MARGIN = Duration.ofSeconds(5);

    private final RunWorker worker;
    private final LeaseRecovery recovery;
    private final DispatcherProperties properties;

    private volatile boolean running;
    /** Counted down by {@link #stop}, so idle and pausing workers end at once instead of finishing their wait. */
    private volatile CountDownLatch stopping = new CountDownLatch(1);

    private volatile @Nullable ExecutorService workers;
    private volatile @Nullable ScheduledExecutorService recoveryThread;

    Dispatcher(RunWorker worker, LeaseRecovery recovery, DispatcherProperties properties) {
        this.worker = worker;
        this.recovery = recovery;
        this.properties = properties;
    }

    @Override
    public void start() {
        stopping = new CountDownLatch(1);
        running = true;
        ScheduledExecutorService recovering = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("delivery-recovery").daemon(true).factory());
        recovering.scheduleWithFixedDelay(
                this::recoverOnce, 0, properties.recoveryInterval().toMillis(), TimeUnit.MILLISECONDS);
        recoveryThread = recovering;
        ExecutorService sending = Executors.newFixedThreadPool(
                properties.workers(),
                Thread.ofPlatform().name("delivery-worker-", 1).daemon(true).factory());
        for (int i = 0; i < properties.workers(); i++) {
            sending.execute(this::work);
        }
        workers = sending;
    }

    private void work() {
        int failures = 0;
        while (running) {
            try {
                Pass pass = worker.runOnce();
                failures = pass == Pass.NOT_RECORDED ? failures + 1 : 0;
                if (pass == Pass.IDLE) {
                    pause(properties.pollInterval());
                } else if (pass == Pass.NOT_RECORDED) {
                    pause(pauseAfter(failures));
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                failures++;
                Duration pause = pauseAfter(failures);
                log.atWarn()
                        .addKeyValue("errorType", e.getClass().getName())
                        .addKeyValue("consecutiveFailures", failures)
                        .addKeyValue("retryInMillis", pause.toMillis())
                        .log("Claiming a run failed; the worker pauses, nothing was sent");
                try {
                    pause(pause);
                } catch (InterruptedException interrupted) {
                    return;
                }
            }
        }
    }

    /** Waits without any database connection; returns early once stopping has begun. */
    private void pause(Duration duration) throws InterruptedException {
        stopping.await(duration.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** A repeating task that throws is never run again, so nothing may escape. */
    private void recoverOnce() {
        try {
            recovery.recoverExpired();
        } catch (RuntimeException e) {
            log.atWarn()
                    .addKeyValue("errorType", e.getClass().getName())
                    .log("Lease recovery failed; it runs again after the recovery interval");
        }
    }

    static Duration pauseAfter(int consecutiveFailures) {
        Duration pause = FIRST_PAUSE.multipliedBy(1L << Math.min(consecutiveFailures - 1, 5));
        return pause.compareTo(MAX_PAUSE) > 0 ? MAX_PAUSE : pause;
    }

    @Override
    public void stop() {
        running = false;
        stopping.countDown();
        ScheduledExecutorService recovering = recoveryThread;
        if (recovering != null) {
            recovering.shutdown();
        }
        ExecutorService sending = workers;
        if (sending != null) {
            sending.shutdown();
            try {
                if (!sending.awaitTermination(properties.shutdownTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                    log.atWarn()
                            .addKeyValue(
                                    "waitedMillis", properties.shutdownTimeout().toMillis())
                            .log("Requests still in flight at shutdown are cancelled; their runs are recovered once"
                                    + " their leases expire");
                    sending.shutdownNow();
                    sending.awaitTermination(STOP_MARGIN.toMillis(), TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                sending.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        if (recovering != null) {
            try {
                if (!recovering.awaitTermination(STOP_MARGIN.toMillis(), TimeUnit.MILLISECONDS)) {
                    recovering.shutdownNow();
                }
            } catch (InterruptedException e) {
                recovering.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        workers = null;
        recoveryThread = null;
    }

    @Override
    public boolean isRunning() {
        return workers != null;
    }

    @Override
    public boolean isAutoStartup() {
        return properties.autoStartup();
    }
}
