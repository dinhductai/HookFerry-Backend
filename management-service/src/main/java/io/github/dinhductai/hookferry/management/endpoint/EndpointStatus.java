package io.github.dinhductai.hookferry.management.endpoint;

/** Lifecycle of an endpoint. A deleted endpoint stays as a tombstone row, so the services' copies learn of it. */
public enum EndpointStatus {
    ACTIVE,
    DISABLED,
    DELETED
}
