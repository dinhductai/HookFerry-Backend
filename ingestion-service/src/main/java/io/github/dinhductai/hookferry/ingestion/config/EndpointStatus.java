package io.github.dinhductai.hookferry.ingestion.config;

/** Lifecycle of an endpoint, as Management defines it. Only ACTIVE endpoints accept webhooks (S5). */
public enum EndpointStatus {
    ACTIVE,
    DISABLED,
    DELETED
}
