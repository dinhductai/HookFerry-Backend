package io.github.dinhductai.hookferry.ingestion.config;

/**
 * Applying the answer would give two endpoints the same ingest token hash, so none of it is applied. The message names
 * the endpoint, never the hash, so it is safe to log.
 */
public class ReplicaConflictException extends RuntimeException {

    ReplicaConflictException(String message) {
        super(message);
    }
}
