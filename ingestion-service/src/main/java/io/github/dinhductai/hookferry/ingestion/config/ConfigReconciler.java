package io.github.dinhductai.hookferry.ingestion.config;

import io.github.dinhductai.hookferry.ingestion.config.EndpointReplicaRepository.ReplicaSummary;
import io.github.dinhductai.hookferry.ingestion.correlation.CorrelationIdFilter;
import io.micrometer.core.instrument.Metrics;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * Brings the replica up to date with Management: fetch every endpoint, check the whole answer, then apply it in one
 * transaction. The fetch runs outside any transaction, so no database connection or lock is held while Management is
 * slow.
 *
 * <p>A failure of any kind leaves the replica as it was and logs one warning, which says whether Ingestion still has
 * the last applied configuration or has none yet. Nothing is retried within a run; the next scheduled run tries again.
 * The warning never includes the token, a hash, a URL, Management's response or an exception message.
 */
@Service
public class ConfigReconciler {

    public enum Outcome {
        SUCCEEDED,
        FAILED,
        /** Another reconciliation was still running, so this one did nothing. */
        SKIPPED
    }

    private static final Logger log = LoggerFactory.getLogger(ConfigReconciler.class);

    private final ManagementConfigClient management;
    private final EndpointReplicaWriter writer;
    private final EndpointReplicaRepository replica;

    /** Runs never overlap, whoever starts them. */
    private final ReentrantLock running = new ReentrantLock();

    /** Read and written only while {@link #running} is held. */
    private boolean reportNextSuccess = true;

    public ConfigReconciler(
            ManagementConfigClient management, EndpointReplicaWriter writer, EndpointReplicaRepository replica) {
        this.management = management;
        this.writer = writer;
        this.replica = replica;
    }

    /** Runs one reconciliation, unless one is already running. Never throws. */
    public Outcome reconcile() {
        if (!running.tryLock()) {
            log.debug("Configuration reconciliation skipped: another one is still running");
            return Outcome.SKIPPED;
        }
        String correlationId = UUID.randomUUID().toString();
        MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
        try {
            return reconcileOnce(correlationId);
        } finally {
            MDC.remove(CorrelationIdFilter.MDC_KEY);
            running.unlock();
        }
    }

    private Outcome reconcileOnce(String correlationId) {
        int received;
        int applied;
        try {
            IngestionEndpointList answer = management.fetchIngestionEndpoints(correlationId);
            List<ReplicatedEndpoint> endpoints = IngestionViewValidator.validate(answer);
            UUID epoch = IngestionViewValidator.epoch(answer);
            received = endpoints.size();
            applied = writer.apply(epoch, endpoints);
        } catch (RuntimeException failure) {
            logFailure(ReconciliationFailure.of(failure));
            reportNextSuccess = true;
            return Outcome.FAILED;
        }
        LoggingEventBuilder success = reportNextSuccess || applied > 0 ? log.atInfo() : log.atDebug();
        success.addKeyValue("receivedEndpoints", received)
                .addKeyValue("appliedEndpoints", applied)
                .log("Configuration replica reconciled");
        reportNextSuccess = false;
        return Outcome.SUCCEEDED;
    }

    private void logFailure(ReconciliationFailure failure) {
        if (failure.reason() == ReconciliationFailure.Reason.INTERRUPTED) {
            // Not a failure of Management or of the replica: the service is stopping, and its pool may be closed.
            log.atInfo().log("Configuration reconciliation interrupted; the replica is unchanged");
            return;
        }
        // M1-10: a label of the reason only, from a fixed set; never an ID.
        Metrics.counter(
                        "hookferry.config.sync.failures",
                        "reason",
                        failure.reason().name())
                .increment();
        ReplicaSummary state = readStateOrNull();
        LoggingEventBuilder warning =
                log.atWarn().addKeyValue("reason", failure.reason()).addKeyValue("errorType", failure.errorType());
        if (failure.httpStatus() != null) {
            warning = warning.addKeyValue("httpStatus", failure.httpStatus());
        }
        if (failure.detail() != null) {
            warning = warning.addKeyValue("detail", failure.detail());
        }
        if (state == null) {
            warning.addKeyValue("replicaState", "UNKNOWN")
                    .log("Configuration reconciliation failed; the replica could not be read either");
        } else if (state.isEmpty()) {
            warning.addKeyValue("replicaState", "EMPTY")
                    .log("Configuration reconciliation failed; no configuration has been applied yet,"
                            + " so Ingestion knows no endpoint");
        } else {
            warning.addKeyValue("replicaState", "LAST_APPLIED")
                    .addKeyValue("replicaEndpoints", state.endpoints())
                    .addKeyValue("lastAppliedAt", state.lastAppliedAt())
                    .log("Configuration reconciliation failed; keeping the last applied configuration");
        }
    }

    private @Nullable ReplicaSummary readStateOrNull() {
        try {
            return replica.summary();
        } catch (DataAccessException unreadable) {
            // The warning about to be logged reports it, as replicaState UNKNOWN.
            return null;
        }
    }
}
