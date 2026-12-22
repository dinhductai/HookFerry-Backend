package io.github.dinhductai.hookferry.delivery.run;

import io.github.dinhductai.hookferry.delivery.config.EndpointStatus;

/** Why a QUEUED run was CANCELLED, before its first attempt or while it waited for a retry (M1-5, M2-1). */
public enum CancelReason {
    ENDPOINT_DISABLED,
    ENDPOINT_DELETED,
    DESTINATION_CHANGED,
    /** Delivery did not learn of the run's endpoint within a day (TD-38). */
    ENDPOINT_UNKNOWN;

    /**
     * The reason a run of an endpoint with this status is cancelled.
     *
     * @throws IllegalArgumentException for ACTIVE, whose runs are delivered
     */
    public static CancelReason forStatus(EndpointStatus status) {
        return switch (status) {
            case DISABLED -> ENDPOINT_DISABLED;
            case DELETED -> ENDPOINT_DELETED;
            case ACTIVE -> throw new IllegalArgumentException("an ACTIVE endpoint's runs are not cancelled");
        };
    }
}
