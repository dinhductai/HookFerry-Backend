package io.github.dinhductai.hookferry.bff.delivery;

/**
 * Keycloak could not refresh the session's tokens: it could not be reached, or did not answer with tokens (M1-4).
 * The session is kept, and the request is answered with 503 {@code provider-unavailable}.
 */
public final class ProviderUnavailableException extends RuntimeException {

    ProviderUnavailableException() {
        // A fixed message, no cause and no stack trace: the cause can quote Keycloak's address.
        super("Keycloak could not refresh the session's tokens", null, false, false);
    }
}
