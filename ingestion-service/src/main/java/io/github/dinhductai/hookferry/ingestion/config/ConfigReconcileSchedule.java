package io.github.dinhductai.hookferry.ingestion.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs {@link ConfigReconciler} on Spring's scheduler thread: the first run right after startup, then
 * {@code hookferry.config-replica.reconcile-interval} after the end of each run. Startup never waits for Management,
 * and a fixed delay never starts a run before the previous one has ended.
 *
 * <p>Tests switch it off with {@code hookferry.config-replica.scheduled=false} and run reconciliations themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnBooleanProperty(name = "hookferry.config-replica.scheduled", matchIfMissing = true)
class ConfigReconcileSchedule {

    private final ConfigReconciler reconciler;

    ConfigReconcileSchedule(ConfigReconciler reconciler) {
        this.reconciler = reconciler;
    }

    @Scheduled(initialDelay = 0, fixedDelayString = "${hookferry.config-replica.reconcile-interval}")
    void reconcile() {
        reconciler.reconcile();
    }
}
