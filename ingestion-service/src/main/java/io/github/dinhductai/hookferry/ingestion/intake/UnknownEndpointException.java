package io.github.dinhductai.hookferry.ingestion.intake;

/**
 * No ACTIVE endpoint has the token in the request path: unknown, rotated, disabled or deleted, which all look the same
 * to the caller (FR-12). The message never names the token.
 */
public class UnknownEndpointException extends RuntimeException {

    UnknownEndpointException() {
        super("No active endpoint has this ingest token");
    }
}
