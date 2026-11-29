package io.github.dinhductai.hookferry.delivery.config;

/** Lifecycle of an endpoint, as Management defines it. A deleted endpoint stays in the replica as a tombstone. */
public enum EndpointStatus {
    ACTIVE,
    DISABLED,
    DELETED
}
