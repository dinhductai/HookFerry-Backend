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
 */
@ConfigurationProperties("hookferry.config-replica")
public record ConfigReplicaProperties(Duration reconcileInterval, boolean scheduled) {

    public ConfigReplicaProperties {
        ManagementClientProperties.requirePositive(
                reconcileInterval, "hookferry.config-replica.reconcile-interval (HOOKFERRY_CONFIG_RECONCILE_INTERVAL)");
    }
}
