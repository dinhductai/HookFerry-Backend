package io.github.dinhductai.hookferry.delivery.run;

import io.github.dinhductai.hookferry.delivery.config.EndpointStatus;

/** Why a run was CANCELLED before it was sent (M1-5). */
public enum CancelReason {
    ENDPOINT_DISABLED,
    ENDPOINT_DELETED,
    DESTINATION_CHANGED;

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
