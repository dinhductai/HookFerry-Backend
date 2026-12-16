package io.github.dinhductai.hookferry.delivery.secrets;

import java.util.UUID;

/**
 * Where Delivery stores a destination: the additional data its encrypted value is bound to, so a value copied from
 * one row or table to another does not decrypt.
 */
public final class DestinationContexts {

    private DestinationContexts() {}

    /** An endpoint's destination in the replica. */
    public static String replica(UUID endpointId) {
        return "endpoint_replica.destination_url:" + endpointId;
    }

    /** A run's snapshot of its destination. */
    public static String run(UUID runId) {
        return "delivery_run.destination_url:" + runId;
    }
}
