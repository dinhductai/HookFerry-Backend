package io.github.dinhductai.hookferry.ingestion.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the configuration replica is kept up to date.
 *
 * @param reconcileInterval the time from the end of one reconciliation to the start of the next, from
 *     {@code HOOKFERRY_CONFIG_RECONCILE_INTERVAL}
 * @param scheduled whether reconciliations run on their own: the first as the service starts, then after every
 *     interval. Tests switch it off and run each reconciliation themselves.
 * @param listening whether {@code endpoint.changed} messages are consumed from {@code ingestion.config} (M1-5). Tests
 *     switch it off and start the consumer where they need it.
 * @param notificationRetryDelay how long the consumer waits before a message whose change could not be applied goes
 *     back to the queue
 */
@ConfigurationProperties("hookferry.config-replica")
public record ConfigReplicaProperties(
        Duration reconcileInterval, boolean scheduled, boolean listening, Duration notificationRetryDelay) {

    public ConfigReplicaProperties {
        ManagementClientProperties.requirePositive(
                reconcileInterval, "hookferry.config-replica.reconcile-interval (HOOKFERRY_CONFIG_RECONCILE_INTERVAL)");
        ManagementClientProperties.requirePositive(
                notificationRetryDelay, "hookferry.config-replica.notification-retry-delay");
    }
}
