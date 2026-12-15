package io.github.dinhductai.hookferry.ingestion.config;

import io.github.dinhductai.hookferry.ingestion.config.EndpointReplicaWriter.SingleOutcome;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * Applies one endpoint's change at once, after an {@code endpoint.changed} message: fetches the endpoint's view from
 * Management, checks it and stores it if it is newer (M1-5). The fetch runs outside any transaction.
 *
 * <p>The message is only a hint, so nothing here is lost for good: the next reconciliation still applies whatever this
 * could not. A view from another configuration epoch starts a reconciliation at once, since only a whole list can
 * replace the replica. Like the reconciler, it never logs the token, a hash, a URL, Management's response or an
 * exception message.
 */
@Service
public class EndpointChangeApplier {

    /** What the listener does with the message. */
    public enum Result {
        /** Done, or nothing to do: acknowledge. */
        DONE,
        /** Failed for a reason that may pass, such as Management or the database being down: retry later. */
        RETRY
    }

    private static final Logger log = LoggerFactory.getLogger(EndpointChangeApplier.class);

    private final ManagementConfigClient management;
    private final EndpointReplicaWriter writer;
    private final ConfigReconciler reconciler;

    public EndpointChangeApplier(
            ManagementConfigClient management, EndpointReplicaWriter writer, ConfigReconciler reconciler) {
        this.management = management;
        this.writer = writer;
        this.reconciler = reconciler;
    }

    /**
     * @param correlationId sent to Management, and already in the MDC
     */
    public Result apply(UUID endpointId, String correlationId) {
        SingleOutcome outcome;
        try {
            IngestionEndpointView view = management.fetchIngestionEndpoint(endpointId, correlationId);
            ReplicatedEndpoint endpoint = IngestionViewValidator.validateOne(view);
            if (!endpoint.endpointId().equals(endpointId)) {
                throw new InvalidConfigurationException("endpointId is not the endpoint asked for");
            }
            outcome = writer.applyOne(IngestionViewValidator.epoch(view), endpoint);
        } catch (HttpClientErrorException.NotFound gone) {
            // Management no longer has it: its database was reset or restored. The reconciliation's list decides.
            log.atInfo()
                    .addKeyValue("endpointId", endpointId)
                    .log("Changed endpoint not found in Management; leaving it to the reconciliation");
            return Result.DONE;
        } catch (RuntimeException failure) {
            return failed(endpointId, ReconciliationFailure.of(failure));
        }
        if (outcome == SingleOutcome.OTHER_EPOCH) {
            log.atInfo()
                    .addKeyValue("endpointId", endpointId)
                    .log("Changed endpoint comes from another configuration epoch; reconciling the whole replica");
            reconciler.reconcile();
            return Result.DONE;
        }
        log.atInfo()
                .addKeyValue("endpointId", endpointId)
                .addKeyValue("applied", outcome == SingleOutcome.APPLIED)
                .log("Endpoint change applied to the configuration replica");
        return Result.DONE;
    }

    private static Result failed(UUID endpointId, ReconciliationFailure failure) {
        boolean retry = switch (failure.reason()) {
            // Fetching the same view again gives the same answer: the next reconciliation reports it too.
            case INVALID_RESPONSE, REPLICA_CONFLICT, UNEXPECTED -> false;
            default -> true;
        };
        LoggingEventBuilder warning = log.atWarn()
                .addKeyValue("endpointId", endpointId)
                .addKeyValue("reason", failure.reason())
                .addKeyValue("errorType", failure.errorType())
                .addKeyValue("retry", retry);
        if (failure.httpStatus() != null) {
            warning = warning.addKeyValue("httpStatus", failure.httpStatus());
        }
        if (failure.detail() != null) {
            warning = warning.addKeyValue("detail", failure.detail());
        }
        warning.log("Endpoint change could not be applied; the replica is unchanged");
        return retry ? Result.RETRY : Result.DONE;
    }
}
